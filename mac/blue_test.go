package main

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// phoneEnd is the least a phone does: it sends frames and gives back what the Mac answers on one connection.
type phoneEnd struct{ net.Conn }

func (p phoneEnd) send(kind byte, id uint16, b string) {
	f := binary.BigEndian.AppendUint16(binary.BigEndian.AppendUint16([]byte{kind}, id), uint16(len(b)))
	_, _ = p.Write(append(f, b...))
}

func (p phoneEnd) next(t *testing.T) (byte, uint16, string) {
	t.Helper()
	_ = p.SetReadDeadline(time.Now().Add(3 * time.Second))
	h := make([]byte, 5)
	if _, err := io.ReadFull(p, h); err != nil {
		t.Fatal(err)
	}
	b := make([]byte, binary.BigEndian.Uint16(h[3:]))
	if _, err := io.ReadFull(p, b); err != nil {
		t.Fatal(err)
	}
	return h[0], binary.BigEndian.Uint16(h[1:]), string(b)
}

func TestTunnel(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	big := strings.Repeat("0123456789abcdef", 10<<10) // 160 KB, five times what may be on its way
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				b := make([]byte, 4)
				_, _ = io.ReadFull(c, b)
				if string(b) == "big?" {
					_, _ = io.WriteString(c, big)
				} else {
					_, _ = c.Write(b)
					_, _ = io.Copy(c, c)
				}
				c.Close()
			}()
		}
	}()
	a, b := net.Pipe()
	over := make(chan error, 1)
	go func() { over <- carry(b, func() (net.Conn, error) { return net.Dial("tcp", ln.Addr().String()) }) }()
	p := phoneEnd{a}

	p.send(frameOpen, 7, "")
	p.send(frameData, 7, "big?")
	got := 0
	for got < tunnelRoom {
		k, id, s := p.next(t)
		if k != frameData || id != 7 {
			t.Fatal("unexpected frame ", k, id)
		}
		got += len(s)
	}
	if got != tunnelRoom {
		t.Fatal("sent more than there is room for: ", got)
	}
	// The first connection is full. Another one still gets through.
	p.send(frameOpen, 8, "")
	p.send(frameData, 8, "ping")
	if k, id, s := p.next(t); k != frameData || id != 8 || s != "ping" {
		t.Fatal("the full connection is in the way: ", k, id, s)
	}
	p.send(frameEnd, 8, "")
	if k, id, _ := p.next(t); k != frameEnd || id != 8 {
		t.Fatal("no end: ", k, id)
	}
	for got < len(big) {
		p.send(frameRoom, 7, "\x00\x00\x10\x00")
		_, _, s := p.next(t)
		got += len(s)
	}
	p.send(frameRoom, 7, "\x00\x00\x10\x00")
	if k, id, _ := p.next(t); k != frameEnd || id != 7 {
		t.Fatal("no end: ", k, id)
	}
	// Something that does not speak this ends it.
	p.send(99, 1, "")
	select {
	case err := <-over:
		if err == nil {
			t.Fatal("no reason")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("still running")
	}
}

func TestWays(t *testing.T) {
	h, post := directHub(t)
	dir := fakeWifi(t, h)
	phone, mac := "hop_phone="+h.cfg.Token, "hop_mac="+h.cfg.Admin
	if c := post(true, "", "/api/way", `{"way":"blue"}`); c != 403 {
		t.Fatal("a stranger may choose: ", c)
	}
	if c := post(false, mac, "/api/way", `{"way":"pigeon"}`); c != 400 {
		t.Fatal("any way will do: ", c)
	}
	state := func() (string, string) {
		h.mu.Lock()
		defer h.mu.Unlock()
		return h.way, h.blueMode()
	}
	expect := func(way, mode string) {
		t.Helper()
		if w, m := state(); w != way || m != mode {
			t.Fatalf("%s %s instead of %s %s", w, m, way, mode)
		}
	}
	expect("auto", "off")
	post(true, phone, "/api/way", `{"way":"blue"}`)
	expect("blue", "on")
	post(false, mac, "/api/blue", `{"state":"up"}`)
	if !h.cfg.Blue {
		t.Fatal("did not note that Bluetooth works")
	}
	post(false, mac, "/api/way", `{"way":"wifi"}`)
	expect("wifi", "listen")
	post(false, mac, "/api/blue", `{"state":"join","asked":true}`) // the phone's owner chose it there
	expect("blue", "on")

	// A phone that has gone silent may already be found over Bluetooth, before this Mac calls it gone.
	post(false, mac, "/api/way", `{"way":"wifi"}`)
	h.mu.Lock()
	c := &client{}
	h.clients[c] = true
	h.phoneAt = time.Now()
	h.mu.Unlock()
	expect("wifi", "off")
	h.mu.Lock()
	h.phoneAt = time.Now().Add(-15 * time.Second)
	here := h.phoneHere()
	h.mu.Unlock()
	expect("wifi", "listen")
	if !here {
		t.Fatal("gave the phone up too soon")
	}
	h.mu.Lock()
	delete(h.clients, c)
	h.mu.Unlock()

	// The phone may use more than before, and says so with whatever it asks next.
	h.phoneCan = "wifi"
	r := httptest.NewRequest("POST", "/api/beat", nil)
	r.Host = "127.0.0.1"
	r.Header.Set("X-Hop", "1")
	r.Header.Set("X-Hop-Can", "wifi,direct")
	r.Header.Set("Cookie", phone)
	h.routes().ServeHTTP(httptest.NewRecorder(), r)
	if h.phoneCan != "wifi,direct" {
		t.Fatal("still believes that the phone can only do ", h.phoneCan)
	}

	// Direct needs a name first. Then the Mac looks for the phone's network, and goes back to Wi-Fi when that ends.
	post(false, mac, "/api/way", `{"way":"direct"}`)
	if h.directState()["err"] == nil {
		t.Fatal("no reason why it cannot start")
	}
	post(true, phone, "/api/direct", hello)
	post(false, mac, "/api/way", `{"way":"direct"}`)
	expect("direct", "off")
	os.WriteFile(dir+"/there", nil, 0o644)
	wait(t, "joined", h, func() bool { return h.direct.joined })
	expect("direct", "off")
	os.Remove(dir + "/there")
	os.Remove(dir + "/joined")
	wait(t, "left", h, func() bool { return !h.direct.joined && h.way == "auto" })

	// Someone changes their mind while this Mac is still looking.
	post(false, mac, "/api/way", `{"way":"direct"}`)
	wait(t, "looking", h, func() bool { return h.direct.joining })
	post(false, mac, "/api/way", `{"way":"wifi"}`)
	wait(t, "stopped", h, func() bool { return !h.direct.joining })
	if h.direct.err != "" || h.direct.joined {
		t.Fatal("trouble after a change of mind: ", h.direct.err)
	}
}

// TestAuto covers what Hop does when nobody has chosen a way.
func TestAuto(t *testing.T) {
	h, post := directHub(t)
	fakeWifi(t, h)
	phone, mac := "hop_phone="+h.cfg.Token, "hop_mac="+h.cfg.Admin
	mode := func(want string) {
		t.Helper()
		h.mu.Lock()
		defer h.mu.Unlock()
		if m := h.blueMode(); m != want || h.way != "auto" {
			t.Fatalf("%s %s instead of auto %s", h.way, m, want)
		}
	}
	mode("off") // not before someone has let Hop use Bluetooth
	if c := post(false, mac, "/api/set/blue", ""); c != 204 {
		t.Fatal(c)
	}
	mode("listen")
	post(false, mac, "/api/blue", `{"state":"join","asked":true}`) // Hop was opened on the phone
	mode("on")

	// The phone went away again, so the next time it has to ask.
	h.mu.Lock()
	h.blue.since, h.phoneAt = time.Now().Add(-time.Hour), time.Now().Add(-time.Hour)
	h.restBlue()
	h.mu.Unlock()
	mode("listen")

	// Files that wait here are a reason to go to the phone.
	h.mu.Lock()
	h.batches = append(h.batches, &Batch{ID: "x", Dir: "phone", State: "offered", stop: func() {}, Files: []*File{{ID: "y"}}})
	h.mu.Unlock()
	mode("on")

	// A Mac on a Wi-Fi stays there unless a person says otherwise.
	auto := strings.TrimSuffix(hello, "}") + `,"go":true,"auto":true}`
	h.direct.onWifi = func(string) bool { return true }
	if c := post(true, phone, "/api/direct", auto); c != 409 {
		t.Fatal("left its Wi-Fi by itself: ", c)
	}
	h.mu.Lock()
	joining := h.direct.joining
	h.mu.Unlock()
	if joining {
		t.Fatal("left its Wi-Fi by itself")
	}
	h.direct.onWifi = func(string) bool { return false }
	if c := post(true, phone, "/api/direct", auto); c != 204 {
		t.Fatal(c)
	}
	wait(t, "looking", h, func() bool { return h.direct.joining })
}

// TestBlueWindow plays the part of Hop's window for the tests of the phone app. A plain connection to HOP_BLUE stands in
// for the radio. The phone's first byte says whether Hop there can be found, and whether its owner asks for the Mac.
func TestBlueWindow(t *testing.T) {
	where, data, ok := strings.Cut(os.Getenv("HOP_BLUE"), ",")
	if !ok {
		t.Skip("only for the phone app's tests")
	}
	cfg := func() *Config {
		c, err := loadConfig(data)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	blueHelper(cfg, func(ctx context.Context, _ blueJob, listen *atomic.Bool, tell func(blueNews)) (io.ReadWriteCloser, error) {
		tell(blueNews{State: "look"})
		for ctx.Err() == nil {
			time.Sleep(200 * time.Millisecond)
			c, err := net.Dial("tcp", where)
			if err != nil {
				continue
			}
			b := []byte{255}
			_, _ = c.Read(b)
			if b[0] > 1 || b[0] == 0 && listen.Load() {
				c.Close()
				continue
			}
			tell(blueNews{State: "join", Asked: b[0] == 1})
			return &slowLine{Conn: c}, nil
		}
		return nil, errors.New("stopped")
	})
}

// slowLine is about as fast as Bluetooth: 150 KB a second each way.
type slowLine struct{ net.Conn }

func (s *slowLine) Write(b []byte) (int, error) {
	time.Sleep(time.Duration(len(b)) * time.Second / 150_000)
	return s.Conn.Write(b)
}

func (s *slowLine) Read(b []byte) (int, error) {
	n, err := s.Conn.Read(b[:min(len(b), 2048)])
	time.Sleep(time.Duration(n) * time.Second / 150_000)
	return n, err
}
