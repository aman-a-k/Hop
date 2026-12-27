package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func packHub(t *testing.T, sizes ...int) (*Hub, *Batch, *httptest.Server) {
	c, err := loadConfig(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	h := newHub(c, t.TempDir())
	h.quiet = true
	dir := filepath.Join(t.TempDir(), "trip")
	os.Mkdir(dir, 0o755)
	for i, n := range sizes {
		if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("%02d", i)), []byte(strings.Repeat(string(rune('a'+i)), n)), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if err := h.offerPaths([]string{dir}); err != nil {
		t.Fatal(err)
	}
	m := http.NewServeMux()
	m.HandleFunc("GET /get/{batch}/pack", h.getPack)
	s := httptest.NewServer(m)
	t.Cleanup(s.Close)
	return h, h.batches[0], s
}

func getPack(t *testing.T, s *httptest.Server, b *Batch, files string) (int, map[int]string, error) {
	r, err := http.Get(s.URL + "/get/" + b.ID + "/pack?files=" + files)
	if err != nil {
		return 0, nil, err
	}
	defer r.Body.Close()
	got := map[int]string{}
	if r.StatusCode != 200 {
		return r.StatusCode, got, nil
	}
	for {
		var head [8]byte
		if _, err := io.ReadFull(r.Body, head[:]); err == io.EOF {
			return 200, got, nil
		} else if err != nil {
			return 200, got, err
		}
		x := make([]byte, binary.BigEndian.Uint32(head[4:]))
		if _, err := io.ReadFull(r.Body, x); err != nil {
			return 200, got, err
		}
		got[int(binary.BigEndian.Uint32(head[:4]))] = string(x)
	}
}

func TestManyFilesInOneAnswer(t *testing.T) {
	h, b, s := packHub(t, 5, 0, 70000, 1)
	for _, bad := range []string{"", "x", "-1", "4", "0,,1"} {
		if code, _, _ := getPack(t, s, b, bad); code != 400 {
			t.Errorf("%q gave %d", bad, code)
		}
	}
	code, got, err := getPack(t, s, b, "2,0")
	if code != 200 || err != nil || len(got) != 2 || got[0] != "aaaaa" || got[2] != strings.Repeat("c", 70000) {
		t.Fatalf("%d %v, %d files", code, err, len(got))
	}
	if b.State != "moving" || b.filesDone() != 2 {
		t.Errorf("%s with %d done", b.State, b.filesDone())
	}
	if _, got, err = getPack(t, s, b, "1,3"); err != nil || got[1] != "" || got[3] != "d" {
		t.Fatal(got, err)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if b.State != "done" || b.moved() != b.Size {
		t.Errorf("%s, %d of %d", b.State, b.moved(), b.Size)
	}
}

// What is meant for a guest is not for the phone.
func TestPackLeavesGuestsAlone(t *testing.T) {
	h, b, s := packHub(t, 5)
	h.mu.Lock()
	b.Guest = "someone"
	h.mu.Unlock()
	if code, _, _ := getPack(t, s, b, "0"); code != http.StatusGone {
		t.Errorf("gave %d", code)
	}
}

// A file that cannot be read must break the answer, or the phone would take a part for the whole.
func TestPackBreaksWhenAFileIsGone(t *testing.T) {
	h, b, s := packHub(t, 5, 6, 7)
	os.Remove(b.Files[1].path)
	if _, got, err := getPack(t, s, b, "0,1,2"); err == nil {
		t.Errorf("no error, %v", got)
	}
	os.WriteFile(b.Files[1].path, []byte("bbbbbb"), 0o644)
	if _, got, err := getPack(t, s, b, "1,2"); err != nil || got[1] != "bbbbbb" {
		t.Fatal(got, err)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if b.State != "done" {
		t.Error(b.State)
	}
}
