package main

// Guests: people without Hop, who scan a QR code and send from their browser.
//
// The code opens Hop's website with a secret in it. The guest's browser and this Mac leave each other one locked
// note there, and then talk directly, encrypted, over WebRTC. The steps are the ones in website/public/app/peer.js,
// which also describes the messages. Without internet, a second code opens the same page from this Mac itself.

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path"
	"runtime"
	"slices"
	"strings"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
)

//go:generate sh -c "rm -rf guest && mkdir -p guest/app guest/img && cp ../website/public/send.html guest/ && cp ../website/public/app/* guest/app/ && cp ../website/public/img/icon.png ../website/public/img/apple-touch-icon.png guest/img/"

//go:embed guest
var guestPage embed.FS

const (
	guestSite  = "https://hop-mac-android.vercel.app"
	guestPiece = 60 << 10 // browsers take messages up to 64 KB from everyone
	guestAhead = 8 << 20  // how much may be under way that the other side has not saved yet
	guestStay  = 3 * time.Minute
	nearGuest  = "near" // the Guest of a batch that came over this Mac's own page
)

type guests struct {
	open    bool // the code is on the screen
	secret  string
	site    string
	offline bool // the website is out of reach
	since   time.Time
	running bool
	people  map[string]*person
	ice     []webrtc.ICEServer
}

// person is one guest. They outlive a lost link: their browser comes back and goes on where it stopped.
type person struct {
	id, name string
	n, k     int // which note of theirs was answered last
	note     []byte
	pc       *webrtc.PeerConnection
	dc       *webrtc.DataChannel
	on       bool
	gone     time.Time
	lists    map[string]*upReq // file lists that are still coming
	in       map[string]*Batch
	now      *Batch // the file that the next bytes belong to
	file     *File
	told     int64
	out      *sending
	more     chan struct{} // there is something new to send
}

type sending struct {
	b     *Batch
	at    chan [2]int64
	saved int64
	sent  int64
	done  bool
	moved chan struct{}
}

type word struct {
	T     string   `json:"t"`
	ID    string   `json:"id,omitempty"`
	Name  string   `json:"name,omitempty"`
	Why   string   `json:"why,omitempty"`
	I     int64    `json:"i"`
	At    int64    `json:"at"`
	N     int64    `json:"n"`
	More  bool     `json:"more,omitempty"`
	Files []upFile `json:"files,omitempty"`
}

// ---------- the locked notes ----------

func sha(s string) []byte { b := sha256.Sum256([]byte(s)); return b[:] }

func (g *guests) lock() cipher.AEAD {
	c, _ := aes.NewCipher(sha("hop key " + g.secret))
	a, _ := cipher.NewGCM(c)
	return a
}

func (g *guests) place(name string) string {
	return g.site + "/api/box?id=" + hex.EncodeToString(sha("hop box " + g.secret + " " + name))[:32]
}

func (g *guests) near() string { return hex.EncodeToString(sha("hop near " + g.secret))[:32] }

type notes struct {
	lock  cipher.AEAD
	place func(string) string
	web   *http.Client
}

func (n notes) put(name string, v any) error {
	b, _ := json.Marshal(v)
	iv := make([]byte, 12)
	if _, err := rand.Read(iv); err != nil {
		return err
	}
	r, err := n.web.Post(n.place(name), "text/plain", strings.NewReader(base64.RawURLEncoding.EncodeToString(n.lock.Seal(iv, iv, b, nil))))
	if err != nil {
		return err
	}
	r.Body.Close()
	if r.StatusCode >= 300 {
		return fmt.Errorf("the website answered %d", r.StatusCode)
	}
	return nil
}

func (n notes) get(name string, v any) (bool, error) {
	r, err := n.web.Get(n.place(name))
	if err != nil {
		return false, err
	}
	defer r.Body.Close()
	if r.StatusCode == http.StatusNoContent {
		return false, nil
	}
	if r.StatusCode != http.StatusOK {
		return false, fmt.Errorf("the website answered %d", r.StatusCode)
	}
	t, err := io.ReadAll(io.LimitReader(r.Body, 64<<10))
	if err != nil {
		return false, err
	}
	b, err := base64.RawURLEncoding.DecodeString(string(t))
	if err != nil || len(b) < 12 {
		return false, nil
	}
	p, err := n.lock.Open(nil, b[:12], b[12:], nil)
	return err == nil && json.Unmarshal(p, v) == nil, nil // a note that does not open is not from someone with the code
}

type knock struct {
	G    string `json:"g"`
	N    int    `json:"n"`
	K    int    `json:"k"`
	Name string `json:"name"`
	SDP  string `json:"sdp"`
}

// ---------- opening and closing the code ----------

func (h *Hub) guestAct(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	g := &h.guests
	switch r.PathValue("what") {
	case "open":
		if g.site == "" {
			g.site = guestSite
			if s := os.Getenv("HOP_SITE"); s != "" { // for the tests
				g.site = s
			}
		}
		if g.ice == nil {
			g.ice = []webrtc.ICEServer{{URLs: []string{"stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478"}}}
		}
		if g.people == nil {
			g.people = map[string]*person{}
		}
		if g.secret == "" || !h.guestsHere() {
			b := make([]byte, 16)
			if _, err := rand.Read(b); err != nil {
				http.Error(w, err.Error(), 500)
				return
			}
			g.secret = base64.RawURLEncoding.EncodeToString(b) // a new code each time, so an old photo of one is worth nothing
		}
		g.open, g.since, g.offline = true, time.Now(), false
		if !g.running {
			g.running = true
			go h.guestLoop()
		}
	case "close":
		g.open = false
		for _, p := range g.people {
			if !h.guestBusy(p) {
				p.leave()
			}
		}
	default:
		http.NotFound(w, r)
		return
	}
	h.dirty = true
	w.WriteHeader(204)
}

// guestsHere tells whether someone is connected or in the middle of something.
func (h *Hub) guestsHere() bool {
	for _, p := range h.guests.people {
		if p.on || h.guestBusy(p) {
			return true
		}
	}
	return slices.ContainsFunc(h.batches, func(b *Batch) bool { return b.Guest == nearGuest && b.live() })
}

func (h *Hub) guestBusy(p *person) bool {
	return slices.ContainsFunc(h.batches, func(b *Batch) bool { return b.Guest == p.id && b.live() })
}

func (p *person) leave() {
	if p.on {
		p.say(word{T: "bye"})
	}
	p.on, p.gone = false, time.Now()
	if pc := p.pc; pc != nil {
		p.pc = nil
		time.AfterFunc(500*time.Millisecond, func() { pc.Close() }) // so that the goodbye gets through
	}
}

func (p *person) say(m word) {
	if p.dc != nil {
		b, _ := json.Marshal(m)
		_ = p.dc.SendText(string(b))
	}
}

func (h *Hub) guestState() map[string]any {
	g := &h.guests
	ps := []map[string]any{}
	for _, p := range g.people {
		if p.on {
			ps = append(ps, map[string]any{"id": p.id, "name": p.name})
		}
	}
	slices.SortFunc(ps, func(a, b map[string]any) int { return strings.Compare(a["id"].(string), b["id"].(string)) })
	s := map[string]any{"open": g.open, "offline": g.offline, "people": ps}
	if g.open {
		s["link"], s["near"] = g.site+"/send#"+g.secret, g.near()
	}
	return s
}

// guestLoop looks for guests while the code is shown, and stays for the ones who are in the middle of something.
func (h *Hub) guestLoop() {
	web := &http.Client{Timeout: 8 * time.Second}
	for {
		h.mu.Lock()
		g := &h.guests
		for id, p := range g.people {
			if !p.on && time.Since(p.gone) > guestStay || !p.on && !g.open && !h.guestBusy(p) {
				for _, b := range h.batches {
					if b.Guest == id && b.live() {
						h.stopBatch(b)
						b.State, b.Err = "failed", p.name+" left before everything was there"
					}
				}
				p.leave()
				delete(g.people, id)
			} else if p.on && !g.open && !h.guestBusy(p) {
				p.leave()
			}
		}
		if g.open && time.Since(g.since) > 30*time.Minute && !h.guestsHere() {
			g.open, h.dirty = false, true // a forgotten code does not stay valid
		}
		if !g.open && len(g.people) == 0 {
			g.running = false
			h.mu.Unlock()
			return
		}
		box, age := notes{g.lock(), (&guests{secret: g.secret, site: g.site}).place, web}, time.Since(g.since)
		h.mu.Unlock()

		var o knock
		ok, err := box.get("offer", &o)
		h.mu.Lock()
		if g.offline != (err != nil) {
			g.offline, h.dirty = err != nil, true
		}
		h.mu.Unlock()
		if ok && goodID(o.G) {
			h.guestAnswer(box, o)
		}
		if age < 3*time.Minute {
			time.Sleep(time.Second)
		} else {
			time.Sleep(3 * time.Second)
		}
	}
}

func (h *Hub) guestAnswer(box notes, o knock) {
	h.mu.Lock()
	g := &h.guests
	p := g.people[o.G]
	if p != nil && p.n >= o.N {
		note := p.note
		again := p.n == o.N && p.k != o.K && note != nil // it did not arrive
		p.k = o.K
		h.mu.Unlock()
		if again {
			_ = box.put(fmt.Sprintf("answer %s %d", o.G, o.N), json.RawMessage(note))
		}
		return
	}
	if p == nil {
		if !g.open || len(g.people) >= 20 {
			h.mu.Unlock()
			_ = box.put(fmt.Sprintf("answer %s %d", o.G, o.N), map[string]bool{"no": true})
			return
		}
		p = &person{id: o.G, gone: time.Now(), lists: map[string]*upReq{}, in: map[string]*Batch{}, more: make(chan struct{}, 1)}
		g.people[o.G] = p
	}
	if p.name = oneLine(o.Name, 40); p.name == "" {
		p.name = "Someone"
	}
	p.n, p.k, p.note, p.gone, g.since = o.N, o.K, nil, time.Now(), time.Now()
	old := p.pc
	p.pc = nil
	servers, name := g.ice, strings.TrimSuffix(h.host, ".local")
	h.mu.Unlock()
	if old != nil {
		old.Close()
	}
	go func() { // the next guest does not have to wait for this one
		if err := h.guestLink(box, p, o, servers, name); err != nil {
			log.Print("guest: ", err)
		}
	}()
}

func (h *Hub) guestLink(box notes, p *person, o knock, servers []webrtc.ICEServer, name string) error {
	var se webrtc.SettingEngine
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeQueryOnly) // browsers hide their address behind a .local name
	se.SetICETimeouts(7*time.Second, 15*time.Second, 2*time.Second)
	se.SetSCTPMaxReceiveBufferSize(8 << 20)
	se.SetIncludeLoopbackCandidate(runtime.GOOS != "darwin") // the tests run on one computer
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(se)).NewPeerConnection(webrtc.Configuration{ICEServers: servers})
	if err != nil {
		return err
	}
	h.mu.Lock()
	if p.n != o.N {
		h.mu.Unlock()
		return pc.Close()
	}
	p.pc = pc
	h.mu.Unlock()
	ctx, stop := context.WithCancel(context.Background())
	pc.OnConnectionStateChange(func(s webrtc.PeerConnectionState) {
		if s == webrtc.PeerConnectionStateFailed || s == webrtc.PeerConnectionStateClosed || s == webrtc.PeerConnectionStateDisconnected {
			stop()
			h.guestLost(p, pc)
		}
	})
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		dc.OnOpen(func() {
			h.mu.Lock()
			if p.pc != pc {
				h.mu.Unlock()
				return
			}
			p.dc, p.on, p.now, p.file, h.dirty = dc, true, nil, nil, true
			p.say(word{T: "hi", Name: name})
			h.mu.Unlock()
			go h.guestSend(ctx, p, dc)
		})
		dc.OnClose(func() { stop(); h.guestLost(p, pc) })
		dc.OnMessage(func(m webrtc.DataChannelMessage) { // one after the other. While one is written, the sender waits.
			h.mu.Lock()
			current := p.pc == pc
			h.mu.Unlock()
			if !current {
				return
			}
			if m.IsString {
				h.guestHeard(p, m.Data)
			} else {
				h.guestBytes(p, m.Data)
			}
		})
	})
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: o.SDP}); err != nil {
		stop()
		return errors.Join(err, pc.Close())
	}
	a, err := pc.CreateAnswer(nil)
	if err == nil {
		all := webrtc.GatheringCompletePromise(pc)
		if err = pc.SetLocalDescription(a); err == nil {
			select {
			case <-all:
			case <-time.After(2500 * time.Millisecond):
			}
		}
	}
	if err != nil {
		stop()
		return errors.Join(err, pc.Close())
	}
	note, _ := json.Marshal(map[string]string{"name": name, "sdp": pc.LocalDescription().SDP})
	h.mu.Lock()
	p.note = note
	h.mu.Unlock()
	time.AfterFunc(40*time.Second, func() { // a guest who never got through
		h.mu.Lock()
		dead := p.pc == pc && !p.on
		h.mu.Unlock()
		if dead {
			pc.Close()
		}
	})
	return box.put(fmt.Sprintf("answer %s %d", o.G, o.N), json.RawMessage(note))
}

func (h *Hub) guestLost(p *person, pc *webrtc.PeerConnection) {
	h.mu.Lock()
	mine := p.pc == pc
	if mine {
		p.pc, p.dc, p.on, p.gone, h.dirty = nil, nil, false, time.Now(), true
	}
	h.mu.Unlock()
	if mine {
		go pc.Close()
	}
}

// ---------- what a guest sends ----------

func (h *Hub) guestHeard(p *person, data []byte) {
	var m word
	if json.Unmarshal(data, &m) != nil {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.dirty = true
	s := p.out
	if s != nil && s.b.ID != m.ID {
		s = nil
	}
	switch m.T {
	case "hi":
		if n := oneLine(m.Name, 40); n != "" {
			p.name = n
		}
	case "bye":
		p.leave()
	case "files":
		h.guestFiles(p, m)
	case "file":
		b := p.in[m.ID]
		if b == nil || !b.live() || m.I < 0 || m.I >= int64(len(b.Files)) || b.Files[m.I].Done || b.Files[m.I].moved != m.At {
			return
		}
		p.now, p.file = b, b.Files[m.I]
		err := h.openPart(p.file)
		if err == nil && p.file.Size == 0 {
			err = h.guestDone(p)
		}
		if err != nil {
			h.guestFail(b, "Could not write to disk: "+err.Error())
		}
	case "go":
		if s != nil {
			select {
			case s.at <- [2]int64{m.I, m.At}:
			default:
			}
		}
	case "got", "done":
		if s != nil {
			s.saved, s.done = max(s.saved, m.N), m.T == "done"
			s.wake()
		}
	case "stop":
		b := p.in[m.ID]
		if s != nil {
			b = s.b
		}
		if b != nil && b.live() {
			b.Err = "Cancelled by " + p.name
			h.stopBatch(b)
		}
	}
}

func (s *sending) wake() {
	select {
	case s.moved <- struct{}{}:
	default:
	}
}

func (h *Hub) guestFiles(p *person, m word) {
	if len(m.ID) == 0 || len(m.ID) > 40 {
		return
	}
	b := p.in[m.ID]
	if b == nil {
		q := p.lists[m.ID]
		if q == nil {
			if len(p.lists) > 20 {
				return
			}
			q = &upReq{}
			p.lists[m.ID] = q
		}
		if q.Files = append(q.Files, m.Files...); len(q.Files) > 20000 {
			delete(p.lists, m.ID)
			p.say(word{T: "stop", ID: m.ID, Why: "Send up to 20,000 files at once."})
			return
		}
		if m.More {
			return
		}
		delete(p.lists, m.ID)
		var why string
		if b, _, why = h.newBatch(q, p.id, p.name); why != "" {
			p.say(word{T: "stop", ID: m.ID, Why: why})
			return
		}
		p.in[m.ID] = b
		id := m.ID
		context.AfterFunc(b.ctx, func() { // cancelled on this Mac, or the disk is full
			h.mu.Lock()
			defer h.mu.Unlock()
			why := b.Err
			if why == "" {
				why = "Cancelled on the Mac"
			}
			p.say(word{T: "stop", ID: id, Why: why})
		})
	} else if m.More {
		return
	}
	switch {
	case b.State == "done":
		p.say(word{T: "done", ID: m.ID})
	case !b.live():
		p.say(word{T: "stop", ID: m.ID, Why: "Cancelled on the Mac"})
	default:
		i := slices.IndexFunc(b.Files, func(f *File) bool { return !f.Done })
		b.State, b.lastMove = "moving", time.Now()
		p.told = b.moved()
		p.say(word{T: "go", ID: m.ID, I: int64(i), At: b.Files[i].moved})
	}
}

func (h *Hub) guestFail(b *Batch, why string) {
	if b.live() {
		b.State, b.Err, h.dirty = "failed", why, true
		b.stop()
		h.cleanParts(b)
	}
}

func (h *Hub) guestBytes(p *person, data []byte) {
	h.mu.Lock()
	b, f := p.now, p.file
	if b == nil || !b.live() || f.Done || f.f == nil {
		h.mu.Unlock()
		return
	}
	fd, at := f.f, f.moved
	if at+int64(len(data)) > f.Size {
		h.guestFail(b, "The file is longer than announced")
		h.mu.Unlock()
		return
	}
	h.mu.Unlock()
	_, err := fd.WriteAt(data, at)
	h.mu.Lock()
	defer h.mu.Unlock()
	if !b.live() {
		return
	}
	if err != nil {
		h.guestFail(b, "Could not write to disk: "+err.Error())
		return
	}
	f.moved += int64(len(data))
	b.State, h.dirty = "moving", true
	b.mark()
	if f.moved == f.Size {
		if err := h.guestDone(p); err != nil {
			h.guestFail(b, "Could not write to disk: "+err.Error())
		}
	} else if n := b.moved(); n-p.told >= 1<<20 {
		p.told = n
		p.say(word{T: "got", ID: p.idOf(b), N: n})
	}
}

func (h *Hub) guestDone(p *person) error {
	b := p.now
	if err := h.finish(b, p.file); err != nil {
		return err
	}
	p.told = b.moved()
	p.say(word{T: "got", ID: p.idOf(b), N: p.told})
	if b.State == "done" {
		p.say(word{T: "done", ID: p.idOf(b)})
	}
	return nil
}

func (p *person) idOf(b *Batch) string {
	for id, x := range p.in {
		if x == b {
			return id
		}
	}
	return ""
}

// ---------- what this Mac sends to a guest ----------

func (h *Hub) guestSend(ctx context.Context, p *person, dc *webrtc.DataChannel) {
	for ctx.Err() == nil {
		h.mu.Lock()
		var next *Batch
		for _, b := range h.batches {
			if b.Guest == p.id && b.Dir == "phone" && b.live() {
				next = b
				break
			}
		}
		h.mu.Unlock()
		if next == nil {
			select {
			case <-ctx.Done():
			case <-p.more:
			}
			continue
		}
		s := &sending{b: next, at: make(chan [2]int64, 1), moved: make(chan struct{}, 1)}
		h.mu.Lock()
		p.out = s
		h.mu.Unlock()
		err := h.guestPush(ctx, p, dc, s)
		h.mu.Lock()
		p.out, h.dirty = nil, true
		switch {
		case err == nil:
			next.State = "done"
			next.mark()
			log.Print("sent to a guest ", next.report())
		case !next.live(): // cancelled
		case ctx.Err() != nil:
			next.State = "paused"
		default:
			h.guestFail(next, err.Error())
		}
		h.mu.Unlock()
	}
}

func (h *Hub) guestPush(ctx context.Context, p *person, dc *webrtc.DataChannel, s *sending) error {
	b := s.b
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(b.ctx, func() {
		p.say(word{T: "stop", ID: b.ID, Why: "Cancelled on the Mac"})
		cancel()
	})()
	for i := 0; i < len(b.Files); i += 100 {
		m := word{T: "files", ID: b.ID, More: i+100 < len(b.Files)}
		for _, f := range b.Files[i:min(i+100, len(b.Files))] {
			m.Files = append(m.Files, upFile{Name: f.Name, Rel: f.Rel, Size: f.Size, Mtime: f.Mtime})
		}
		p.say(m)
	}
	var from [2]int64
	for ready := false; !ready; {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case from = <-s.at:
			ready = true
		case <-s.moved:
			if h.guestHas(s) { // from before the link was lost
				return nil
			}
		}
	}
	if from[0] < 0 || from[0] >= int64(len(b.Files)) || from[1] < 0 || from[1] > b.Files[from[0]].Size {
		return errors.New("The two devices lost count. Send it again.")
	}
	h.mu.Lock()
	for i, f := range b.Files {
		f.Done, f.sent, f.moved = int64(i) < from[0], nil, 0
		if f.Done {
			f.moved = f.Size
		} else if int64(i) == from[0] && from[1] > 0 {
			f.sent, f.moved = []span{{0, from[1]}}, from[1]
		}
	}
	s.sent = b.moved()
	s.saved = max(s.saved, s.sent)
	h.mu.Unlock()
	low := make(chan struct{}, 1)
	dc.SetBufferedAmountLowThreshold(1 << 20)
	dc.OnBufferedAmountLow(func() {
		select {
		case low <- struct{}{}:
		default:
		}
	})
	w := guestWriter{ctx, h, dc, s, low}
	for i := from[0]; i < int64(len(b.Files)); i++ {
		f, at := b.Files[i], int64(0)
		if i == from[0] {
			at = from[1]
		}
		p.say(word{T: "file", ID: b.ID, I: i, At: at})
		if err := h.stream(ctx, b, f, at, f.Size, w); err != nil {
			return err
		}
		h.mu.Lock()
		f.Done = true
		h.mu.Unlock()
	}
	for {
		if h.guestHas(s) {
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-s.moved:
		}
	}
}

func (h *Hub) guestHas(s *sending) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return s.done
}

type guestWriter struct {
	ctx context.Context
	h   *Hub
	dc  *webrtc.DataChannel
	s   *sending
	low chan struct{}
}

func (w guestWriter) Write(b []byte) (int, error) {
	n := 0
	for len(b) > 0 {
		for {
			w.h.mu.Lock()
			full := w.s.sent-w.s.saved > guestAhead
			w.h.mu.Unlock()
			if !full && w.dc.BufferedAmount() < 4<<20 {
				break
			}
			select {
			case <-w.ctx.Done():
				return n, w.ctx.Err()
			case <-w.s.moved:
			case <-w.low:
			case <-time.After(time.Second):
			}
		}
		k := min(len(b), guestPiece)
		if err := w.dc.Send(b[:k]); err != nil {
			return n, err
		}
		w.h.mu.Lock()
		w.s.sent += int64(k)
		w.h.mu.Unlock()
		n += k
		b = b[k:]
	}
	return n, nil
}

// guestTo makes a batch go to a guest instead of the phone. The caller holds the lock.
func (h *Hub) guestTo(b *Batch, id string) bool {
	p := h.guests.people[id]
	if p == nil {
		return false
	}
	b.Guest, b.From = p.id, p.name
	select {
	case p.more <- struct{}{}:
	default:
	}
	return true
}

// ---------- without internet: this Mac's own page ----------

func (h *Hub) isGuest(r *http.Request) bool {
	c, err := r.Cookie("hop_guest")
	h.mu.Lock()
	defer h.mu.Unlock()
	return err == nil && h.guests.secret != "" && same(c.Value, h.guests.near())
}

func (h *Hub) guestRoutes(m *http.ServeMux) {
	m.HandleFunc("GET /g/{token}", func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		ok := h.guests.open && same(r.PathValue("token"), h.guests.near())
		h.mu.Unlock()
		if ok {
			http.SetCookie(w, &http.Cookie{Name: "hop_guest", Value: r.PathValue("token"), Path: "/", HttpOnly: true, SameSite: http.SameSiteLaxMode})
		}
		http.Redirect(w, r, "/guest", http.StatusSeeOther)
	})
	page := func(w http.ResponseWriter, r *http.Request) {
		p := path.Join("guest", path.Clean("/"+r.URL.Path))
		if r.URL.Path == "/guest" {
			p = "guest/send.html"
		}
		b, err := guestPage.ReadFile(p)
		if err != nil {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		http.ServeContent(w, r, p, time.Time{}, bytes.NewReader(b))
	}
	m.HandleFunc("GET /guest", page)
	m.HandleFunc("GET /app/", page)
	m.HandleFunc("GET /img/", page)
	m.HandleFunc("GET /api/guest/here", func(w http.ResponseWriter, r *http.Request) {
		here := h.isGuest(r)
		h.mu.Lock()
		here = here && (h.guests.open || h.guestsHere())
		h.mu.Unlock()
		if !here {
			http.Error(w, "closed", http.StatusForbidden)
			return
		}
		writeJSON(w, map[string]string{"name": strings.TrimSuffix(h.host, ".local")})
	})
	m.HandleFunc("POST /api/guest/stop/{batch}", func(w http.ResponseWriter, r *http.Request) {
		ok := h.isGuest(r)
		h.mu.Lock()
		defer h.mu.Unlock()
		if b, _ := h.find(r.PathValue("batch"), ""); ok && b != nil && b.Guest == nearGuest && b.live() {
			b.Err = "Cancelled by " + b.From
			h.stopBatch(b)
		}
		w.WriteHeader(204)
	})
}
