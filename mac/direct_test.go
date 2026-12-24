package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// A stand-in for macOS: the phone's network is there or not, and joining it changes this Mac's address.
func fakeWifi(t *testing.T, h *Hub) (dir string) {
	dir = t.TempDir()
	tool := filepath.Join(dir, "networksetup")
	script := `#!/bin/sh
cd ` + dir + `
echo "$@" >> calls
case "$1" in
-listallhardwareports) printf 'Hardware Port: Ethernet\nDevice: en5\n\nHardware Port: Wi-Fi\nDevice: en0\nEthernet Address: aa\n';;
-setairportnetwork) if [ -e broken ]; then echo "Failed to join network $3."; echo "Error: -3900 $4"
  elif [ -e there ]; then touch joined; else echo "Could not find network $3."; fi;;
-setairportpower) [ "$3" = on ] && rm -f joined;;
esac
exit 0
`
	if err := os.WriteFile(tool, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	h.direct.tool, h.direct.tick = tool, 20*time.Millisecond
	h.direct.addresses = func() []string {
		if b, err := os.ReadFile(filepath.Join(dir, "joined")); err == nil {
			if len(b) > 0 {
				return []string{string(b)}
			}
			return []string{"192.168.49.17"}
		}
		return []string{"10.0.0.5"}
	}
	h.direct.onWifi = func(port string) bool { return port == "en0" && there(dir, "wifi") }
	return
}

func there(dir, name string) bool {
	_, err := os.Stat(filepath.Join(dir, name))
	return err == nil
}

func asked(dir string) string {
	b, _ := os.ReadFile(filepath.Join(dir, "calls"))
	return string(b)
}

const hello = `{"name":"DIRECT-Hp-V2151-ab3k","pass":"abcdefgh23456789wxyz"}`

// fakeWindow stands in for Hop's window: it takes jobs and answers them the way macOS would.
func fakeWindow(t *testing.T, h *Hub, answer func(j wifiJob) wifiAnswer) {
	srv := httptest.NewServer(h.routes())
	done := make(chan struct{})
	ctx, stop := context.WithCancel(context.Background())
	do := func(method string, body []byte) *http.Response {
		q, _ := http.NewRequestWithContext(ctx, method, srv.URL+"/api/wifi", bytes.NewReader(body))
		q.Header.Set("X-Hop", "1")
		q.Header.Set("Cookie", "hop_mac="+h.cfg.Admin)
		r, err := srv.Client().Do(q)
		if err != nil {
			return nil
		}
		return r
	}
	go func() {
		defer close(done)
		for {
			r := do("GET", nil)
			if r == nil || r.StatusCode != 200 {
				return
			}
			var j wifiJob
			json.NewDecoder(r.Body).Decode(&j)
			r.Body.Close()
			a := answer(j)
			a.ID = j.ID
			b, _ := json.Marshal(a)
			do("POST", b).Body.Close()
		}
	}()
	t.Cleanup(func() { stop(); <-done; srv.Close() })
	wait(t, "the window", h, func() bool { return !h.direct.helper.IsZero() })
}

func directHub(t *testing.T) (*Hub, func(tls bool, cookie, path, body string) int) {
	c, err := loadConfig(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	h := newHub(c, t.TempDir())
	h.quiet = true
	plain, safe := httptest.NewServer(h.routes()), httptest.NewTLSServer(h.routes())
	t.Cleanup(plain.Close)
	t.Cleanup(safe.Close)
	return h, func(tls bool, cookie, path, body string) int {
		srv := plain
		if tls {
			srv = safe
		}
		q, _ := http.NewRequest("POST", srv.URL+path, bytes.NewReader([]byte(body)))
		q.Header.Set("X-Hop", "1")
		q.Header.Set("Cookie", cookie)
		r, err := srv.Client().Do(q)
		if err != nil {
			t.Fatal(err)
		}
		r.Body.Close()
		return r.StatusCode
	}
}

func wait(t *testing.T, what string, h *Hub, ok func() bool) {
	t.Helper()
	for i := 0; i < 300; i++ {
		h.mu.Lock()
		y := ok()
		h.mu.Unlock()
		if y {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("timed out: ", what)
}

func TestDirectLink(t *testing.T) {
	h, post := directHub(t)
	dir := fakeWifi(t, h)
	phone, mac := "hop_phone="+h.cfg.Token, "hop_mac="+h.cfg.Admin
	for _, x := range []struct {
		tls               bool
		cookie, body, why string
		want              int
	}{
		{false, phone, hello, "the password must not travel in the clear", 400},
		{true, "hop_phone=wrong", hello, "a stranger", 403},
		{true, phone, `{"name":"-setairportpower","pass":"abcdefgh23456789wxyz"}`, "a name that is an option", 400},
		{true, phone, `{"name":"Home","pass":"abcdefgh23456789wxyz"}`, "a name that is not Hop's", 400},
		{true, phone, `{"name":"DIRECT-Hp-V2151-ab3k","pass":"a b\nc"}`, "a strange password", 400},
		{true, phone, hello, "the phone itself", 204},
	} {
		if n := post(x.tls, x.cookie, "/api/direct", x.body); n != x.want {
			t.Errorf("%s: %d, want %d", x.why, n, x.want)
		}
	}
	if n := post(true, phone, "/api/direct/on", ""); n != 403 {
		t.Error("only the Mac itself may use the buttons: ", n)
	}
	back, err := loadConfig(filepath.Dir(h.cfg.path))
	if err != nil || back.DirectPass != "abcdefgh23456789wxyz" {
		t.Error("the Mac forgot how to join after a restart")
	}

	// The window looks by itself. The phone's network is not there, so nothing happens and nothing is said.
	post(false, mac, "/api/direct/look", "")
	wait(t, "one look", h, func() bool { return !h.direct.joining && !h.direct.last.IsZero() })
	if h.direct.joined || h.direct.err != "" || h.direct.log != "" {
		t.Error("looking must stay quiet: ", h.direct.err, h.direct.log)
	}

	// A click keeps trying, and the network appears a moment later.
	post(false, mac, "/api/direct/on", "")
	time.Sleep(150 * time.Millisecond)
	os.WriteFile(filepath.Join(dir, "there"), nil, 0o600)
	wait(t, "joining", h, func() bool { return h.direct.joined })

	// The phone ends it, and the Mac notices.
	os.Remove(filepath.Join(dir, "there"))
	os.Remove(filepath.Join(dir, "joined"))
	wait(t, "leaving", h, func() bool { return !h.direct.joined })

	calls, _ := os.ReadFile(filepath.Join(dir, "calls"))
	if strings.Contains(string(calls), "setairportpower") {
		t.Error("the Wi-Fi came back by itself, so it must not be switched off")
	}
}

func TestDirectPhoneVanished(t *testing.T) {
	h, post := directHub(t)
	dir := fakeWifi(t, h)
	os.WriteFile(filepath.Join(dir, "there"), nil, 0o600)
	post(true, "hop_phone="+h.cfg.Token, "/api/direct", `{"name":"DIRECT-Hp-V2151-ab3k","pass":"abcdefgh23456789wxyz","go":true}`)
	wait(t, "joining", h, func() bool { return h.direct.joined })
	h.mu.Lock()
	h.phoneAt = time.Time{}
	h.mu.Unlock()
	wait(t, "going back alone", h, func() bool { return !h.direct.joined })
	wait(t, "the end", h, func() bool {
		b, _ := os.ReadFile(filepath.Join(dir, "calls"))
		return strings.Contains(string(b), "setairportpower en0 on")
	})
	time.Sleep(50 * time.Millisecond)
	calls, _ := os.ReadFile(filepath.Join(dir, "calls"))
	if !strings.Contains(string(calls), "-removepreferredwirelessnetwork en0 DIRECT-Hp-V2151-ab3k") || !strings.Contains(string(calls), "-setairportpower en0 on") {
		t.Errorf("the usual Wi-Fi was not brought back:\n%s", calls)
	}
}

func TestDirectRefused(t *testing.T) {
	h, post := directHub(t)
	dir := fakeWifi(t, h)
	post(true, "hop_phone="+h.cfg.Token, "/api/direct", `{"name":"DIRECT-Hp-V2151-ab3k","pass":"abcdefgh23456789wxyz"}`)
	os.WriteFile(filepath.Join(dir, "broken"), nil, 0o600)
	post(false, "hop_mac="+h.cfg.Admin, "/api/direct/look", "")
	wait(t, "the error", h, func() bool { return h.direct.err != "" && !h.direct.joining })
	h.mu.Lock()
	if strings.Contains(h.direct.log, h.cfg.DirectPass) {
		t.Error("the password is in the log: ", h.direct.log)
	}
	h.direct.last = time.Time{}
	h.mu.Unlock()
	n := strings.Count(asked(dir), "-setairportnetwork")
	if n != 3 {
		t.Errorf("a refusal is often over a moment later, so it must try 3 times, not %d", n)
	}
	post(false, "hop_mac="+h.cfg.Admin, "/api/direct/look", "")
	time.Sleep(50 * time.Millisecond)
	if m := strings.Count(asked(dir), "-setairportnetwork"); m != n {
		t.Error("after trouble it must stop trying by itself")
	}
}

// The person asked for this: a Mac that is on a Wi-Fi stays there until somebody clicks.
func TestDirectLeavesWifiAlone(t *testing.T) {
	h, post := directHub(t)
	dir := fakeWifi(t, h)
	mac := "hop_mac=" + h.cfg.Admin
	post(true, "hop_phone="+h.cfg.Token, "/api/direct", hello)
	os.WriteFile(filepath.Join(dir, "there"), nil, 0o600)
	os.WriteFile(filepath.Join(dir, "wifi"), nil, 0o600)
	for range 5 {
		if n := post(false, mac, "/api/direct/look", ""); n != 204 {
			t.Fatal(n)
		}
		time.Sleep(80 * time.Millisecond)
	}
	if c := asked(dir); strings.Contains(c, "-setairport") || h.direct.joined {
		t.Fatal("the Mac left its Wi-Fi without being asked:\n", c)
	}
	post(false, mac, "/api/direct/on", "")
	wait(t, "joining after a click", h, func() bool { return h.direct.joined && h.direct.left })
	h.mu.Lock()
	b := string(h.snapshot(false))
	h.mu.Unlock()
	if !strings.Contains(b, `"brief":true`) {
		t.Error("the phone was not told to keep it short: ", b)
	}
}

// What newer versions of macOS do: networksetup is refused until Hop itself may see networks by name.
func TestDirectThroughWindow(t *testing.T) {
	for _, x := range []struct {
		name          string
		access, after int
		address, fix  string
		ok            bool
	}{
		{"allowed long ago", 4, 4, "", "", true},
		{"allowed just now", 0, 4, "", "", true},
		{"the usual range was taken", 4, 4, "192.168.183.40", "", true},
		{"not allowed", 0, 2, "", "location", false},
		{"never allowed", 2, 2, "", "location", false},
	} {
		t.Run(x.name, func(t *testing.T) {
			h, post := directHub(t)
			dir := fakeWifi(t, h)
			os.WriteFile(filepath.Join(dir, "broken"), nil, 0o600)
			post(true, "hop_phone="+h.cfg.Token, "/api/direct", hello)
			access, asks := x.access, 0
			fakeWindow(t, h, func(j wifiJob) wifiAnswer {
				if j.Ask && access == 0 {
					access = x.after
					asks++
				}
				a := wifiAnswer{Seen: true, Access: access, Note: "seen"}
				if a.OK = access > 2; a.OK {
					os.WriteFile(filepath.Join(dir, "joined"), []byte(x.address), 0o600)
				}
				return a
			})
			post(false, "hop_mac="+h.cfg.Admin, "/api/direct/on", "")
			wait(t, "the end", h, func() bool { return !h.direct.joining })
			h.mu.Lock()
			if h.direct.joined != x.ok || h.direct.fix != x.fix || (h.direct.err == "") != x.ok {
				t.Error(h.direct.joined, h.direct.fix, h.direct.err, h.direct.log)
			}
			t.Log(h.direct.log)
			h.mu.Unlock()
			if want := strings.Count(x.name, "allowed just now") + strings.Count(x.name, "not allowed"); asks != want {
				t.Errorf("macOS asked %d times, want %d", asks, want)
			}
			if x.access > 2 && strings.Contains(asked(dir), "abcdefgh") {
				t.Error("the password went over the command line without need")
			}
			if x.ok { // it stays there until the network goes away
				time.Sleep(200 * time.Millisecond)
				h.mu.Lock()
				here := h.direct.joined
				h.mu.Unlock()
				if !here {
					t.Error("the Mac did not stay")
				}
			}
		})
	}
}

func TestDirectNotThere(t *testing.T) {
	h, post := directHub(t)
	fakeWifi(t, h)
	post(true, "hop_phone="+h.cfg.Token, "/api/direct", hello)
	h.joinDirect(200*time.Millisecond, true)
	wait(t, "giving up", h, func() bool { return !h.direct.joining })
	if h.direct.fix != "retry" || !strings.Contains(h.direct.err, "did not show up") {
		t.Error(h.direct.fix, h.direct.err)
	}
}
