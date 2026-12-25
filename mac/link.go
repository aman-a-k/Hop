package main

// How the Hop phone app finds this Mac and connects without a QR code.
//
//   - the Mac announces itself with Bonjour, and answers a small UDP "who is there" question
//   - the app talks over TLS and remembers this Mac's certificate, so nobody on the Wi-Fi can read the files
//   - on first contact both screens show the same four digits, and a click on the Mac lets the phone in

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"os/exec"
	"runtime"
	"slices"
	"strings"
	"time"
)

func makeCert() (cert, key string, err error) {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return "", "", err
	}
	t := &x509.Certificate{SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: pkix.Name{CommonName: "Hop"},
		NotBefore: time.Now().AddDate(-1, 0, 0), NotAfter: time.Now().AddDate(30, 0, 0)}
	der, err := x509.CreateCertificate(rand.Reader, t, t, &k.PublicKey, k)
	if err != nil {
		return "", "", err
	}
	kb, err := x509.MarshalECPrivateKey(k)
	return base64.StdEncoding.EncodeToString(der), base64.StdEncoding.EncodeToString(kb), err
}

func (c *Config) tlsConfig() (*tls.Config, error) {
	der, err := base64.StdEncoding.DecodeString(c.Cert)
	if err != nil {
		return nil, err
	}
	kb, err := base64.StdEncoding.DecodeString(c.Key)
	if err != nil {
		return nil, err
	}
	k, err := x509.ParseECPrivateKey(kb)
	if err != nil {
		return nil, err
	}
	return &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: k}}, MinVersion: tls.VersionTLS12}, nil
}

// ---------- one port for the browser page (http) and the app (TLS) ----------

type peeked struct {
	net.Conn
	first []byte
}

func (p *peeked) Read(b []byte) (int, error) {
	if len(p.first) > 0 {
		n := copy(b, p.first)
		p.first = p.first[n:]
		return n, nil
	}
	return p.Conn.Read(b)
}

type mux struct {
	net.Listener
	tls   *tls.Config
	ready chan net.Conn
	dead  chan error
}

func newMux(ln net.Listener, t *tls.Config) *mux {
	m := &mux{ln, t, make(chan net.Conn), make(chan error, 1)}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				if ne, ok := err.(net.Error); ok && ne.Timeout() {
					continue
				}
				m.dead <- err
				return
			}
			go func() {
				b := make([]byte, 1)
				_ = c.SetReadDeadline(time.Now().Add(30 * time.Second))
				if n, err := c.Read(b); n != 1 || err != nil {
					c.Close()
					return
				}
				_ = c.SetReadDeadline(time.Time{})
				var out net.Conn = &peeked{c, b}
				if b[0] == 0x16 { // a TLS handshake always starts with this byte, and no HTTP method does
					out = tls.Server(out, t)
				}
				m.ready <- out
			}()
		}
	}()
	return m
}

func (m *mux) Accept() (net.Conn, error) {
	select {
	case c := <-m.ready:
		return c, nil
	case err := <-m.dead:
		m.dead <- err
		return nil, err
	}
}

// ---------- being found ----------

func (h *Hub) about() map[string]any {
	return map[string]any{"hop": version, "id": h.cfg.ID, "name": strings.TrimSuffix(h.host, ".local"), "port": h.cfg.Port}
}

func (h *Hub) announce() {
	go func() { // answers phones on networks that drop Bonjour, including most phone hotspots
		pc, err := net.ListenPacket("udp4", fmt.Sprintf(":%d", firstPort))
		if err != nil {
			log.Print("discovery: ", err)
			return
		}
		b := make([]byte, 64)
		for {
			n, from, err := pc.ReadFrom(b)
			if err != nil {
				return
			}
			if string(b[:n]) == "HOP?" {
				r, _ := json.Marshal(h.about())
				_, _ = pc.WriteTo(r, from)
			}
		}
	}()
	if runtime.GOOS != "darwin" {
		return
	}
	go func() {
		for {
			c := exec.Command("/usr/bin/dns-sd", "-R", strings.TrimSuffix(h.host, ".local"), "_hop._tcp", "local", fmt.Sprint(h.cfg.Port), "id="+h.cfg.ID)
			if err := c.Start(); err != nil {
				log.Print("bonjour: ", err)
				return
			}
			h.mu.Lock()
			h.bonjour = c
			h.mu.Unlock()
			_ = c.Wait()
			time.Sleep(5 * time.Second)
		}
	}()
}

// ---------- phones nearby ----------

// near is an unpaired phone that has the Hop app open on the same network.
type near struct {
	name    string
	at      time.Time
	invited time.Time // someone clicked Connect on the Mac, so the phone starts asking
}

func (h *Hub) who(w http.ResponseWriter, r *http.Request) {
	out := h.about()
	if n := nameOf(r); n != "" && r.TLS != nil && !h.isPhone(r) {
		ip, _, _ := net.SplitHostPort(r.RemoteAddr)
		h.mu.Lock()
		p := h.near[ip]
		if p == nil && len(h.near) < 20 {
			p = &near{}
			h.near[ip], h.dirty = p, true
		}
		if p != nil {
			p.name, p.at = phoneName(n), time.Now()
			if time.Since(p.invited) < 20*time.Second {
				out["invite"], p.invited = true, time.Time{}
			}
		}
		h.mu.Unlock()
	}
	writeJSON(w, out)
}

func (h *Hub) invite(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	p := h.near[r.PathValue("ip")]
	if p == nil {
		http.Error(w, "That phone is no longer nearby. Open Hop on it and try again.", http.StatusGone)
		return
	}
	p.invited = time.Now()
	delete(h.refused, r.PathValue("ip"))
	w.WriteHeader(204)
}

func (h *Hub) nearby() []map[string]string {
	out := []map[string]string{}
	for ip, p := range h.near {
		out = append(out, map[string]string{"ip": ip, "name": p.name})
	}
	slices.SortFunc(out, func(a, b map[string]string) int { return strings.Compare(a["name"]+a["ip"], b["name"]+b["ip"]) })
	return out
}

// ---------- letting a phone in ----------

type ask struct {
	ID, Name, From string
	commit, nonce  []byte
	Num            string
	State          string // hello, waiting, allowed, declined
	at             time.Time
}

const askLife = 90 * time.Second

func (h *Hub) sweepAsks() {
	for id, a := range h.asks {
		if time.Since(a.at) > askLife {
			delete(h.asks, id)
			h.dirty = true
		}
	}
	for ip, p := range h.near {
		if time.Since(p.at) > 9*time.Second {
			delete(h.near, ip)
			h.dirty = true
		}
	}
	for ip, t := range h.refused {
		if time.Now().After(t) {
			delete(h.refused, ip)
		}
	}
}

func matchNumber(cert string, phone, mac []byte) string {
	der, _ := base64.StdEncoding.DecodeString(cert)
	fp := sha256.Sum256(der)
	s := sha256.Sum256(bytes.Join([][]byte{fp[:], phone, mac}, nil))
	return fmt.Sprintf("%04d", binary.BigEndian.Uint32(s[:4])%10000)
}

// hello is the first of two steps. The phone commits to its secret number before it sees ours, so a
// machine in the middle cannot search for values that make both screens show the same digits.
func (h *Hub) hello(w http.ResponseWriter, r *http.Request) {
	if r.TLS == nil {
		http.Error(w, "use the Hop app", http.StatusForbidden)
		return
	}
	var q struct{ Name, Commit string }
	if !readJSON(w, r, &q) {
		return
	}
	commit, err := hex.DecodeString(q.Commit)
	if err != nil || len(commit) != 32 {
		http.Error(w, "bad request", 400)
		return
	}
	ip, _, _ := net.SplitHostPort(r.RemoteAddr)
	h.mu.Lock()
	defer h.mu.Unlock()
	h.sweepAsks()
	if _, no := h.refused[ip]; no {
		http.Error(w, "Your Mac declined this phone. Try again in a few minutes.", http.StatusForbidden)
		return
	}
	for id, a := range h.asks {
		if a.From == ip { // a fresh try replaces the last one
			delete(h.asks, id)
		}
	}
	if len(h.asks) >= 3 {
		http.Error(w, "Other phones are asking to connect. Try again in a minute.", http.StatusTooManyRequests)
		return
	}
	a := &ask{ID: randHex(16), Name: phoneName(q.Name), From: ip, commit: commit, nonce: make([]byte, 16), State: "hello", at: time.Now()}
	if _, err := rand.Read(a.nonce); err != nil {
		http.Error(w, err.Error(), 500)
		return
	}
	h.asks[a.ID] = a
	writeJSON(w, map[string]string{"rid": a.ID, "nonce": hex.EncodeToString(a.nonce)})
}

func (h *Hub) helloShow(w http.ResponseWriter, r *http.Request) {
	var q struct{ Nonce string }
	if !readJSON(w, r, &q) {
		return
	}
	n, err := hex.DecodeString(q.Nonce)
	h.mu.Lock()
	a := h.asks[r.PathValue("rid")]
	if a == nil || a.State != "hello" || err != nil || sha256.Sum256(n) != [32]byte(a.commit) {
		h.mu.Unlock()
		http.Error(w, "Try connecting again.", http.StatusGone)
		return
	}
	a.Num, a.State, h.dirty = matchNumber(h.cfg.Cert, n, a.nonce), "waiting", true
	open := false
	for c := range h.clients {
		open = open || c.mac
	}
	name := a.Name
	h.mu.Unlock()
	h.notify(name + " wants to connect")
	if !open && !h.quiet && runtime.GOOS == "darwin" {
		go openWindow(h.cfg)
	}
	w.WriteHeader(204)
}

func (h *Hub) helloState(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.sweepAsks()
	a := h.asks[r.PathValue("rid")]
	if a == nil {
		http.Error(w, "gone", http.StatusGone)
		return
	}
	out := map[string]any{"state": a.State}
	if a.State == "allowed" {
		delete(h.near, a.From)
		out["token"], out["mac"] = h.cfg.Token, h.about()
	}
	if a.State == "allowed" || a.State == "declined" {
		delete(h.asks, a.ID)
	}
	writeJSON(w, out)
}

func (h *Hub) answer(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	a := h.asks[r.PathValue("rid")]
	if a == nil || a.State != "waiting" {
		http.Error(w, "That phone stopped asking. Try again from the phone.", http.StatusGone)
		return
	}
	if r.PathValue("yes") == "allow" {
		a.State = "allowed"
	} else {
		a.State = "declined"
		h.refused[a.From] = time.Now().Add(2 * time.Minute)
	}
	h.dirty = true
	w.WriteHeader(204)
}

// nameOf returns what the phone calls itself. Headers carry plain letters only, so the full name comes encoded.
func nameOf(r *http.Request) string {
	if n, err := url.PathUnescape(r.Header.Get("X-Hop-Name")); err == nil && n != "" {
		return n
	}
	return r.Header.Get("X-Hop-Phone")
}

func phoneName(s string) string {
	if s = oneLine(s, 40); s == "" {
		s = "Android phone"
	}
	return s
}

func oneLine(s string, most int) string {
	s = strings.Join(strings.Fields(strings.ToValidUTF8(s, "")), " ")
	if r := []rune(s); len(r) > most {
		s = string(r[:most])
	}
	return s
}
