package main

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// selfTest runs real transfers through a private copy of the server on this computer.
func selfTest(save string) int {
	bad := 0
	report := func(what string, err error) bool {
		if err != nil {
			bad++
			fmt.Printf("  FAILED  %s\n          %v\n", what, err)
			return false
		}
		fmt.Printf("  ok      %s\n", what)
		return true
	}
	fmt.Println("Testing Hop on this Mac")

	err := os.MkdirAll(save, 0o755)
	if err == nil {
		p := filepath.Join(save, ".hop-test")
		if err = os.WriteFile(p, []byte("x"), 0o600); err == nil {
			err = os.Remove(p)
		}
	}
	report("can save to "+save, err)

	tmp, err := os.MkdirTemp("", "hop-test")
	if !report("temporary folder", err) {
		return 1
	}
	defer os.RemoveAll(tmp)
	cfg, err := loadConfig(filepath.Join(tmp, "cfg"))
	if !report("settings", err) {
		return 1
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if !report("network server", err) {
		return 1
	}
	h := newHub(cfg, filepath.Join(tmp, "in"))
	h.quiet = true
	go h.loop()
	go http.Serve(ln, h.routes())
	base := "http://" + ln.Addr().String()
	phone := "hop_phone=" + cfg.Token

	r, err := call(base+"/api/batch/x", "hop_phone=wrong", "GET", nil)
	if err == nil {
		r.Body.Close()
		if r.StatusCode != http.StatusForbidden {
			err = fmt.Errorf("got status %d", r.StatusCode)
		}
	}
	report("unknown phones are refused", err)

	// 256 MB and an odd tail, so the last piece is not full.
	data := make([]byte, 256<<20+12345)
	rand.Read(data)
	want := sha256.Sum256(data)
	start := time.Now()
	report("phone to Mac, 268 MB, contents identical", func() error {
		q, _ := json.Marshal(map[string]any{"files": []map[string]any{{"name": "test.bin", "size": len(data)}}})
		r, err := call(base+"/api/up", phone, "POST", bytes.NewReader(q))
		if err != nil {
			return err
		}
		defer r.Body.Close()
		var up struct {
			ID    string
			Files []struct{ ID string }
		}
		if err := json.NewDecoder(r.Body).Decode(&up); err != nil {
			return err
		}
		for i := 0; i*chunkSize < len(data); i++ {
			part := data[i*chunkSize : min(len(data), (i+1)*chunkSize)]
			r, err := call(fmt.Sprintf("%s/api/up/%s/%s/%d", base, up.ID, up.Files[0].ID, i), phone, "PUT", bytes.NewReader(part))
			if err != nil {
				return err
			}
			r.Body.Close()
			if r.StatusCode != 204 {
				return fmt.Errorf("piece %d got status %d", i, r.StatusCode)
			}
		}
		b, err := os.ReadFile(filepath.Join(tmp, "in", "test.bin"))
		if err == nil && sha256.Sum256(b) != want {
			err = fmt.Errorf("the saved file is different")
		}
		return err
	}())
	upTime := time.Since(start)

	report("Mac to phone with a break in the middle, contents identical", func() error {
		if err := h.offerPaths([]string{filepath.Join(tmp, "in", "test.bin")}); err != nil {
			return err
		}
		h.mu.Lock()
		b := h.batches[len(h.batches)-1]
		u := fmt.Sprintf("%s/get/%s/%s", base, b.ID, b.Files[0].ID)
		h.mu.Unlock()
		sum := sha256.New()
		r, err := call(u, phone, "GET", nil)
		if err != nil {
			return err
		}
		n, err := io.CopyN(sum, r.Body, 100<<20)
		r.Body.Close()
		if err != nil {
			return err
		}
		req, _ := http.NewRequest("GET", u, nil)
		req.Header.Set("Cookie", phone)
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-", n))
		r, err = (&http.Client{Transport: &http.Transport{}}).Do(req)
		if err != nil {
			return err
		}
		defer r.Body.Close()
		if _, err := io.Copy(sum, r.Body); err != nil {
			return err
		}
		if [32]byte(sum.Sum(nil)) != want {
			return fmt.Errorf("the received file is different")
		}
		return nil
	}())
	fmt.Printf("          This Mac handles %.0f MB/s, so your Wi-Fi sets the speed.\n", float64(len(data))/1e6/upTime.Seconds())

	if a := addresses(); len(a) == 0 {
		fmt.Println("  note    No Wi-Fi right now. Join one, or your phone's hotspot, before you connect.")
	} else {
		fmt.Printf("  ok      reachable at %s\n", strings.Join(a, ", "))
	}
	if runtime.GOOS == "darwin" {
		o, _ := exec.Command("/usr/libexec/ApplicationFirewall/socketfilterfw", "--getblockall").Output()
		if s := strings.ToLower(string(o)); strings.Contains(s, "enabled") || strings.Contains(s, "state = 2") {
			fmt.Println("  note    Your firewall may block all incoming connections. If the phone cannot connect, look in System Settings, Network, Firewall.")
		}
	}
	if bad > 0 {
		fmt.Printf("%d checks failed. Send this text to Claude.\n", bad)
		return 1
	}
	fmt.Println("Everything works.")
	return 0
}
