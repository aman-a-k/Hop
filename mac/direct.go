package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// The direct link: a private Wi-Fi that the phone makes for this Mac alone, so the two need no network in common.
//
// The phone hands over the name and password once, over the encrypted link. A Mac has one Wi-Fi radio, so while it is
// on the phone's network it is off its usual one. Hop therefore never does this by itself while the Mac is on a Wi-Fi:
// that takes a click, on either side. Only a Mac without any Wi-Fi looks for the phone on its own.
// The phone ends the link when nothing moves, and macOS then goes back by itself.
//
// Joining goes through macOS's own Wi-Fi interface, which Hop's window talks to (wifi_darwin.go), because macOS only
// lets an app with the Location permission see networks by name. The networksetup tool is the way without it.

// Android phones use this range for the networks they make this way, unless it is taken.
const directNet = "192.168.49."

var directName, directPass = regexp.MustCompile(`^DIRECT-Hp-[A-Za-z0-9-]{1,22}$`), regexp.MustCompile(`^[A-Za-z0-9]{12,63}$`)

type direct struct {
	tool      string // the part of macOS that switches networks
	tick      time.Duration
	addresses func() []string
	onWifi    func(port string) bool

	portMu sync.Mutex
	port   string // which network port is the Wi-Fi
	portAt time.Time

	jobs   chan wifiJob // for Hop's window
	job    wifiJob      // the one it is doing
	helper time.Time    // when the window last asked for one

	usual   bool // this Mac is on some Wi-Fi
	joining bool
	quiet   bool   // only looking, so far
	asking  bool   // macOS is asking whether Hop may see Wi-Fi networks
	joined  bool   // this Mac is on the phone's network because Hop put it there
	left    bool   // it left another Wi-Fi for that
	net     string // the first three numbers of its address there
	err     string // why joining failed, when it was more than "not there yet"
	fix     string // what would help: "retry", "location", or nothing, which means joining by hand
	last    time.Time
	log     string // what happened last, for the connection check
	phone   string // the same as the phone saw it
	wish    string // tells the phone to start or end the link: a random name for the request
	wishOn  bool
	wishAt  time.Time
}

func (h *Hub) directOn() bool {
	// Over its own network the phone knows the band, but there is no signal to report.
	return h.direct.joined || h.phoneHere() && h.phoneIP != blueIP && strings.HasSuffix(h.phoneWifi, ",0,0")
}

func (h *Hub) directState() map[string]any {
	d := &h.direct
	s := map[string]any{"known": h.cfg.DirectName != "", "on": h.directOn(), "joining": d.joining && !d.quiet, "asking": d.asking, "wifi": d.usual}
	if d.err != "" {
		s["err"], s["fix"], s["name"], s["pass"] = d.err, d.fix, h.cfg.DirectName, h.cfg.DirectPass
	}
	return s
}

// directHello is the phone telling how to join it. With "go" its network is up and this Mac should join now. With "auto"
// it was Hop's own idea and not a person's.
func (h *Hub) directHello(w http.ResponseWriter, r *http.Request) {
	var q struct {
		Name, Pass, Log string
		Go, Auto        bool
	}
	if !readJSON(w, r, &q) {
		return
	}
	if r.TLS == nil || !directName.MatchString(q.Name) || !directPass.MatchString(q.Pass) {
		http.Error(w, "bad request", 400)
		return
	}
	h.mu.Lock()
	if q.Log != "" {
		h.direct.phone = oneLine(q.Log, 200)
	}
	var err error
	if h.cfg.DirectName != q.Name || h.cfg.DirectPass != q.Pass {
		h.cfg.DirectName, h.cfg.DirectPass, h.dirty = q.Name, q.Pass, true
		err = h.cfg.save()
	}
	h.mu.Unlock()
	if err != nil {
		http.Error(w, err.Error(), 500)
		return
	}
	if q.Go && q.Auto && h.direct.onWifi(h.wifiPort()) { // nobody has clicked, so stay
		http.Error(w, "This Mac is on a Wi-Fi.", http.StatusConflict)
		return
	}
	if q.Go {
		h.joinDirect(75*time.Second, true)
	}
	w.WriteHeader(204)
}

// directAct is a click on this Mac, or its window looking for the phone.
func (h *Hub) directAct(w http.ResponseWriter, r *http.Request) {
	if !h.directDo(r.PathValue("what")) {
		http.NotFound(w, r)
		return
	}
	w.WriteHeader(204)
}

func (h *Hub) directDo(what string) bool {
	usual := what == "look" && h.direct.onWifi(h.wifiPort())
	h.mu.Lock()
	here, on, d := h.phoneHere() && !h.silent(), h.directOn(), &h.direct
	switch what {
	case "look": // nobody asked, so leave a Wi-Fi that is in use alone, and stay away after any trouble
		if !usual && !here && !d.joining && !d.joined && d.err == "" && time.Since(d.last) > 3*d.tick {
			defer h.joinDirect(0, false)
		}
	case "on":
		h.way = "direct"
		if d.err, d.fix = "", ""; here && !on && !strings.Contains(h.phoneCan, "direct") && h.phoneCan != "" {
			d.err = "Tap Direct in Hop on your phone once, so Android lets it make the link."
			h.settle()
		} else if !here && h.cfg.DirectName == "" {
			d.err = "Connect once over Wi-Fi or Bluetooth first, so the two can agree on a private link."
		} else if here && !on {
			d.wish, d.wishOn, d.wishAt = randHex(4), true, time.Now()
			// The phone may have left a moment ago without this Mac noticing yet. Then it never answers.
			time.AfterFunc(4*d.tick, func() {
				h.mu.Lock()
				still := h.way == "direct"
				h.mu.Unlock()
				if still {
					h.joinDirect(75*time.Second, true)
				}
			})
		} else if !on {
			defer h.joinDirect(75*time.Second, true)
		}
		h.dirty = true
	case "off":
		if d.err = ""; here {
			d.wish, d.wishOn, d.wishAt = randHex(4), false, time.Now()
		} else if d.joined {
			defer func() { go h.leaveDirect() }()
		}
		h.dirty = true
	default:
		h.mu.Unlock()
		return false
	}
	h.mu.Unlock()
	return true
}

// A wifiJob is for Hop's window: find the phone's network and join it.
type wifiJob struct {
	ID, Name, Pass string
	Ask            bool // let macOS ask for the Location permission if it has not been given or refused yet
	answer         chan wifiAnswer
}

type wifiAnswer struct {
	ID       string
	Asking   bool // not the answer yet: macOS is showing its question
	Seen, OK bool
	Access   int // the Location permission as macOS counts it: 0 never asked, 1 and 2 no, 3 and 4 yes
	Note     string
}

// wifiNext hands the window its next job. It waits a while for one, so that jobs start at once.
func (h *Hub) wifiNext(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	h.direct.helper = time.Now()
	if b, err := strconv.Atoi(r.URL.Query().Get("band")); err == nil && b != h.macBand {
		h.macBand, h.dirty = b, true
	}
	h.mu.Unlock()
	select {
	case j := <-h.direct.jobs:
		h.mu.Lock()
		h.direct.job = j
		h.mu.Unlock()
		writeJSON(w, j)
	case <-time.After(20 * time.Second):
		w.WriteHeader(204)
	case <-r.Context().Done():
	}
}

func (h *Hub) wifiDone(w http.ResponseWriter, r *http.Request) {
	var a wifiAnswer
	if !readJSON(w, r, &a) {
		return
	}
	h.mu.Lock()
	d := &h.direct
	d.helper = time.Now()
	if a.ID == d.job.ID && d.job.answer != nil {
		if d.asking, h.dirty = a.Asking, true; !a.Asking {
			d.job.answer <- a // it has room for the one answer
			d.job.answer = nil
		}
	}
	h.mu.Unlock()
	w.WriteHeader(204)
}

// askWindow gives the window a job and waits for the answer. It says no when there is no window that could do it.
func (h *Hub) askWindow(name, pass string, ask bool) (wifiAnswer, bool) {
	h.mu.Lock()
	open := time.Since(h.direct.helper) < 25*time.Second
	h.mu.Unlock()
	j, limit := wifiJob{ID: randHex(4), Name: name, Pass: pass, Ask: ask, answer: make(chan wifiAnswer, 1)}, 45*time.Second
	if ask {
		limit = 2 * time.Minute // time to read the question and click
	}
	if !open {
		return wifiAnswer{}, false
	}
	select {
	case h.direct.jobs <- j:
	case <-time.After(3 * time.Second):
		return wifiAnswer{}, false
	}
	select {
	case a := <-j.answer:
		return a, true
	case <-time.After(limit):
		h.mu.Lock()
		h.direct.asking, h.dirty = false, true
		h.mu.Unlock()
		return wifiAnswer{Note: "no answer from macOS"}, true
	}
}

func (h *Hub) netsetup(arg ...string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	b, err := exec.CommandContext(ctx, h.direct.tool, arg...).CombinedOutput()
	s := strings.TrimSpace(string(b))
	if s == "" && err != nil {
		s = err.Error()
	}
	return s
}

// wifiPort finds which network port is the Wi-Fi, usually en0.
func (h *Hub) wifiPort() string {
	h.direct.portMu.Lock()
	defer h.direct.portMu.Unlock()
	if h.direct.port == "" && time.Since(h.direct.portAt) > 15*h.direct.tick {
		h.direct.portAt = time.Now()
		_, s, _ := strings.Cut(h.netsetup("-listallhardwareports"), "Hardware Port: Wi-Fi\n")
		_, s, _ = strings.Cut(s, "Device: ")
		s, _, _ = strings.Cut(s, "\n")
		h.direct.port = strings.TrimSpace(s)
	}
	return h.direct.port
}

// portInUse tells whether a network port has an address, so the Mac is on a network there.
func portInUse(port string) bool {
	i, err := net.InterfaceByName(port)
	if err != nil {
		return false
	}
	as, _ := i.Addrs()
	return slices.ContainsFunc(as, func(a net.Addr) bool {
		n, ok := a.(*net.IPNet)
		return ok && n.IP.To4() != nil && !n.IP.IsLinkLocalUnicast()
	})
}

// arrived waits for the address that the phone gives this Mac. Usually it is in Android's own range.
// A phone that finds that range taken picks another one, so any address that was not there before will do.
func (h *Hub) arrived(before []string) bool {
	for range 40 {
		for _, a := range h.direct.addresses() {
			if strings.HasPrefix(a, directNet) || !slices.Contains(before, a) {
				h.mu.Lock()
				h.direct.net = a[:strings.LastIndex(a, ".")+1]
				h.mu.Unlock()
				return true
			}
		}
		time.Sleep(h.direct.tick / 4)
	}
	return false
}

func (h *Hub) onDirectNet() bool {
	h.mu.Lock()
	n := h.direct.net
	h.mu.Unlock()
	return slices.ContainsFunc(h.direct.addresses(), func(a string) bool { return strings.HasPrefix(a, n) })
}

// joinDirect moves this Mac to the phone's network. It keeps trying for a while, as the network may still be starting.
func (h *Hub) joinDirect(patience time.Duration, asked bool) {
	h.mu.Lock()
	name, pass, d := h.cfg.DirectName, h.cfg.DirectPass, &h.direct
	if name == "" || d.joining || d.joined {
		h.mu.Unlock()
		return
	}
	d.joining, d.quiet, d.err, h.dirty = true, !asked, "", h.dirty || asked
	if asked {
		h.way = "direct"
	}
	h.mu.Unlock()
	go func() {
		start, before, port := time.Now(), h.direct.addresses(), h.wifiPort()
		left := h.direct.onWifi(port)
		var story []string
		tell := func(who, s string) {
			s = who + ": " + strings.Join(strings.Fields(strings.ReplaceAll(s, pass, "")), " ")
			if !slices.Contains(story, s) {
				story = append(story, s)
			}
		}
		ok, saved, noAddress, denied, refused := false, false, false, false, 0
		// window has Hop's own window do it, tool is the way through networksetup. Both leave ok behind.
		window := func(ask bool) (a wifiAnswer) {
			a, there := h.askWindow(name, pass, ask)
			if !there {
				a.Access = -1
				return
			}
			if note, _, _ := strings.Cut(a.Note, ","); strings.HasPrefix(note, "not in sight") {
				story = slices.DeleteFunc(story, func(s string) bool { return strings.HasPrefix(s, "Hop: "+note) }) // only the latest
			}
			tell("Hop", a.Note)
			denied = a.Access == 1 || a.Access == 2
			if a.Seen {
				h.mu.Lock()
				d.quiet, h.dirty = false, true
				h.mu.Unlock()
			}
			if a.OK {
				ok = h.arrived(before)
				noAddress = !ok
			}
			return
		}
		tool := func() (found bool) {
			// This tool reports success with silence, and trouble with words but no error code.
			out := h.netsetup("-setairportnetwork", port, name, pass)
			if out == "" {
				ok = h.arrived(before)
				saved, noAddress = true, !ok
				if out = "joined"; noAddress {
					out = "said nothing, but there is no address"
				}
			}
			tell("networksetup", out)
			return !strings.Contains(out, "Could not find")
		}
		stop := false
		for port != "" {
			a := window(false)
			found := a.Seen
			if !ok && !noAddress {
				found = tool() || found
			}
			// macOS keeps names of networks from apps without the Location permission, and then often will not join them.
			// Ask for it when nothing else worked.
			if !ok && !noAddress && a.Access == 0 && (found || asked && time.Since(start) > patience/4) {
				found = window(true).Seen || found
			}
			if found {
				refused++
				patience = max(patience, 20*time.Second)
			}
			if ok || noAddress || refused >= 3 || denied && found || time.Since(start) > patience {
				break
			}
			time.Sleep(h.direct.tick)
			h.mu.Lock()
			stop = !asked && h.phoneHere() && !h.silent() || asked && h.way != "direct" // someone chose another way meanwhile
			h.mu.Unlock()
			if stop {
				refused = 0
				break
			}
		}
		bad, fix := "", ""
		switch {
		case ok:
		case port == "":
			tell("Hop", "no Wi-Fi on this Mac")
			bad, fix = "This Mac has no Wi-Fi that Hop can use.", "retry"
		case noAddress:
			bad = "Your Mac joined, but the phone did not answer."
		case denied && (asked || refused > 0):
			bad, fix = "macOS keeps your phone’s network from Hop. Allow Hop in Location Services, or join by hand.", "location"
		case stop:
		case refused > 0:
			bad = "Your Mac could not join by itself."
		case asked:
			bad, fix = "Your phone’s network did not show up. Open Hop on the phone, with its Wi-Fi switched on.", "retry"
		}
		if ok {
			tell("in", time.Since(start).Round(time.Second).String())
		} else {
			tell("gave up after", time.Since(start).Round(time.Second).String())
		}
		h.mu.Lock()
		d.joining, d.quiet, d.asking, d.joined, d.left, d.last = false, false, false, ok, ok && left, time.Now()
		d.err, d.fix, h.dirty = bad, fix, h.dirty || asked || ok || bad != ""
		if ok {
			h.way = "direct"
		} else if asked {
			h.settle()
		}
		if asked || ok || refused > 0 {
			d.log = strings.Join(story, "; ")
			log.Print("direct: ", d.log)
		}
		h.mu.Unlock()
		if ok {
			h.watchDirect(port, len(before) > 0, saved)
		}
	}()
}

// watchDirect waits for the phone to end the link and makes sure this Mac gets its usual Wi-Fi back.
func (h *Hub) watchDirect(port string, before, saved bool) {
	alone := time.Now()
	for gone := 0; gone < 3; {
		time.Sleep(h.direct.tick)
		h.mu.Lock()
		joined := h.direct.joined
		if h.phoneHere() {
			alone = time.Now()
		}
		h.mu.Unlock()
		if !joined {
			return
		}
		if gone++; h.onDirectNet() {
			gone = 0
		}
		if time.Since(alone) > 30*h.direct.tick {
			h.leaveDirect()
			return
		}
	}
	h.mu.Lock()
	name := h.cfg.DirectName
	h.direct.joined, h.direct.left, h.direct.last, h.direct.log, h.dirty = false, false, time.Now(), h.direct.log+"; then the phone ended it", true
	h.settle()
	h.mu.Unlock()
	if saved { // or macOS might pick the phone over the usual Wi-Fi some day
		h.netsetup("-removepreferredwirelessnetwork", port, name)
	}
	for i := 0; before && i < 5; i++ {
		if len(h.direct.addresses()) > 0 {
			return
		}
		time.Sleep(h.direct.tick)
	}
	if before {
		h.restartWifi(port)
	}
}

// leaveDirect is for when the phone went away without ending the link. macOS would hold on to its network, so forget it.
func (h *Hub) leaveDirect() {
	port := h.wifiPort()
	h.mu.Lock()
	name := h.cfg.DirectName
	h.direct.joined, h.direct.left, h.direct.last = false, false, time.Now()
	h.settle()
	h.mu.Unlock()
	h.netsetup("-removepreferredwirelessnetwork", port, name)
	h.restartWifi(port)
}

func (h *Hub) restartWifi(port string) {
	log.Print("direct: back to the usual Wi-Fi")
	h.netsetup("-setairportpower", port, "off")
	time.Sleep(h.direct.tick / 2)
	h.netsetup("-setairportpower", port, "on")
}
