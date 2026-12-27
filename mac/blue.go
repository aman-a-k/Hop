package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"sync/atomic"
	"time"
)

// Three ways lead to the phone. Hop picks by itself, which is called auto, or either side can choose one:
//
//	wifi    both are on the same network
//	direct  the phone makes a network for this Mac alone (direct.go)
//	blue    Bluetooth: slow, but it needs no network, and this Mac stays on its Wi-Fi
//
// By itself Hop takes the network that both are on. Without one, the phone asks for this Mac over Bluetooth as soon as
// Hop is open there, and Hop's window answers. Files start that way, and move to something faster when there is any. A
// Mac that is on a Wi-Fi never leaves it for that, unless someone chooses Direct.
//
// For Bluetooth the phone announces itself, and Hop's window opens a channel to it (blue_darwin.go). It has to be the
// window, because macOS asks a person before an app may use Bluetooth. There is nothing to pair in the system's
// settings: what goes through the channel is the same encrypted connection as over Wi-Fi (tunnel.go).

// A phone that comes in over Bluetooth gets this address. It is one that is set aside for examples, so no phone has it.
const blueIP = "198.51.100.66"

type blue struct {
	want   bool          // someone chose Bluetooth, the phone asked for it, or it is needed to agree on a direct link
	since  time.Time     // when that began
	wake   chan struct{} // closed when the window should look again at what to do
	port   int           // where the window brings the phone's connections
	helper time.Time     // when the window last asked
	now    blueNews
}

// blueNews is what Hop's window tells about Bluetooth.
type blueNews struct {
	State string `json:"state"`          // empty, or one of: ask, look, join, up
	Long  bool   `json:"long,omitempty"` // it has been looking for a while
	Err   string `json:"err,omitempty"`
	Fix   string `json:"fix,omitempty"` // which settings would help: privacy or bluetooth
	Log   string `json:"-"`
	Asked bool   `json:"-"` // the phone wants Bluetooth
}

type blueJob struct {
	Mode string // off, on, or listen: only answer a phone that asks for this Mac
	Port int
	ID   string
	New  bool // this Mac knows no phone yet, so any that asks may come
}

// blueConn makes a connection that came through the tunnel look like one from outside, which it is. Requests from
// this Mac itself are trusted more.
type blueConn struct{ net.Conn }

func (blueConn) RemoteAddr() net.Addr { return &net.TCPAddr{IP: net.ParseIP(blueIP), Port: 1} }

type blueListener struct{ net.Listener }

func (l blueListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	if t, ok := c.(*net.TCPConn); ok {
		_ = t.SetWriteBuffer(tunnelRoom) // what waits here counts as sent, so let it be little
	}
	return blueConn{c}, nil
}

// serveBlue opens the door for phones that come over Bluetooth.
func (h *Hub) serveBlue(srv *http.Server, t *tls.Config) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		log.Print("bluetooth: ", err)
		return
	}
	h.mu.Lock()
	h.blue.port = ln.Addr().(*net.TCPAddr).Port
	h.mu.Unlock()
	go srv.Serve(newMux(blueListener{ln}, t))
}

// via tells how the phone is connected now.
func (h *Hub) via() string {
	switch {
	case !h.phoneHere():
		return ""
	case h.phoneIP == blueIP:
		return "blue"
	case h.directOn():
		return "direct"
	}
	return "wifi"
}

func (h *Hub) wantBlue(yes bool) {
	if yes && !h.blue.want {
		h.blue.since = time.Now()
	}
	if h.blue.want = yes; !yes {
		h.blue.now = blueNews{}
	}
	h.wakeBlue()
}

func (h *Hub) wakeBlue() {
	close(h.blue.wake)
	h.blue.wake, h.dirty = make(chan struct{}), true
}

// choose is a click on one of the ways, on this Mac or on the phone.
func (h *Hub) choose(w http.ResponseWriter, r *http.Request) {
	var q struct{ Way string }
	if !readJSON(w, r, &q) {
		return
	}
	h.mu.Lock()
	via, direct := h.via(), h.direct.joined || h.direct.joining || h.directOn()
	switch q.Way {
	case "auto", "wifi", "blue":
		h.direct.err = ""
		h.wantBlue(q.Way == "blue" || q.Way == "auto" && via == "blue")
	case "direct":
		// When Bluetooth is the only link, the two agree on the direct one through it, and then it closes.
		h.wantBlue(via == "blue")
	default:
		h.mu.Unlock()
		http.Error(w, "bad request", 400)
		return
	}
	h.way = q.Way
	h.mu.Unlock()
	if q.Way == "direct" {
		h.directDo("on")
	} else if direct {
		h.directDo("off")
	}
	w.WriteHeader(204)
}

// settle makes the choice match what there is, after a direct link has ended or could not be made.
func (h *Hub) settle() {
	if v := h.via(); h.way == "direct" && v != "direct" && (v != "" || h.direct.err == "") {
		h.way = "auto"
	}
	h.dirty = true
}

// silent is true when nothing came from the phone for a while. That is too early to call it gone, but not too early to
// listen for it over Bluetooth.
func (h *Hub) silent() bool {
	return time.Since(h.phoneAt) > 13*time.Second && time.Since(h.dataAt) > 5*time.Second
}

func (h *Hub) blueMode() string {
	switch {
	case h.blue.want:
		return "on"
	case h.cfg.Blue && (!h.phoneHere() || h.silent()) && !h.direct.joining && !h.direct.joined:
		if h.way == "auto" && h.waiting() {
			return "on" // files wait here, so go to the phone even if nobody has opened Hop there
		}
		return "listen"
	}
	return "off"
}

// waiting tells whether files are here for a phone that is away.
func (h *Hub) waiting() bool {
	return slices.ContainsFunc(h.batches, func(b *Batch) bool { return b.Dir == "phone" && b.Guest == "" && b.live() })
}

// restBlue lets go of Bluetooth when the phone that asked for it has been gone for a while. The next time it asks again.
func (h *Hub) restBlue() {
	if h.way == "auto" && h.blue.want && !h.phoneHere() && len(h.asks) == 0 && time.Since(h.phoneAt) > time.Minute && time.Since(h.blue.since) > 90*time.Second {
		h.wantBlue(false)
	}
}

// blueNext tells the window what to do. It answers at once when that has changed, and otherwise after a while.
func (h *Hub) blueNext(w http.ResponseWriter, r *http.Request) {
	end := time.After(20 * time.Second)
	for {
		h.mu.Lock()
		h.blue.helper = time.Now()
		j, wake := blueJob{h.blueMode(), h.blue.port, h.cfg.ID, h.cfg.Phone == ""}, h.blue.wake
		h.mu.Unlock()
		if j.Mode != r.URL.Query().Get("mode") {
			writeJSON(w, j)
			return
		}
		select {
		case <-wake:
		case <-end:
			w.WriteHeader(204)
			return
		case <-r.Context().Done():
			return
		}
	}
}

func (h *Hub) blueDone(w http.ResponseWriter, r *http.Request) {
	var n struct {
		blueNews
		Log   string
		Asked bool
	}
	if !readJSON(w, r, &n) {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if n.Asked && !h.blue.want && (!h.phoneHere() || h.silent()) {
		if h.way != "auto" {
			h.way = "blue"
		}
		h.wantBlue(true)
	}
	if h.blue.want {
		h.blue.now, h.dirty = n.blueNews, true
	}
	if n.Log != "" {
		h.blueLog = oneLine(n.Log, 300)
		log.Print("bluetooth: ", h.blueLog)
	}
	if n.State == "up" && !h.cfg.Blue {
		h.cfg.Blue = true
		if err := h.cfg.save(); err != nil {
			log.Print(err)
		}
	}
	w.WriteHeader(204)
}

// ---------- in Hop's window ----------

// A radio finds the phone and opens a channel to it. It returns when it has one or when ctx ends.
// While listen is true it only goes to a phone that asks for it.
type radio func(ctx context.Context, j blueJob, listen *atomic.Bool, tell func(blueNews)) (io.ReadWriteCloser, error)

// blueHelper does what the background copy wants done with Bluetooth, for as long as the window's process lives.
func blueHelper(cfg func() *Config, find radio) {
	mode, stop := "off", context.CancelFunc(func() {})
	var listen atomic.Bool
	ask := func(method, query string, body io.Reader) (*http.Response, error) {
		c := cfg()
		return call(fmt.Sprintf("http://127.0.0.1:%d/api/blue%s", c.Port, query), "hop_mac="+c.Admin, method, body)
	}
	news := make(chan blueNews, 64)
	tell := func(n blueNews) {
		select {
		case news <- n:
		default: // nobody is listening
		}
	}
	report := func(n blueNews) {
		b, _ := json.Marshal(struct {
			blueNews
			Log   string
			Asked bool
		}{n, n.Log, n.Asked})
		if r, err := ask("POST", "", bytes.NewReader(b)); err == nil {
			r.Body.Close()
		}
	}
	go func() { // one after the other, and never in the way of the window
		for n := range news {
			report(n)
		}
	}()
	for {
		var j blueJob
		r, err := ask("GET", "?mode="+url.QueryEscape(mode), nil)
		if err == nil {
			if r.StatusCode == 200 {
				err = json.NewDecoder(r.Body).Decode(&j)
			} else if r.StatusCode != 204 {
				err = errors.New(r.Status)
			}
			r.Body.Close()
		}
		if err != nil { // the background copy is not running just now
			stop()
			mode = "off"
			time.Sleep(3 * time.Second)
			continue
		}
		if j.Mode == "" || j.Mode == mode {
			continue
		}
		listen.Store(j.Mode == "listen")
		if j.Mode == "off" {
			stop()
		} else if mode == "off" {
			var ctx context.Context
			ctx, stop = context.WithCancel(context.Background())
			go blueWork(ctx, j, &listen, find, tell)
		}
		mode = j.Mode
	}
}

func blueWork(ctx context.Context, j blueJob, listen *atomic.Bool, find radio, tell func(blueNews)) {
	for fails := 0; ctx.Err() == nil; {
		line, err := find(ctx, j, listen, tell)
		if err != nil {
			if ctx.Err() == nil {
				n := blueNews{State: "look", Log: err.Error()}
				if fails++; fails > 2 {
					n.Err = "Your phone is near, but Bluetooth does not connect. Turn Bluetooth off and on, on the phone and on this Mac."
				}
				tell(n)
				select {
				case <-ctx.Done():
				case <-time.After(2 * time.Second):
				}
			}
			continue
		}
		fails = 0
		start := time.Now()
		tell(blueNews{State: "up"})
		end := context.AfterFunc(ctx, func() { line.Close() })
		err = carry(line, func() (net.Conn, error) {
			c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", j.Port))
			if err == nil {
				_ = c.(*net.TCPConn).SetReadBuffer(tunnelRoom)
			}
			return c, err
		})
		end()
		if ctx.Err() == nil {
			tell(blueNews{State: "look", Log: fmt.Sprintf("the channel closed after %s: %s", time.Since(start).Round(time.Second), strings.TrimSpace(err.Error()))})
		}
	}
}
