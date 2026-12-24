package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// A connection that hangs keeps its half of a piece in flight. The phone sends the piece again and finishes the
// file, and then the rest of the first try arrives. That must not hurt the transfer.
func TestLateLeftoversDoNoHarm(t *testing.T) {
	c, err := loadConfig(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	h := newHub(c, dir)
	h.quiet = true
	srv := httptest.NewServer(h.routes())
	defer srv.Close()
	do := func(method, path string, size int64, body io.Reader) (int, []byte) {
		q, _ := http.NewRequest(method, srv.URL+path, body)
		q.Header.Set("X-Hop", "1")
		q.Header.Set("Cookie", "hop_phone="+c.Token)
		q.ContentLength = size
		r, err := http.DefaultClient.Do(q)
		if err != nil {
			return 0, nil
		}
		defer r.Body.Close()
		b, _ := io.ReadAll(r.Body)
		return r.StatusCode, b
	}
	data := bytes.Repeat([]byte("0123456789abcdef"), 3<<20/16)
	q := fmt.Sprintf(`{"files":[{"name":"a.bin","size":%d},{"name":"b.bin","size":%d}]}`, len(data), len(data))
	_, b := do("POST", "/api/up", int64(len(q)), bytes.NewReader([]byte(q)))
	var up struct {
		ID    string
		Files []struct{ ID string }
	}
	if err := json.Unmarshal(b, &up); err != nil {
		t.Fatal(err)
	}
	path := func(i int) string { return "/api/up/" + up.ID + "/" + up.Files[i].ID + "/0" }

	pr, pw := io.Pipe()
	first := make(chan int)
	go func() { n, _ := do("PUT", path(0), int64(len(data)), pr); first <- n }()
	pw.Write(data[:1<<20])
	time.Sleep(100 * time.Millisecond)
	if n, b := do("PUT", path(0), int64(len(data)), bytes.NewReader(data)); n != 204 {
		t.Fatalf("second try: %d %s", n, b)
	}
	go func() { pw.Write(data[1<<20:]); pw.Close() }()
	<-first
	if n, b := do("PUT", path(1), int64(len(data)), bytes.NewReader(data)); n != 204 {
		t.Fatalf("the next file: %d %s", n, b)
	}
	h.mu.Lock()
	state, why := h.batches[0].State, h.batches[0].Err
	h.mu.Unlock()
	if state != "done" {
		t.Fatalf("%s: %s", state, why)
	}
	for _, n := range []string{"a.bin", "b.bin"} {
		if got, err := os.ReadFile(filepath.Join(dir, n)); err != nil || !bytes.Equal(got, data) {
			t.Errorf("%s arrived damaged: %v", n, err)
		}
	}
}
