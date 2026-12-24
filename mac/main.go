// Hop: AirDrop-style transfers between a Mac and an Android phone, no internet needed.
//
// main.go     start-up, single instance, opening the window, macOS helpers
// server.go   HTTP routes, pairing and access checks
// transfer.go moving bytes in both directions
// check.go    how good the connection to the phone is
// direct.go   the phone's own network, for when the two share none
// blue.go     the choice between Wi-Fi, direct and Bluetooth, and the Bluetooth part
// tunnel.go   the phone's connections inside one Bluetooth channel
// link.go     how the phone app finds this Mac, pairs and stays private
// extras.go   the system's Bluetooth sender, settings and history
// window_*.go the Mac window
// wifi_*.go   joining the phone's network with macOS's own Wi-Fi interface
// blue_*.go   finding the phone with macOS's own Bluetooth interface
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
)

const version = "2.4"
const firstPort = 4747

type Config struct {
	Port  int    `json:"port"`
	Admin string `json:"admin"` // lets the Mac window in
	Token string `json:"token"` // lets paired phones in
	ID    string `json:"id"`    // how the phone app recognises this Mac when its address changes
	Cert  string `json:"cert"`
	Key   string `json:"key"`
	Save  string `json:"save,omitempty"` // folder for files from the phone, when it is not Downloads
	path  string

	Phone string `json:"phone,omitempty"` // the phone that was here last, by name

	DirectName string `json:"directName,omitempty"` // the network the phone makes for this Mac
	DirectPass string `json:"directPass,omitempty"`
	Blue       bool   `json:"blue,omitempty"` // Bluetooth has worked here, so macOS allows it
}

func randHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func newCode() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		panic(err)
	}
	return fmt.Sprintf("%06d", n.Int64())
}

// Who this Mac is and which phones it knows. It also has a file of its own, because Hop 1 shares config.json
// and drops what it does not understand, after which every phone had to be approved again.
type identity struct {
	Token string `json:"token"`
	ID    string `json:"id"`
	Cert  string `json:"cert"`
	Key   string `json:"key"`
}

func loadConfig(dir string) (*Config, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	c := &Config{path: filepath.Join(dir, "config.json")}
	if err := readState(c.path, c); err != nil {
		return nil, err
	}
	before := *c
	var who identity
	if err := readState(c.whoPath(), &who); err != nil {
		return nil, err
	}
	if who.Token != "" && who.ID != "" && who.Cert != "" {
		c.Token, c.ID, c.Cert, c.Key = who.Token, who.ID, who.Cert, who.Key
	}
	if c.Admin == "" {
		c.Admin = randHex(24)
	}
	if c.Token == "" {
		c.Token = randHex(24)
	}
	if c.Port == 0 {
		c.Port = firstPort
	}
	if c.ID == "" {
		c.ID = randHex(8)
	}
	if _, err := c.tlsConfig(); err != nil || c.Cert == "" {
		if c.Cert, c.Key, err = makeCert(); err != nil {
			return nil, err
		}
	}
	if *c == before && who.Token != "" {
		return c, nil
	}
	return c, c.save()
}

// readState reads a settings file. A file that is there but unreadable is an error: starting over would forget the phones.
func readState(path string, v any) error {
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if err := json.Unmarshal(b, v); err != nil {
		return fmt.Errorf("%s is damaged: %w", path, err)
	}
	return nil
}

// writeState replaces a settings file in one step, so another Hop process never reads half of it.
func writeState(path string, v any) error {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + "." + randHex(4)
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}

func (c *Config) whoPath() string { return filepath.Join(filepath.Dir(c.path), "identity.json") }

func (c *Config) save() error {
	if err := writeState(c.whoPath(), identity{c.Token, c.ID, c.Cert, c.Key}); err != nil {
		return err
	}
	return writeState(c.path, c)
}

func runningVersion(port int) string {
	cl := http.Client{Timeout: time.Second}
	r, err := cl.Get(fmt.Sprintf("http://127.0.0.1:%d/api/ping", port))
	if err != nil {
		return ""
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(r.Body, 64))
	v, ok := strings.CutPrefix(string(b), "hop ")
	if !ok {
		return ""
	}
	return v
}

func stopRunning(c *Config) {
	req, _ := http.NewRequest("POST", fmt.Sprintf("http://127.0.0.1:%d/api/quit", c.Port), nil)
	req.Header.Set("X-Hop", "1")
	req.AddCookie(&http.Cookie{Name: "hop_mac", Value: c.Admin})
	if r, err := (&http.Client{Timeout: 2 * time.Second}).Do(req); err == nil {
		r.Body.Close()
	}
}

var errNoWindow = errors.New("Hop has its own window only on a Mac")

// openWindow shows Hop in a browser, for when it cannot make a window of its own.
func openWindow(c *Config) {
	url := fmt.Sprintf("http://127.0.0.1:%d/open?k=%s", c.Port, c.Admin)
	if runtime.GOOS != "darwin" {
		fmt.Println(url)
		return
	}
	// Chromium browsers can show Hop as its own window, without tabs or an address bar.
	home, _ := os.UserHomeDir()
	for _, b := range []string{"Google Chrome", "Brave Browser", "Microsoft Edge"} {
		for _, root := range []string{"/Applications", filepath.Join(home, "Applications")} {
			if _, err := os.Stat(filepath.Join(root, b+".app")); err == nil {
				if exec.Command("open", "-na", b, "--args", "--app="+url, "--window-size=920,720").Run() == nil {
					return
				}
			}
		}
	}
	_ = exec.Command("open", url).Run()
}

func notify(text string) {
	if runtime.GOOS == "darwin" {
		go exec.Command("osascript", "-e", "on run argv", "-e",
			`display notification (item 1 of argv) with title "Hop"`, "-e", "end run", text).Run()
	}
}

func main() {
	home, _ := os.UserHomeDir()
	defData := filepath.Join(home, "Library", "Application Support", "Hop")
	serve := flag.Bool("serve", false, "run the server in this process")
	data := flag.String("data", defData, "settings folder")
	save := flag.String("save", filepath.Join(home, "Downloads"), "where files from the phone go")
	quiet := flag.Bool("background", false, "start without opening the window")
	test := flag.Bool("selftest", false, "check that everything works on this computer")
	flag.Parse()
	if *test {
		os.Exit(selfTest(*save))
	}

	cfg, err := loadConfig(*data)
	if err != nil {
		log.Fatal(err)
	}
	if *serve {
		runServer(cfg, *save)
		return
	}
	// Opened from Finder: make sure one background copy is running, then show the window.
	ensure := func() (*Config, error) { return ensureRunning(*data, *save) }
	if cfg, err = ensure(); err != nil {
		notify("Hop could not start. Details are in " + filepath.Join(*data, "hop.log"))
		log.Fatal(err)
	}
	if flag.NArg() > 0 {
		if err := sendPaths(cfg, flag.Args()); err != nil {
			fmt.Fprintln(os.Stderr, "Hop:", err)
			os.Exit(1)
		}
		fmt.Println("Waiting for you to tap Save on your phone.")
		return
	}
	if *quiet {
		return
	}
	if err := runWindow(cfg, ensure); err != nil {
		log.Print(err)
		openWindow(cfg)
	}
}

// ensureRunning starts the background copy if it is not there or belongs to another version.
func ensureRunning(data, save string) (*Config, error) {
	cfg, err := loadConfig(data)
	if err != nil {
		return nil, err
	}
	v := runningVersion(cfg.Port)
	if v == version {
		return cfg, nil
	}
	if v != "" {
		stopRunning(cfg)
		time.Sleep(500 * time.Millisecond)
	}
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	cmd := exec.Command(exe, "-serve", "-data", data, "-save", save)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if lf, err := os.Create(filepath.Join(data, "hop.log")); err == nil {
		cmd.Stdout, cmd.Stderr = lf, lf
	}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	go cmd.Wait()
	for i := 0; i < 60; i++ {
		time.Sleep(100 * time.Millisecond)
		if c, err := loadConfig(data); err == nil && runningVersion(c.Port) != "" {
			return c, nil
		}
	}
	return nil, errors.New("the background copy did not start")
}

func sendPaths(c *Config, args []string) error {
	var q struct{ Paths []string }
	for _, a := range args {
		p, err := filepath.Abs(a)
		if err != nil {
			return err
		}
		q.Paths = append(q.Paths, p)
	}
	b, _ := json.Marshal(q)
	r, err := call(fmt.Sprintf("http://127.0.0.1:%d/api/paths", c.Port), "hop_mac="+c.Admin, "POST", bytes.NewReader(b))
	if err != nil {
		return err
	}
	defer r.Body.Close()
	if r.StatusCode != 204 {
		msg, _ := io.ReadAll(r.Body)
		return errors.New(strings.TrimSpace(string(msg)))
	}
	return nil
}

func call(url, cookie, method string, body io.Reader) (*http.Response, error) {
	req, err := http.NewRequest(method, url, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Hop", "1")
	req.Header.Set("Cookie", cookie)
	return (&http.Client{Transport: &http.Transport{}}).Do(req)
}

func runServer(cfg *Config, saveDir string) {
	var ln net.Listener
	var err error
	for p := firstPort; p < firstPort+10; p++ {
		if ln, err = net.Listen("tcp", fmt.Sprintf(":%d", p)); err == nil {
			cfg.Port = p
			break
		}
	}
	if ln == nil {
		log.Fatal(err)
	}
	if err := cfg.save(); err != nil {
		log.Fatal(err)
	}
	if cfg.Save != "" {
		if st, err := os.Stat(cfg.Save); err == nil && st.IsDir() {
			saveDir = cfg.Save
		}
	}
	h := newHub(cfg, saveDir)
	srv := &http.Server{Handler: h.routes(), ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 2 * time.Minute,
		ConnContext: func(ctx context.Context, c net.Conn) context.Context { return context.WithValue(ctx, connKey{}, c) }}
	h.quit = func() {
		h.close()
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
		os.Exit(0)
	}
	go func() {
		c := make(chan os.Signal, 1)
		signal.Notify(c, syscall.SIGTERM, os.Interrupt)
		<-c
		h.quit()
	}()
	h.loadHistory(filepath.Join(filepath.Dir(cfg.path), "history.json"))
	go h.loop()
	h.announce()
	t, err := cfg.tlsConfig()
	if err != nil {
		log.Fatal(err)
	}
	h.serveBlue(srv, t)
	log.Printf("Hop %s on port %d", version, cfg.Port)
	log.Fatal(srv.Serve(newMux(ln, t)))
}
