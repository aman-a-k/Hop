package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestSendingAgainSendsOnlyWhatIsMissing(t *testing.T) {
	c, err := loadConfig(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	h := newHub(c, dir)
	h.quiet = true
	when := time.UnixMilli(1700000000123)
	put := func(name, text string, at time.Time) {
		p := filepath.Join(dir, name)
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(text), 0o644); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(p, at, at); err != nil {
			t.Fatal(err)
		}
	}
	put("dec 4/a.pdf", "same", when)
	put("dec 4/b.pdf", "same", when.Add(time.Second)) // another file with the same name
	type file struct {
		Name  string `json:"name"`
		Rel   string `json:"rel"`
		Size  int64  `json:"size"`
		Mtime int64  `json:"mtime"`
	}
	send := func(fs ...file) (done []bool) {
		b, _ := json.Marshal(map[string]any{"files": fs})
		w := httptest.NewRecorder()
		h.upStart(w, httptest.NewRequest("POST", "/api/up", bytes.NewReader(b)))
		var out struct{ Files []struct{ Done bool } }
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatalf("%v: %s", err, w.Body)
		}
		for _, f := range out.Files {
			done = append(done, f.Done)
		}
		return
	}
	a := file{"a.pdf", "dec 4/a.pdf", 4, when.UnixMilli()}
	got := send(a, file{"b.pdf", "dec 4/b.pdf", 4, when.UnixMilli()}, file{"c.pdf", "dec 4/c.pdf", 4, when.UnixMilli()})
	if len(got) != 3 || !got[0] || got[1] || got[2] {
		t.Fatalf("only a.pdf is here already, got %v", got)
	}
	b := h.batches[0]
	if p, err := b.folder(dir, "dec 4/c.pdf"); err != nil || p != filepath.Join(dir, "dec 4") {
		t.Errorf("the rest went to %q, %v", p, err)
	}
	if send(a); h.batches[1].State != "done" {
		t.Errorf("nothing was left to send, but it is %s", h.batches[1].State)
	}
}
