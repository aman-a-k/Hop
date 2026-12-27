package main

import (
	"crypto/subtle"
	"embed"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"time"
)

//go:embed all:web
var web embed.FS

type client struct {
	mac   bool
	own   bool // Hop's own Mac window, not a browser
	state chan []byte
	pulls chan *pull
	bye   chan struct{} // a newer Hop window has opened
}

type Hub struct {
	mu        sync.Mutex
	cfg       *Config
	code      string
	saveDir   string
	dataAt    time.Time // when bytes of a file last came in
	phoneIP   string
	phoneWifi string // band, signal and speed as the phone sees them
	phoneCan  string // which ways to this Mac the phone may use
	macBand   int    // what this Mac's Wi-Fi is on, in GHz
	host      string
	batches   []*Batch
	clients   map[*client]bool
	windows   map[string]*client
	pulls     map[string]*pull
	phoneAt   time.Time
	addrs     []string
	dirty     bool
	awake     *exec.Cmd
	pairMu    sync.Mutex
	pairFail  int
	quit      func()
	quiet     bool // self-test: no notifications
	asks      map[string]*ask
	refused   map[string]time.Time
	near      map[string]*near
	bonjour   *exec.Cmd
	history   string // file that remembers finished transfers
	saved     string
	guests    guests
	direct    direct
	way       string // auto, or the one way that was chosen: wifi, direct or blue
	blue      blue
	blueLog   string
}

func newHub(c *Config, save string) *Hub {
	h := &Hub{cfg: c, code: newCode(), saveDir: save, clients: map[*client]bool{}, windows: map[string]*client{}, pulls: map[string]*pull{},
		asks: map[string]*ask{}, refused: map[string]time.Time{}, near: map[string]*near{}, way: "auto", blue: blue{wake: make(chan struct{})},
		direct: direct{tool: "/usr/sbin/networksetup", tick: 2 * time.Second, addresses: addresses, onWifi: portInUse, jobs: make(chan wifiJob)}}
	h.host, _ = os.Hostname()
	if !strings.HasSuffix(h.host, ".local") {
		h.host = strings.Split(h.host, ".")[0] + ".local"
	}
	old, _ := filepath.Glob(filepath.Join(save, ".*.hop-part"))
	was, _ := filepath.Glob(filepath.Join(save, "Hop", ".*.hop-part")) // where Hop saved until 2.0.1
	for _, p := range append(old, was...) {
		os.Remove(p)
	}
	h.addrs = addresses()
	return h
}

// addresses lists the places a phone could reach this Mac, Wi-Fi and Ethernet first.
func addresses() []string {
	first, rest := []string{}, []string{}
	ifs, _ := net.Interfaces()
	for _, i := range ifs {
		if i.Flags&net.FlagUp == 0 || i.Flags&(net.FlagLoopback|net.FlagPointToPoint) != 0 {
			continue
		}
		as, _ := i.Addrs()
		for _, a := range as {
			n, ok := a.(*net.IPNet)
			if !ok || n.IP.To4() == nil || n.IP.IsLinkLocalUnicast() {
				continue
			}
			if strings.HasPrefix(i.Name, "en") {
				first = append(first, n.IP.String())
			} else {
				rest = append(rest, n.IP.String())
			}
		}
	}
	return append(first, rest...)
}

func same(a, b string) bool { return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1 }

func (h *Hub) token() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.cfg.Token
}

func isLoopback(r *http.Request) bool {
	ra, _, _ := net.SplitHostPort(r.RemoteAddr)
	return net.ParseIP(ra).IsLoopback()
}

func (h *Hub) isMac(r *http.Request) bool {
	c, err := r.Cookie("hop_mac")
	return err == nil && isLoopback(r) && same(c.Value, h.cfg.Admin)
}

func (h *Hub) isPhone(r *http.Request) bool {
	c, err := r.Cookie("hop_phone")
	return err == nil && same(c.Value, h.token())
}

// guard applies to every request. Only a plain address or a .local name is accepted as host, which
// stops websites from reaching Hop through a domain that they point at this Mac. Requests that change
// something also need a header that other sites cannot send.
func guard(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host := r.Host
		if hn, _, err := net.SplitHostPort(host); err == nil {
			host = hn
		}
		if net.ParseIP(strings.Trim(host, "[]")) == nil && host != "localhost" && !strings.HasSuffix(strings.ToLower(host), ".local") {
			http.Error(w, "unknown host", http.StatusForbidden)
			return
		}
		if r.Method != "GET" && r.Method != "HEAD" && r.Header.Get("X-Hop") != "1" {
			http.Error(w, "missing header", http.StatusForbidden)
			return
		}
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Frame-Options", "SAMEORIGIN")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; media-src blob:")
		next.ServeHTTP(w, r)
	})
}

func (h *Hub) routes() http.Handler {
	m := http.NewServeMux()
	mac := func(f http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if !h.isMac(r) {
				http.Error(w, "Open Hop from your Applications folder.", http.StatusForbidden)
				return
			}
			f(w, r)
		}
	}
	phone := func(f http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if !h.isPhone(r) {
				http.Error(w, "This phone is not connected. Connect it to your Mac again.", http.StatusForbidden)
				return
			}
			h.mu.Lock()
			h.phoneAt = time.Now()
			if can := r.Header.Get("X-Hop-Can"); can != "" && can != h.phoneCan { // its owner has just allowed something
				h.phoneCan, h.dirty = can, true
			}
			h.mu.Unlock()
			f(w, r)
		}
	}
	either := func(f http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if h.isMac(r) {
				f(w, r)
				return
			}
			phone(f)(w, r)
		}
	}
	m.HandleFunc("GET /api/ping", func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "hop "+version) })
	m.HandleFunc("GET /icon.png", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/icon.png") })
	m.HandleFunc("GET /qrcode.js", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/qrcode.js") })
	m.HandleFunc("GET /common.js", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/common.js") })
	m.HandleFunc("GET /app.css", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/app.css") })
	m.HandleFunc("GET /mac.css", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/mac.css") })
	m.HandleFunc("GET /stage.js", func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, web, "web/stage.js") })
	m.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		page := "web/pair.html"
		if h.isMac(r) {
			page = "web/mac.html"
		} else if h.isPhone(r) {
			page = "web/phone.html"
		}
		b, _ := web.ReadFile(page)
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(b)
	})
	m.HandleFunc("GET /open", func(w http.ResponseWriter, r *http.Request) {
		if isLoopback(r) && same(r.URL.Query().Get("k"), h.cfg.Admin) {
			setCookie(w, "hop_mac", h.cfg.Admin)
		}
		http.Redirect(w, r, "/", http.StatusSeeOther)
	})
	m.HandleFunc("GET /p/{token}", func(w http.ResponseWriter, r *http.Request) {
		if same(r.PathValue("token"), h.token()) {
			setCookie(w, "hop_phone", h.token())
		}
		http.Redirect(w, r, "/", http.StatusSeeOther)
	})
	m.HandleFunc("POST /api/pair", h.pair)
	m.HandleFunc("GET /api/who", h.who)
	m.HandleFunc("POST /api/invite/{ip}", mac(h.invite))
	m.HandleFunc("POST /api/hello", h.hello)
	m.HandleFunc("POST /api/hello/{rid}", h.helloShow)
	m.HandleFunc("GET /api/hello/{rid}", h.helloState)
	m.HandleFunc("POST /api/ask/{rid}/{yes}", mac(h.answer))
	m.HandleFunc("GET /Hop.apk", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/vnd.android.package-archive")
		w.Header().Set("Content-Disposition", `attachment; filename="Hop.apk"`)
		http.ServeFileFS(w, r, web, "web/Hop.apk")
	})
	m.HandleFunc("POST /api/open/{what}", mac(h.openThing))
	m.HandleFunc("POST /api/set/{what}", mac(h.set))

	m.HandleFunc("GET /api/events", h.events)
	m.HandleFunc("POST /api/beat", phone(func(w http.ResponseWriter, r *http.Request) {
		if v := r.Header.Get("X-Hop-Wifi"); v != "" {
			h.mu.Lock()
			h.dirty = h.dirty || bandOf(v) != bandOf(h.phoneWifi) || h.phoneCan != r.Header.Get("X-Hop-Can")
			h.phoneWifi, h.phoneCan = v, r.Header.Get("X-Hop-Can")
			h.mu.Unlock()
		}
		w.WriteHeader(204)
	}))
	m.HandleFunc("POST /api/way", either(h.choose))
	m.HandleFunc("GET /api/blue", mac(h.blueNext))
	m.HandleFunc("POST /api/blue", mac(h.blueDone))
	m.HandleFunc("POST /api/direct", phone(h.directHello))
	m.HandleFunc("POST /api/direct/{what}", mac(h.directAct))
	m.HandleFunc("GET /api/wifi", mac(h.wifiNext))
	m.HandleFunc("POST /api/wifi", mac(h.wifiDone))
	m.HandleFunc("POST /api/check", mac(h.check))
	m.HandleFunc("GET /api/batch/{batch}", phone(h.batchFiles))
	// The phone, or a guest on the page that this Mac hands out itself.
	some := func(f http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if !h.isPhone(r) && h.isGuest(r) {
				f(w, r)
				return
			}
			phone(f)(w, r)
		}
	}
	h.guestRoutes(m)
	m.HandleFunc("POST /api/guest/{what}", mac(h.guestAct))
	m.HandleFunc("POST /api/up", some(h.upStart))
	m.HandleFunc("PUT /api/up/{batch}/{file}/{n}", some(h.upChunk))
	m.HandleFunc("PUT /api/pack/{batch}", phone(h.upPack))
	m.HandleFunc("PUT /api/speed", phone(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, io.LimitReader(r.Body, 1<<30))
		w.WriteHeader(204)
	}))
	m.HandleFunc("GET /get/{batch}/{file}", phone(h.get))
	m.HandleFunc("GET /get/{batch}/pack", phone(h.getPack))
	m.HandleFunc("POST /api/cancel/{batch}", either(h.cancel))

	m.HandleFunc("POST /api/text", either(h.sendText))
	m.HandleFunc("GET /api/text/{batch}", either(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		b, _ := h.find(r.PathValue("batch"), "")
		t := ""
		if b != nil {
			t = b.Text
		}
		h.mu.Unlock()
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		fmt.Fprint(w, t)
	}))
	m.HandleFunc("GET /api/thumb/{batch}", either(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		b, _ := h.find(r.PathValue("batch"), "")
		var t []byte
		if b != nil {
			t = b.Thumb
		}
		h.mu.Unlock()
		if t == nil {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Write(t)
	}))
	m.HandleFunc("POST /api/paths", mac(func(w http.ResponseWriter, r *http.Request) {
		var q struct{ Paths []string }
		if !readJSON(w, r, &q) {
			return
		}
		if err := h.offerPaths(q.Paths); err != nil {
			http.Error(w, err.Error(), 400)
			return
		}
		w.WriteHeader(204)
	}))
	m.HandleFunc("POST /api/offer", mac(h.offer))
	m.HandleFunc("POST /api/relay/{rid}", mac(h.relay))
	m.HandleFunc("POST /api/reveal/{batch}", mac(h.reveal))
	m.HandleFunc("POST /api/launch/{batch}", mac(h.reveal))
	m.HandleFunc("GET /api/preview/{batch}", mac(h.preview))
	m.HandleFunc("POST /api/bluetooth", mac(h.bluetooth))
	m.HandleFunc("POST /api/clear", mac(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		h.batches = slices.DeleteFunc(h.batches, func(b *Batch) bool { return !b.live() })
		h.dirty = true
		h.mu.Unlock()
		w.WriteHeader(204)
	}))
	m.HandleFunc("POST /api/reset", mac(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		h.cfg.Token, h.cfg.Phone, h.code, h.phoneAt, h.dataAt = randHex(24), "", newCode(), time.Time{}, time.Time{}
		err := h.cfg.save()
		for c := range h.clients {
			if !c.mac {
				close(c.state)
				delete(h.clients, c)
			}
		}
		h.dirty = true
		h.mu.Unlock()
		h.cancelAll()
		if err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
		w.WriteHeader(204)
	}))
	m.HandleFunc("POST /api/quit", mac(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(204)
		go func() { time.Sleep(200 * time.Millisecond); h.quit() }()
	}))
	return guard(m)
}

func setCookie(w http.ResponseWriter, k, v string) {
	http.SetCookie(w, &http.Cookie{Name: k, Value: v, Path: "/", HttpOnly: true, SameSite: http.SameSiteLaxMode, MaxAge: 400 * 86400})
}

// pair accepts the six digits shown on the Mac. One try per second, new digits after ten misses.
func (h *Hub) pair(w http.ResponseWriter, r *http.Request) {
	var q struct {
		Code string `json:"code"`
	}
	if !readJSON(w, r, &q) {
		return
	}
	h.pairMu.Lock()
	defer h.pairMu.Unlock()
	h.mu.Lock()
	ok := same(q.Code, h.code)
	if ok || h.pairFail >= 9 {
		h.code, h.pairFail, h.dirty = newCode(), 0, true
	} else {
		h.pairFail++
	}
	h.mu.Unlock()
	if !ok {
		time.Sleep(time.Second)
		http.Error(w, "That code does not match. Check the six digits on your Mac.", http.StatusForbidden)
		return
	}
	setCookie(w, "hop_phone", h.token())
	w.WriteHeader(204)
}

func readJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32<<20)).Decode(v); err != nil {
		http.Error(w, "bad request", 400)
		return false
	}
	return true
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

func (h *Hub) find(bid, fid string) (*Batch, *File) {
	for _, b := range h.batches {
		if b.ID == bid {
			for _, f := range b.Files {
				if f.ID == fid {
					return b, f
				}
			}
			if fid == "" || fid == "all" {
				return b, b.Files[0]
			}
		}
	}
	return nil, nil
}

func (h *Hub) batchFiles(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	b, _ := h.find(r.PathValue("batch"), "")
	if b == nil {
		http.Error(w, "gone", http.StatusGone)
		return
	}
	writeJSON(w, map[string]any{"zip": b.Zip, "files": b.Files, "pack": packLimit})
}

func (h *Hub) notify(t string) {
	if !h.quiet {
		notify(t)
	}
}

// sendText shares a note or link in whichever direction it was not written on.
func (h *Hub) sendText(w http.ResponseWriter, r *http.Request) {
	var q struct {
		Text string `json:"text"`
		ID   string `json:"id"` // the same when it is sent again because the answer got lost
	}
	if !readJSON(w, r, &q) {
		return
	}
	q.Text = strings.TrimSpace(q.Text)
	if len(q.ID) != 16 || strings.Trim(q.ID, "0123456789abcdef") != "" {
		q.ID = randHex(8)
	}
	h.mu.Lock()
	again := slices.ContainsFunc(h.batches, func(b *Batch) bool { return b.ID == q.ID })
	h.mu.Unlock()
	if again {
		w.WriteHeader(204)
		return
	}
	if q.Text == "" || len(q.Text) > 1<<20 {
		http.Error(w, "Text can be up to 1 MB. Send longer text as a file.", 400)
		return
	}
	dir := "mac"
	if h.isMac(r) {
		dir = "phone"
	} else {
		h.notify("Text arrived from your phone")
	}
	short := []rune(strings.Join(strings.Fields(q.Text[:min(len(q.Text), 1000)]), " "))
	b := &Batch{ID: q.ID, Dir: dir, Text: q.Text, Label: strings.ToValidUTF8(string(short[:min(len(short), 160)]), ""), State: "done",
		Size: int64(len(q.Text)), At: time.Now(), stop: func() {}, Files: []*File{{ID: randHex(8), Name: "text", Done: true}}}
	h.mu.Lock()
	h.batches = append(h.batches, b)
	h.dirty = true
	h.mu.Unlock()
	w.WriteHeader(204)
}

func (h *Hub) stopBatch(b *Batch) {
	if b.live() {
		b.State = "cancelled"
		b.stop()
		h.cleanParts(b)
		h.dirty = true
	}
}

func (h *Hub) cancel(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if b, _ := h.find(r.PathValue("batch"), ""); b != nil {
		h.stopBatch(b)
	}
	w.WriteHeader(204)
}

func (h *Hub) cancelAll() {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, b := range h.batches {
		h.stopBatch(b)
	}
	if h.awake != nil {
		_ = h.awake.Process.Kill()
	}
}

// close is the last thing Hop does before it quits.
func (h *Hub) close() {
	h.cancelAll()
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.bonjour != nil {
		_ = h.bonjour.Process.Kill()
	}
}

func (h *Hub) reveal(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	b, _ := h.find(r.PathValue("batch"), "")
	p := ""
	if b != nil {
		p = b.Files[len(b.Files)-1].final
	}
	h.mu.Unlock()
	if p == "" {
		http.Error(w, "gone", http.StatusGone)
		return
	}
	if _, err := os.Stat(p); err != nil {
		http.Error(w, "That file has been moved or deleted.", http.StatusNotFound)
		return
	}
	if runtime.GOOS == "darwin" {
		if strings.HasPrefix(r.URL.Path, "/api/launch/") && openable(p) {
			_ = exec.Command("open", p).Run()
		} else {
			_ = exec.Command("open", "-R", p).Run()
		}
	}
	w.WriteHeader(204)
}

func (h *Hub) preview(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	b, f := h.find(r.PathValue("batch"), "")
	p := ""
	if b != nil && b.State == "done" && canPreview(f) {
		p = f.final
	}
	h.mu.Unlock()
	if p == "" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeFile(w, r, p)
}

func canPreview(f *File) bool {
	switch strings.ToLower(filepath.Ext(f.Name)) {
	case ".jpg", ".jpeg", ".png", ".webp", ".gif":
		return f.final != "" && f.Size < 25<<20
	}
	return false
}

// ---------- live state ----------

type view struct {
	ID    string  `json:"id"`
	Dir   string  `json:"dir"`
	Label string  `json:"label"`
	Zip   bool    `json:"zip"`
	Count int     `json:"count"`
	Done  int     `json:"done"`
	Size  int64   `json:"size"`
	Moved int64   `json:"moved"`
	Speed float64 `json:"speed"`
	State string  `json:"state"`
	Err   string  `json:"err,omitempty"`
	Pic   string  `json:"pic,omitempty"`
	Text  bool    `json:"text,omitempty"`
	Link  string  `json:"link,omitempty"`
	Took  float64 `json:"took,omitempty"`
	At    int64   `json:"at"`
	Open  bool    `json:"open,omitempty"` // the Mac can open it directly
	Guest bool    `json:"guest,omitempty"`
	From  string  `json:"from,omitempty"` // the name of a guest
}

func (h *Hub) snapshot(mac bool) []byte {
	vs := []view{}
	for i := len(h.batches) - 1; i >= 0 && len(vs) < 60; i-- {
		b := h.batches[i]
		if !mac && b.Guest != "" { // the phone has nothing to do with it
			continue
		}
		v := view{ID: b.ID, Dir: b.Dir, Label: b.Label, Zip: b.Zip, Count: max(b.count, len(b.Files)), Done: b.filesDone(), Size: b.Size,
			Moved: b.moved(), Speed: b.speed, State: b.State, Err: b.Err}
		v.Text, v.Link, v.Took = b.Text != "", link(b.Text), b.took.Seconds()
		v.At, v.Guest, v.From = b.At.UnixMilli(), b.Guest != "", b.From
		v.Open = mac && b.Dir == "mac" && b.State == "done" && v.Count == 1 && b.Files[0].final != "" && openable(b.Files[0].final)
		if b.Thumb != nil {
			v.Pic = "/api/thumb/" + b.ID
		} else if mac && b.Dir == "mac" && b.State == "done" && canPreview(b.Files[0]) {
			v.Pic = "/api/preview/" + b.ID
		}
		vs = append(vs, v)
	}
	s := map[string]any{"items": vs, "id": h.cfg.ID, "mac": strings.TrimSuffix(h.host, ".local"), "v": version, "way": h.way, "band": h.macBand, "home": h.direct.usual}
	if !mac && time.Since(h.direct.wishAt) < 20*time.Second {
		s["direct"] = map[string]any{"id": h.direct.wish, "on": h.direct.wishOn}
	}
	if !mac && h.direct.left {
		s["brief"] = true // this Mac wants its own Wi-Fi back soon
	}
	if mac {
		s["direct"] = h.directState()
		s["blue"] = h.blue.now
		s["guest"] = h.guestState()
		s["bluetooth"] = h.cfg.Blue
		s["via"] = h.via()
		s["pband"] = bandOf(h.phoneWifi)
		s["can"] = h.phoneCan
		s["phone"] = h.phoneHere()
		s["code"] = h.code
		s["token"] = h.cfg.Token
		s["port"] = h.cfg.Port
		s["addrs"] = h.addrs
		s["host"] = h.host
		s["pname"] = h.cfg.Phone
		s["save"] = shortPath(h.saveDir)
		s["login"] = startsAtLogin()
		as := []map[string]string{}
		for _, a := range h.asks {
			if a.State == "waiting" {
				as = append(as, map[string]string{"rid": a.ID, "name": a.Name, "num": a.Num})
			}
		}
		slices.SortFunc(as, func(a, b map[string]string) int { return strings.Compare(a["rid"], b["rid"]) })
		s["asks"] = as
		s["near"] = h.nearby()
	}
	b, _ := json.Marshal(s)
	return b
}

func (h *Hub) phoneHere() bool {
	open := false
	for c := range h.clients {
		open = open || !c.mac
	}
	// On a full link the small "still here" messages can be late while files keep arriving.
	return open && time.Since(h.phoneAt) < 40*time.Second || time.Since(h.dataAt) < 10*time.Second
}

func (h *Hub) events(w http.ResponseWriter, r *http.Request) {
	mac := h.isMac(r)
	if !mac && !h.isPhone(r) {
		http.Error(w, "not connected", http.StatusForbidden)
		return
	}
	cid := r.URL.Query().Get("cid")
	c := &client{mac: mac, own: r.URL.Query().Has("own"), state: make(chan []byte, 1), pulls: make(chan *pull), bye: make(chan struct{}, 1)}
	h.mu.Lock()
	h.clients[c] = true
	if mac {
		// Opening Hop again should not pile up windows. One that is still sending stays, and Hop's own
		// window always does: a browser window left over from before must give way to it.
		h.windows[cid] = c
		own := false
		for _, o := range h.windows {
			own = own || o.own
		}
		for id, o := range h.windows {
			if o.own || h.holds(id) || (id == cid && !own) {
				continue
			}
			select {
			case o.bye <- struct{}{}:
			default:
			}
		}
	} else {
		h.phoneAt = time.Now()
		name := "Your phone"
		if n := nameOf(r); n != "" {
			name = phoneName(n)
		}
		if name != h.cfg.Phone {
			h.cfg.Phone = name
			if err := h.cfg.save(); err != nil {
				log.Print(err)
			}
		}
		h.phoneIP, _, _ = net.SplitHostPort(r.RemoteAddr)
		h.phoneWifi, h.phoneCan = r.Header.Get("X-Hop-Wifi"), r.Header.Get("X-Hop-Can")
		if h.phoneIP != blueIP && h.way != "blue" {
			h.wantBlue(false) // it is no longer needed
		} else {
			h.wakeBlue()
		}
		log.Printf("phone connected: %.300q %q", r.UserAgent(), name)
	}
	first := h.snapshot(mac)
	h.dirty = true
	h.mu.Unlock()
	defer func() {
		h.mu.Lock()
		delete(h.clients, c)
		if mac && h.windows[cid] == c {
			delete(h.windows, cid)
			// The window may only be reconnecting, so give it a moment before withdrawing its files.
			time.AfterFunc(8*time.Second, func() {
				h.mu.Lock()
				defer h.mu.Unlock()
				if h.windows[cid] == nil {
					for _, b := range h.batches {
						if b.Owner == cid && b.live() {
							h.stopBatch(b)
							b.Err = "The Hop window on the Mac was closed"
						}
					}
				}
			})
		}
		h.dirty = true
		h.mu.Unlock()
	}()
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-store")
	rc := http.NewResponseController(w)
	send := func(ev string, b []byte) error {
		_ = rc.SetWriteDeadline(time.Now().Add(20 * time.Second))
		if _, err := fmt.Fprintf(w, "event: %s\ndata: %s\n\n", ev, b); err != nil {
			return err
		}
		return rc.Flush()
	}
	if send("state", first) != nil {
		return
	}
	t := time.NewTicker(5 * time.Second)
	defer t.Stop()
	for {
		var err error
		select {
		case <-r.Context().Done():
			return
		case b, ok := <-c.state:
			if !ok {
				return
			}
			err = send("state", b)
		case p := <-c.pulls:
			b, _ := json.Marshal(p)
			err = send("pull", b)
		case <-c.bye:
			err = send("bye", []byte("{}"))
		case <-t.C:
			err = send("tick", []byte("{}"))
		}
		if err != nil {
			return
		}
	}
}

// holds tells whether a window still has files that the phone has not taken.
func (h *Hub) holds(cid string) bool {
	for _, b := range h.batches {
		if b.Owner == cid && b.live() {
			return true
		}
	}
	return false
}

// loop pushes changes to open pages a few times a second and tracks speed.
func (h *Hub) loop() {
	var n int
	var phone bool
	mode := "off"
	const step = 250 * time.Millisecond
	for range time.Tick(step) {
		n++
		var addrs []string
		usual := false
		if n%12 == 1 {
			addrs, usual = addresses(), h.direct.onWifi(h.wifiPort())
		}
		h.mu.Lock()
		if n%8 == 0 && len(h.asks)+len(h.near) > 0 {
			h.sweepAsks()
		}
		if addrs != nil {
			if !slices.Equal(addrs, h.addrs) {
				h.addrs, h.dirty = addrs, true
			}
			if usual != h.direct.usual {
				h.direct.usual, h.dirty = usual, true
			}
		}
		busy := false
		for _, b := range h.batches {
			if !b.live() {
				b.speed = 0
				continue
			}
			if n%2 == 0 {
				m := b.moved()
				now := float64(max(0, m-b.lastSeen)) / (2 * step).Seconds()
				b.lastSeen = m
				if b.speed == 0 {
					b.speed = now
				} else {
					b.speed = b.speed*0.75 + now*0.25
				}
			}
			if b.State == "moving" {
				busy = true
				if time.Since(b.lastMove) > 8*time.Second {
					b.State, b.speed, h.dirty = "paused", 0, true
				}
			}
		}
		h.keepAwake(busy)
		if p := h.phoneHere(); p != phone {
			phone, h.dirty = p, true
		}
		h.restBlue()
		if m := h.blueMode(); m != mode {
			mode = m
			h.wakeBlue()
		}
		if h.dirty {
			h.dirty = false
			h.saveHistory()
			ms, ps := h.snapshot(true), h.snapshot(false)
			for c := range h.clients {
				b := ps
				if c.mac {
					b = ms
				}
				select {
				case <-c.state: // drop a stale update nobody has read
				default:
				}
				select {
				case c.state <- b:
				default:
				}
			}
		}
		h.mu.Unlock()
	}
}

// keepAwake stops the Mac from sleeping in the middle of a transfer.
func (h *Hub) keepAwake(busy bool) {
	if runtime.GOOS != "darwin" {
		return
	}
	if busy && h.awake == nil {
		c := exec.Command("caffeinate", "-i", "-w", fmt.Sprint(os.Getpid()))
		if err := c.Start(); err != nil {
			log.Print(err)
			return
		}
		h.awake = c
		go c.Wait()
	} else if !busy && h.awake != nil {
		_ = h.awake.Process.Kill()
		h.awake = nil
	}
}
