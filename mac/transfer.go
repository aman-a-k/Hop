package main

import (
	"archive/zip"
	"context"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"
)

const chunkSize = 4 << 20 // phone uploads arrive in pieces, so a dropped connection costs one piece

type span struct{ a, b int64 }

type File struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	Rel   string `json:"rel,omitempty"` // path inside a folder
	Size  int64  `json:"size"`
	Mtime int64  `json:"mtime"`
	Done  bool   `json:"done"`

	moved int64
	sent  []span // to phone: byte ranges that have gone out
	have  []bool // to Mac: pieces on disk
	prog  map[int]int64
	turn  map[int]int // which try at a piece is the current one
	f     *os.File
	part  string
	final string
	path  string // set when Hop reads the file itself instead of through the window
}

type Batch struct {
	ID    string
	Dir   string // "mac" or "phone": where it is going
	Zip   bool
	Label string
	Files []*File
	Size  int64
	State string // offered, moving, paused, done, cancelled, failed
	Err   string
	Owner string // Mac window holding the files
	At    time.Time
	Local bool   // files are read from disk, no window needed
	Text  string // a note or link instead of files
	Thumb []byte
	Guest string // the guest it comes from or goes to, see guest.go
	From  string // and their name

	began time.Time
	took  time.Duration

	count int               // number of files, for a batch that came from the saved history
	past  bool              // from the saved history: its files can no longer be fetched
	tops  map[string]string // folders made on the Mac for this batch

	speed    float64
	lastSeen int64
	lastMove time.Time
	ctx      context.Context
	stop     context.CancelFunc

	conns   map[any]bool  // connections that carried it
	reqs    int           // requests from the phone
	stops   int           // times nothing arrived for three seconds
	longest time.Duration // the longest of those
}

// mark notes when bytes first moved and, at the end, how long the transfer took.
func (b *Batch) mark() {
	now := time.Now()
	if b.began.IsZero() {
		b.began = now
	}
	if gap := now.Sub(b.lastMove); b.took > 0 && gap > 3*time.Second {
		b.stops++
		b.longest = max(b.longest, gap)
	}
	b.lastMove, b.took = now, now.Sub(b.began)
}

type connKey struct{}

// used notes which connection a request came in on. Many connections for few requests would mean time lost on handshakes.
func (b *Batch) used(r *http.Request) {
	if b.conns == nil {
		b.conns = map[any]bool{}
	}
	b.conns[r.Context().Value(connKey{})] = true
	b.reqs++
}

func (b *Batch) report() string {
	s := fmt.Sprintf("%s in %d files at %s/s", human(b.Size), max(b.count, len(b.Files)), human(int64(float64(b.Size)/max(b.took.Seconds(), 0.01))))
	if b.reqs > 0 {
		s += fmt.Sprintf(", %d requests on %d connections", b.reqs, len(b.conns))
	}
	if b.stops > 0 {
		s += fmt.Sprintf(", stopped %d times, longest %d s", b.stops, int(b.longest.Seconds()))
	}
	return s
}

func (b *Batch) live() bool {
	return b.State == "offered" || b.State == "moving" || b.State == "paused"
}
func (b *Batch) moved() (n int64) {
	for _, f := range b.Files {
		n += f.moved
	}
	return
}
func (b *Batch) filesDone() (n int) {
	for _, f := range b.Files {
		if f.Done {
			n++
		}
	}
	return
}

func addSpan(s []span, n span) ([]span, int64) {
	s = append(s, n)
	sort.Slice(s, func(i, j int) bool { return s[i].a < s[j].a })
	out := s[:1]
	for _, x := range s[1:] {
		l := &out[len(out)-1]
		if x.a <= l.b {
			l.b = max(l.b, x.b)
		} else {
			out = append(out, x)
		}
	}
	var t int64
	for _, x := range out {
		t += x.b - x.a
	}
	return out, t
}

// safeName keeps a phone from choosing where a file lands: one path component, nothing hidden.
func safeName(s string) string {
	s = strings.ReplaceAll(s, "\\", "/")
	s = s[strings.LastIndex(s, "/")+1:]
	s = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || r == ':' {
			return -1
		}
		return r
	}, s)
	s = strings.TrimLeft(strings.TrimSpace(s), ".")
	for len(s) > 200 {
		ext := filepath.Ext(s)
		if len(ext) > 20 {
			ext = ""
		}
		s = strings.ToValidUTF8(s[:200-len(ext)], "") + ext
	}
	if s == "" {
		s = "file"
	}
	return s
}

// safeRel cleans every part of a path inside a folder, so it can only ever point below that folder.
func safeRel(s string) string {
	parts := strings.Split(strings.ReplaceAll(s, "\\", "/"), "/")
	if len(parts) < 2 || len(parts) > 40 {
		return ""
	}
	for i := range parts {
		parts[i] = safeName(parts[i])
	}
	return strings.Join(parts, "/")
}

// folder gives the place for a file sent as part of a folder. The top folder gets a free name once, and
// every file of the batch goes into that one.
func (b *Batch) folder(save, rel string) (string, error) {
	parts := strings.Split(rel, "/")
	top := parts[0]
	if b.tops == nil {
		b.tops = map[string]string{}
	}
	if b.tops[top] == "" {
		for i := 0; ; i++ {
			n := top
			if i > 0 {
				n = fmt.Sprintf("%s (%d)", top, i)
			}
			err := os.Mkdir(filepath.Join(save, n), 0o755)
			if err == nil {
				b.tops[top] = filepath.Join(save, n)
				break
			}
			if !errors.Is(err, os.ErrExist) || i > 10000 {
				return "", err
			}
		}
	}
	dir := filepath.Join(append([]string{b.tops[top]}, parts[1:len(parts)-1]...)...)
	return dir, os.MkdirAll(dir, 0o755)
}

func reserve(dir, name string) (string, error) {
	ext := filepath.Ext(name)
	base := strings.TrimSuffix(name, ext)
	for i := 0; i < 10000; i++ {
		n := name
		if i > 0 {
			n = fmt.Sprintf("%s (%d)%s", base, i, ext)
		}
		p := filepath.Join(dir, n)
		f, err := os.OpenFile(p, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
		if err == nil {
			return p, f.Close()
		}
		if !errors.Is(err, os.ErrExist) {
			return "", err
		}
	}
	return "", errors.New("too many files with the same name")
}

func freeSpace(dir string) int64 {
	var s syscall.Statfs_t
	if syscall.Statfs(dir, &s) != nil {
		return 1 << 62
	}
	return int64(s.Bavail) * int64(s.Bsize)
}

// ---------- phone to Mac ----------

type upFile struct {
	Name  string `json:"name"`
	Rel   string `json:"rel"` // set by the app when a whole folder is sent: folder/sub/name
	Size  int64  `json:"size"`
	Mtime int64  `json:"mtime"`
}

type upReq struct {
	Files []upFile `json:"files"`
	Thumb string   `json:"thumb"`
	From  string   `json:"from"` // the name of a guest
}

func (h *Hub) upStart(w http.ResponseWriter, r *http.Request) {
	var q upReq
	if !readJSON(w, r, &q) {
		return
	}
	guest, from := "", ""
	if !h.isPhone(r) && h.isGuest(r) {
		if guest, from = nearGuest, oneLine(q.From, 40); from == "" {
			from = "Someone"
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if guest != "" && !h.guests.open && !h.guestsHere() {
		http.Error(w, "The code is closed.", http.StatusForbidden)
		return
	}
	b, status, why := h.newBatch(&q, guest, from)
	if why != "" {
		http.Error(w, why, status)
		return
	}
	h.dirty = true
	type out struct {
		ID   string `json:"id"`
		Done bool   `json:"done"`
		Have []int  `json:"have"`
	}
	res := []out{}
	for _, f := range b.Files {
		o := out{ID: f.ID, Done: f.Done, Have: []int{}}
		for i, ok := range f.have {
			if ok {
				o.Have = append(o.Have, i)
			}
		}
		res = append(res, o)
	}
	writeJSON(w, map[string]any{"id": b.ID, "chunk": chunkSize, "pack": packLimit, "files": res})
}

// newBatch gets ready for files that are about to arrive, or finds the ones that were interrupted. It says why not, with
// a status for the web, when there is no room for them. The caller holds the lock.
func (h *Hub) newBatch(q *upReq, guest, from string) (*Batch, int, string) {
	if len(q.Files) == 0 || len(q.Files) > 20000 {
		return nil, 400, "Pick between 1 and 20,000 files."
	}
	if err := os.MkdirAll(h.saveDir, 0o755); err != nil {
		return nil, 500, "The Mac could not open its Downloads folder. Allow Hop in System Settings, Privacy & Security, Files and Folders."
	}
	b := h.findResumable(q, guest)
	if b == nil {
		b = &Batch{ID: randHex(8), Dir: "mac", State: "moving", At: time.Now(), lastMove: time.Now(), Thumb: readThumb(q.Thumb), Guest: guest, From: from}
		b.ctx, b.stop = context.WithCancel(context.Background())
		var reserved int64
		for _, o := range h.batches {
			if o.Dir == "mac" && o.live() {
				reserved += o.Size - o.moved()
			}
		}
		free := freeSpace(h.saveDir)
		for _, f := range q.Files {
			if f.Size < 0 || f.Size > 1<<50 {
				return nil, http.StatusInsufficientStorage, "One of those files has a size Hop cannot handle."
			}
			b.Size += f.Size
		}
		if b.Size > free-reserved-(500<<20) {
			return nil, http.StatusInsufficientStorage, fmt.Sprintf("Your Mac needs %s but has only %s free. Free up space and try again.", human(b.Size), human(free))
		}
		for _, f := range q.Files {
			b.Files = append(b.Files, &File{ID: randHex(8), Name: safeName(f.Name), Rel: safeRel(f.Rel), Size: f.Size, Mtime: f.Mtime,
				have: make([]bool, (f.Size+chunkSize-1)/chunkSize), prog: map[int]int64{}})
		}
		b.Label = b.Files[0].Name
		if top, _, ok := strings.Cut(b.Files[0].Rel, "/"); ok {
			b.Label = top
			b.Zip = !slices.ContainsFunc(b.Files, func(f *File) bool { return !strings.HasPrefix(f.Rel, top+"/") })
		}
		if guest == "" { // a guest could otherwise find out what is in the folder
			h.already(b)
		}
		h.batches = append(h.batches, b)
	}
	b.State, b.lastMove = "moving", time.Now()
	if b.filesDone() == len(b.Files) {
		b.State = "done"
		b.mark()
	}
	for _, f := range b.Files {
		if f.Size == 0 && !f.Done {
			if err := h.openPart(f); err == nil {
				err = h.finish(b, f)
				if err != nil {
					b.State, b.Err = "failed", err.Error()
				}
			}
		}
	}
	h.dirty = true
	return b, 0, ""
}

// Picking the same files again continues where an interrupted transfer stopped.
func (h *Hub) findResumable(q *upReq, guest string) *Batch {
next:
	for _, b := range h.batches {
		if b.Dir != "mac" || b.State != "paused" || b.Guest != guest || len(b.Files) != len(q.Files) {
			continue
		}
		for i, f := range b.Files {
			if f.Name != safeName(q.Files[i].Name) || f.Rel != safeRel(q.Files[i].Rel) || f.Size != q.Files[i].Size {
				continue next
			}
		}
		return b
	}
	return nil
}

// already finds files that arrived earlier, before Hop or the phone app was restarted or updated. Name, size and
// time are all the same then, so sending a folder again only sends what is missing.
func (h *Hub) already(b *Batch) {
	for _, f := range b.Files {
		p := filepath.Join(h.saveDir, f.Name)
		if f.Rel != "" {
			p = filepath.Join(h.saveDir, filepath.Dir(filepath.FromSlash(f.Rel)), f.Name)
		}
		st, err := os.Lstat(p)
		if err != nil || !st.Mode().IsRegular() || f.Mtime <= 0 || st.Size() != f.Size || st.ModTime().UnixMilli() != f.Mtime {
			continue
		}
		f.Done, f.moved, f.final = true, f.Size, p
		if top, _, ok := strings.Cut(f.Rel, "/"); ok {
			if b.tops == nil {
				b.tops = map[string]string{}
			}
			b.tops[top] = filepath.Join(h.saveDir, top) // the rest belongs in the same folder
		}
	}
}

func (h *Hub) openPart(f *File) error {
	if f.f != nil {
		return nil
	}
	f.part = filepath.Join(h.saveDir, "."+f.ID+".hop-part")
	var err error
	f.f, err = os.OpenFile(f.part, os.O_CREATE|os.O_RDWR, 0o644)
	return err
}

func (h *Hub) finish(b *Batch, f *File) error {
	err := f.f.Close()
	f.f = nil
	if err != nil {
		return err
	}
	dir := h.saveDir
	if f.Rel != "" {
		if dir, err = b.folder(h.saveDir, f.Rel); err != nil {
			return err
		}
	}
	p, err := reserve(dir, f.Name)
	if err != nil {
		return err
	}
	if err := os.Rename(f.part, p); err != nil {
		return err
	}
	if f.Mtime > 0 {
		t := time.UnixMilli(f.Mtime)
		_ = os.Chtimes(p, t, t)
	}
	f.final, f.Done, f.moved = p, true, f.Size
	if b.filesDone() == len(b.Files) {
		b.State = "done"
		from := "your phone"
		if b.From != "" {
			from = b.From
		}
		msg := filepath.Base(p) + " arrived from " + from
		if len(b.Files) > 1 {
			msg = fmt.Sprintf("%d files arrived from %s", len(b.Files), from)
		}
		h.notify(msg)
		log.Print("received ", b.report())
	}
	return nil
}

func (h *Hub) upChunk(w http.ResponseWriter, r *http.Request) {
	idx, err := strconv.Atoi(r.PathValue("n"))
	h.mu.Lock()
	b, f := h.find(r.PathValue("batch"), r.PathValue("file"))
	if b == nil || b.Dir != "mac" || !b.live() || err != nil || idx < 0 || idx >= len(f.have) {
		h.mu.Unlock()
		http.Error(w, "This transfer was cancelled.", http.StatusGone)
		return
	}
	if f.Done || f.have[idx] {
		h.mu.Unlock()
		io.Copy(io.Discard, r.Body)
		w.WriteHeader(204)
		return
	}
	if err := h.openPart(f); err != nil {
		h.mu.Unlock()
		http.Error(w, err.Error(), 500)
		return
	}
	fd := f.f
	b.State = "moving"
	b.used(r)
	// After a break the phone sends the piece again, while the first try may still trickle in. The newest one counts.
	if f.turn == nil {
		f.turn = map[int]int{}
	}
	f.turn[idx]++
	turn := f.turn[idx]
	h.mu.Unlock()

	off := int64(idx) * chunkSize
	want := min(int64(chunkSize), f.Size-off)
	if r.ContentLength != want {
		http.Error(w, "wrong piece size", 400)
		return
	}
	// Give up on silent connections so a phone that walked away does not hold the slot.
	rc := http.NewResponseController(w)
	buf := make([]byte, 64<<10)
	var n int64
	for n < want {
		_ = rc.SetReadDeadline(time.Now().Add(30 * time.Second))
		m, rerr := io.ReadFull(r.Body, buf[:min(int64(len(buf)), want-n)])
		if m > 0 {
			h.mu.Lock()
			old := f.Done || f.have[idx] || f.turn[idx] != turn
			h.mu.Unlock()
			if old {
				http.Error(w, "this piece came another way", http.StatusConflict)
				return
			}
			if _, werr := fd.WriteAt(buf[:m], off+n); werr != nil {
				h.mu.Lock()
				old = f.Done || f.f != fd
				h.mu.Unlock()
				if old {
					http.Error(w, "this piece came another way", http.StatusConflict)
					return
				}
				h.fail(b, "Could not write to disk: "+werr.Error())
				http.Error(w, werr.Error(), 500)
				return
			}
			n += int64(m)
			h.mu.Lock()
			if !b.live() {
				h.mu.Unlock()
				http.Error(w, "This transfer was cancelled.", http.StatusGone)
				return
			}
			if b.Guest == "" {
				h.dataAt = time.Now()
			}
			if !f.have[idx] && f.turn[idx] == turn {
				f.prog[idx] = n
				f.recount()
				b.mark()
				h.dirty = true
			}
			h.mu.Unlock()
		}
		if rerr != nil {
			break
		}
	}
	_ = rc.SetReadDeadline(time.Time{})
	h.mu.Lock()
	defer h.mu.Unlock()
	h.dirty = true
	if f.Done || f.have[idx] {
		w.WriteHeader(204)
		return
	}
	if f.turn[idx] != turn {
		http.Error(w, "this piece came another way", http.StatusConflict)
		return
	}
	delete(f.prog, idx)
	if n < want {
		f.recount()
		http.Error(w, "piece was cut off", 400)
		return
	}
	f.have[idx] = true
	f.recount()
	all := true
	for _, ok := range f.have {
		all = all && ok
	}
	if all {
		if err := h.finish(b, f); err != nil {
			b.State, b.Err = "failed", err.Error()
			http.Error(w, err.Error(), 500)
			return
		}
	}
	w.WriteHeader(204)
}

const packLimit = 4 << 20 // files up to this size can share a request

// upPack takes many small files in one request. One request per file would spend most of its time waiting
// for answers on a busy Wi-Fi. Each file comes as its place in the list, its size, then its bytes.
func (h *Hub) upPack(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	b, _ := h.find(r.PathValue("batch"), "")
	if b != nil {
		b.used(r)
	}
	h.mu.Unlock()
	rc := http.NewResponseController(w)
	defer rc.SetReadDeadline(time.Time{})
	read := func(p []byte) error {
		_ = rc.SetReadDeadline(time.Now().Add(30 * time.Second))
		_, err := io.ReadFull(r.Body, p)
		return err
	}
	buf := make([]byte, packLimit)
	for {
		var head [8]byte
		if err := read(head[:]); err == io.EOF {
			w.WriteHeader(204)
			return
		} else if err != nil {
			http.Error(w, "the files were cut off", 400)
			return
		}
		i, n := binary.BigEndian.Uint32(head[:4]), int64(binary.BigEndian.Uint32(head[4:]))
		h.mu.Lock()
		if b == nil || b.Dir != "mac" || !b.live() {
			h.mu.Unlock()
			http.Error(w, "This transfer was cancelled.", http.StatusGone)
			return
		}
		if int64(i) >= int64(len(b.Files)) || n > packLimit || n == 0 || b.Files[i].Size != n {
			h.mu.Unlock()
			http.Error(w, "wrong size", 400)
			return
		}
		f := b.Files[i]
		b.State = "moving"
		h.mu.Unlock()
		for at := int64(0); at < n; {
			k := min(n-at, 64<<10)
			err := read(buf[at : at+k])
			at += k
			h.mu.Lock()
			h.dataAt = time.Now()
			if err != nil {
				at = 0
			}
			if !f.Done {
				f.prog[0] = at
				f.recount()
				b.mark()
				h.dirty = true
			}
			h.mu.Unlock()
			if err != nil {
				http.Error(w, "the files were cut off", 400)
				return
			}
		}
		h.mu.Lock()
		if !f.Done && b.live() {
			err := h.openPart(f)
			if err == nil {
				_, err = f.f.WriteAt(buf[:n], 0)
			}
			if err == nil {
				delete(f.prog, 0)
				f.have[0] = true
				err = h.finish(b, f)
			}
			if err != nil {
				h.mu.Unlock()
				h.fail(b, "Could not write to disk: "+err.Error())
				http.Error(w, err.Error(), 500)
				return
			}
		}
		h.mu.Unlock()
	}
}

func (f *File) recount() {
	var t int64
	for i, ok := range f.have {
		if ok {
			t += min(int64(chunkSize), f.Size-int64(i)*chunkSize)
		}
	}
	for _, n := range f.prog {
		t += n
	}
	f.moved = t
}

func (h *Hub) fail(b *Batch, msg string) {
	h.mu.Lock()
	if b.live() {
		b.State, b.Err = "failed", msg
		b.stop()
		h.cleanParts(b)
	}
	h.dirty = true
	h.mu.Unlock()
}

func (h *Hub) cleanParts(b *Batch) {
	for _, f := range b.Files {
		if f.f != nil {
			f.f.Close()
			f.f = nil
		}
		if f.part != "" && !f.Done {
			os.Remove(f.part)
		}
	}
}

// ---------- Mac to phone ----------
//
// The Mac window keeps the file handles. When the phone asks for bytes, the window streams exactly
// that range through this process, so nothing is copied to disk or loaded into memory first.

type offerReq struct {
	CID     string `json:"cid"`
	To      string `json:"to"` // a guest, or nobody for the phone
	Batches []struct {
		ID    string  `json:"id"`
		Zip   bool    `json:"zip"`
		Label string  `json:"label"`
		Thumb string  `json:"thumb"`
		Files []*File `json:"files"`
	} `json:"batches"`
}

func goodID(s string) bool {
	if len(s) < 8 || len(s) > 40 {
		return false
	}
	for _, c := range s {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'z') {
			return false
		}
	}
	return true
}

func (h *Hub) offer(w http.ResponseWriter, r *http.Request) {
	var q offerReq
	if !readJSON(w, r, &q) {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, in := range q.Batches {
		if !goodID(in.ID) || len(in.Files) == 0 {
			http.Error(w, "bad offer", 400)
			return
		}
		b := &Batch{ID: in.ID, Dir: "phone", Zip: in.Zip, Label: in.Label, State: "offered", Owner: q.CID, At: time.Now(), Thumb: readThumb(in.Thumb)}
		b.ctx, b.stop = context.WithCancel(context.Background())
		for _, f := range in.Files {
			if !goodID(f.ID) || f.Size < 0 {
				http.Error(w, "bad offer", 400)
				return
			}
			f.Done = false
			b.Size += f.Size
			b.Files = append(b.Files, f)
		}
		if q.To != "" && !h.guestTo(b, q.To) {
			http.Error(w, "They are no longer here. Let them scan the code again.", http.StatusGone)
			return
		}
		h.batches = append(h.batches, b)
	}
	h.dirty = true
	w.WriteHeader(204)
}

type pull struct {
	ID    string   `json:"rid"`
	File  string   `json:"file"`
	Files []string `json:"files,omitempty"` // several whole files, one after the other
	Start int64    `json:"start"`
	End   int64    `json:"end"`
	body  chan io.Reader
	done  chan struct{}
}

type counter struct {
	w  io.Writer
	fn func(int)
}

func (c counter) Write(p []byte) (int, error) {
	n, err := c.w.Write(p)
	c.fn(n)
	return n, err
}

// ask gets the bytes that p names from the Mac window. done has to be called when they are no longer needed.
func (h *Hub) ask(ctx context.Context, b *Batch, p *pull) (src io.Reader, done func(), err error) {
	p.ID, p.body, p.done = randHex(8), make(chan io.Reader), make(chan struct{})
	h.mu.Lock()
	win := h.windows[b.Owner]
	if win == nil {
		h.mu.Unlock()
		return nil, nil, errors.New("the Hop window on the Mac was closed")
	}
	h.pulls[p.ID] = p
	h.mu.Unlock()
	done = func() {
		h.mu.Lock()
		delete(h.pulls, p.ID)
		h.mu.Unlock()
		close(p.done)
	}
	t := time.NewTimer(20 * time.Second)
	defer t.Stop()
	select {
	case win.pulls <- p:
		select {
		case src = <-p.body:
			return src, done, nil
		case <-t.C:
		case <-ctx.Done():
		}
	case <-t.C:
	case <-ctx.Done():
	}
	done()
	if ctx.Err() != nil {
		return nil, nil, ctx.Err()
	}
	return nil, nil, errors.New("the Hop window on the Mac is not answering")
}

// stream copies bytes [start,end) of f to dst.
func (h *Hub) stream(ctx context.Context, b *Batch, f *File, start, end int64, dst io.Writer) error {
	if start >= end {
		return nil
	}
	if f.path != "" {
		fd, err := os.Open(f.path)
		if err != nil {
			return err
		}
		defer fd.Close()
		if _, err := fd.Seek(start, io.SeekStart); err != nil {
			return err
		}
		return h.pump(ctx, b, f, start, end, fd, dst)
	}
	src, done, err := h.ask(ctx, b, &pull{File: f.ID, Start: start, End: end})
	if err != nil {
		return err
	}
	defer done()
	return h.pump(ctx, b, f, start, end, src, dst)
}

// pump copies bytes [start,end) of f from src to dst and records what has gone out.
func (h *Hub) pump(ctx context.Context, b *Batch, f *File, start, end int64, src io.Reader, dst io.Writer) error {
	pos := start
	cw := counter{dst, func(n int) {
		h.mu.Lock()
		f.sent, f.moved = addSpan(f.sent, span{pos, pos + int64(n)})
		b.mark()
		if b.State == "offered" || b.State == "paused" {
			b.State = "moving"
		}
		h.dirty = true
		h.mu.Unlock()
		pos += int64(n)
	}}
	stopped := make(chan struct{})
	defer close(stopped)
	if c, ok := src.(io.Closer); ok {
		go func() {
			select {
			case <-ctx.Done():
				c.Close()
			case <-stopped:
			}
		}()
	}
	n, err := io.CopyBuffer(cw, io.LimitReader(src, end-start), make([]byte, min(1<<20, end-start)))
	if err == nil && n < end-start {
		err = io.ErrUnexpectedEOF
	}
	return err
}

func (h *Hub) relay(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	p := h.pulls[r.PathValue("rid")]
	h.mu.Unlock()
	if p == nil {
		http.Error(w, "gone", http.StatusGone)
		return
	}
	select {
	case p.body <- r.Body:
		<-p.done
	case <-p.done:
	}
	w.WriteHeader(204)
}

func parseRange(s string, size int64) (start, end int64, partial, ok bool) {
	v, found := strings.CutPrefix(s, "bytes=")
	if !found || strings.Contains(v, ",") {
		return 0, size, false, true
	}
	a, z, found := strings.Cut(v, "-")
	if !found {
		return 0, size, false, true
	}
	if a == "" {
		n, err := strconv.ParseInt(z, 10, 64)
		if err != nil || n <= 0 {
			return 0, 0, false, false
		}
		return max(0, size-n), size, true, size > 0
	}
	start, err := strconv.ParseInt(a, 10, 64)
	if err != nil || start >= size || start < 0 {
		return 0, 0, false, false
	}
	end = size
	if z != "" {
		e, err := strconv.ParseInt(z, 10, 64)
		if err != nil || e < start {
			return 0, 0, false, false
		}
		end = min(size, e+1)
	}
	return start, end, true, true
}

type deadlineWriter struct {
	w  http.ResponseWriter
	rc *http.ResponseController
}

func (d deadlineWriter) Write(p []byte) (int, error) {
	_ = d.rc.SetWriteDeadline(time.Now().Add(60 * time.Second))
	return d.w.Write(p)
}

func disposition(name string) string {
	if v := mime.FormatMediaType("attachment", map[string]string{"filename": name}); v != "" {
		return v
	}
	return "attachment; filename*=UTF-8''" + url.PathEscape(name)
}

func (h *Hub) get(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	b, f := h.find(r.PathValue("batch"), r.PathValue("file"))
	if b == nil || b.Dir != "phone" || b.Guest != "" || !(b.live() || b.State == "done") || b.Text != "" || b.past || (!b.Local && h.windows[b.Owner] == nil) {
		h.mu.Unlock()
		http.Error(w, "This file is no longer offered. Send it again from the Mac.", http.StatusGone)
		return
	}
	h.mu.Unlock()
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	defer context.AfterFunc(b.ctx, cancel)()
	dst := deadlineWriter{w, http.NewResponseController(w)}
	hd := w.Header()
	hd.Set("Cache-Control", "no-store")
	hd.Set("X-Content-Type-Options", "nosniff")

	var err error
	whole := b.Zip && r.PathValue("file") == "all" // a browser takes a folder as one zip, the app file by file
	if whole {
		hd.Set("Content-Type", "application/zip")
		hd.Set("Content-Disposition", disposition(safeName(b.Label)+".zip"))
		if r.Method == http.MethodHead {
			return
		}
		h.mu.Lock()
		for _, x := range b.Files { // a zip always starts over
			x.sent, x.moved, x.Done = nil, 0, false
		}
		h.mu.Unlock()
		err = h.writeZip(ctx, b, dst)
	} else {
		size := f.Size
		start, end, partial, ok := parseRange(r.Header.Get("Range"), size)
		etag := `"` + f.ID + `"`
		if ir := r.Header.Get("If-Range"); ir != "" && ir != etag {
			start, end, partial, ok = 0, size, false, true
		}
		if !ok {
			hd.Set("Content-Range", fmt.Sprintf("bytes */%d", size))
			http.Error(w, "bad range", http.StatusRequestedRangeNotSatisfiable)
			return
		}
		ct := mime.TypeByExtension(strings.ToLower(filepath.Ext(f.Name)))
		if ct == "" {
			ct = "application/octet-stream"
		}
		hd.Set("Content-Type", ct)
		hd.Set("Content-Disposition", disposition(safeName(f.Name)))
		hd.Set("Accept-Ranges", "bytes")
		hd.Set("ETag", etag)
		hd.Set("Content-Length", strconv.FormatInt(end-start, 10))
		if partial {
			hd.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end-1, size))
			w.WriteHeader(http.StatusPartialContent)
		}
		if r.Method == http.MethodHead {
			return
		}
		err = h.stream(ctx, b, f, start, end, dst)
	}

	h.mu.Lock()
	h.dirty = true
	if err != nil {
		if b.live() {
			b.State = "paused"
		}
		h.mu.Unlock()
		// Break the connection so the phone never mistakes a cut-off file for a whole one.
		panic(http.ErrAbortHandler)
	}
	if whole {
		for _, x := range b.Files {
			x.Done = true
		}
	} else if f.moved == f.Size {
		f.Done = true
	}
	if b.live() && b.filesDone() == len(b.Files) {
		b.State = "done"
	}
	h.mu.Unlock()
}

// getPack answers with many small files at once, as upPack takes them: each as its place in the list, its size, then
// its bytes. One request per file would spend most of its time waiting.
func (h *Hub) getPack(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	b, _ := h.find(r.PathValue("batch"), "")
	if b == nil || b.Dir != "phone" || !(b.live() || b.State == "done") || b.Text != "" || b.past || b.Guest != "" || (!b.Local && h.windows[b.Owner] == nil) {
		h.mu.Unlock()
		http.Error(w, "This file is no longer offered. Send it again from the Mac.", http.StatusGone)
		return
	}
	b.used(r)
	h.mu.Unlock()
	var files []*File
	var at []uint32
	var ids []string
	var size int64
	for _, s := range strings.Split(r.URL.Query().Get("files"), ",") {
		i, err := strconv.Atoi(s)
		if err != nil || i < 0 || i >= len(b.Files) || b.Files[i].Size > packLimit || len(files) >= 500 {
			http.Error(w, "bad request", 400)
			return
		}
		f := b.Files[i]
		files, at, size = append(files, f), append(at, uint32(i)), size+8+f.Size
		if f.Size > 0 {
			ids = append(ids, f.ID)
		}
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	defer context.AfterFunc(b.ctx, cancel)()
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
	dst := deadlineWriter{w, http.NewResponseController(w)}

	err := func() error {
		var src io.Reader
		if !b.Local && len(ids) > 0 { // the window hands over all of them in one go
			body, done, err := h.ask(ctx, b, &pull{Files: ids})
			if err != nil {
				return err
			}
			defer done()
			src = body
		}
		for i, f := range files {
			if _, err := dst.Write(binary.BigEndian.AppendUint32(binary.BigEndian.AppendUint32(nil, at[i]), uint32(f.Size))); err != nil {
				return err
			}
			var err error
			if f.Size == 0 {
				continue
			} else if b.Local {
				err = h.stream(ctx, b, f, 0, f.Size, dst)
			} else {
				err = h.pump(ctx, b, f, 0, f.Size, src, dst)
			}
			if err != nil {
				return err
			}
		}
		return nil
	}()

	h.mu.Lock()
	defer h.mu.Unlock()
	h.dirty = true
	for _, f := range files {
		f.Done = f.Done || f.moved == f.Size && (f.Size > 0 || err == nil)
	}
	if err != nil {
		if b.live() {
			b.State = "paused"
		}
		panic(http.ErrAbortHandler) // so that the phone does not take a part for the whole
	}
	if b.live() && b.filesDone() == len(b.Files) {
		b.State = "done"
	}
}

func (h *Hub) writeZip(ctx context.Context, b *Batch, dst io.Writer) error {
	z := zip.NewWriter(dst)
	for _, f := range b.Files {
		parts := []string{}
		for _, p := range strings.Split(f.Rel, "/") {
			if p != "" && p != "." && p != ".." {
				parts = append(parts, p)
			}
		}
		if len(parts) == 0 {
			parts = []string{f.Name}
		}
		// Stored, not compressed: photos and videos do not shrink, and this keeps full speed.
		w, err := z.CreateHeader(&zip.FileHeader{Name: strings.Join(parts, "/"), Method: zip.Store, Modified: time.UnixMilli(f.Mtime)})
		if err != nil {
			return err
		}
		if err := h.stream(ctx, b, f, 0, f.Size, w); err != nil {
			return err
		}
	}
	return z.Close()
}

// readThumb accepts only a small JPEG, which the sending page drew itself.
func readThumb(s string) []byte {
	v, ok := strings.CutPrefix(s, "data:image/jpeg;base64,")
	if !ok || len(v) > 80<<10 {
		return nil
	}
	b, err := base64.StdEncoding.DecodeString(v)
	if err != nil {
		return nil
	}
	return b
}

// offerPaths offers files that already have a path on this Mac: `Hop file folder ...` in Terminal.
func (h *Hub) offerPaths(paths []string) error {
	var out []*Batch
	add := func(label string, zip bool, fs []*File) {
		b := &Batch{ID: randHex(8), Dir: "phone", Zip: zip, Local: true, Label: label, State: "offered", At: time.Now(), Files: fs}
		b.ctx, b.stop = context.WithCancel(context.Background())
		for _, f := range fs {
			b.Size += f.Size
		}
		out = append(out, b)
	}
	entry := func(p, rel string, st os.FileInfo) *File {
		return &File{ID: randHex(8), Name: filepath.Base(p), Rel: rel, Size: st.Size(), Mtime: st.ModTime().UnixMilli(), path: p}
	}
	var loose []*File
	for _, p := range paths {
		st, err := os.Stat(p)
		if err != nil {
			return err
		}
		if !st.IsDir() {
			loose = append(loose, entry(p, "", st))
			continue
		}
		var fs []*File
		err = filepath.Walk(p, func(q string, st os.FileInfo, err error) error {
			if err != nil {
				return err
			}
			if st.Mode().IsRegular() && st.Name() != ".DS_Store" {
				rel, _ := filepath.Rel(filepath.Dir(p), q)
				fs = append(fs, entry(q, filepath.ToSlash(rel), st))
			}
			return nil
		})
		if err != nil {
			return err
		}
		if len(fs) > 0 {
			add(filepath.Base(p), true, fs)
		}
	}
	if len(loose) > 0 {
		add(loose[0].Name, false, loose)
	}
	h.mu.Lock()
	h.batches = append(h.batches, out...)
	h.dirty = true
	h.mu.Unlock()
	for _, b := range out {
		if i := slices.IndexFunc(b.Files, func(f *File) bool { return isPicture(f.Name) && f.Size < 100<<20 }); i >= 0 {
			go h.drawThumb(b, b.Files[i].path)
		}
	}
	return nil
}

func isPicture(name string) bool {
	return slices.Contains([]string{".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic", ".tif", ".tiff"}, strings.ToLower(filepath.Ext(name)))
}

// drawThumb makes the small picture that both screens show, with the tool macOS has for it.
func (h *Hub) drawThumb(b *Batch, path string) {
	d, err := os.MkdirTemp("", "hop")
	if err != nil {
		return
	}
	defer os.RemoveAll(d)
	out := filepath.Join(d, "t.jpg")
	ctx, stop := context.WithTimeout(context.Background(), 10*time.Second)
	defer stop()
	if exec.CommandContext(ctx, "/usr/bin/sips", "-s", "format", "jpeg", "-Z", "160", path, "--out", out).Run() != nil {
		return
	}
	t, err := os.ReadFile(out)
	if err != nil || len(t) > 200<<10 {
		return
	}
	h.mu.Lock()
	b.Thumb = t
	h.dirty = true
	h.mu.Unlock()
}

func human(n int64) string {
	x, u := float64(n), 0
	units := []string{"B", "KB", "MB", "GB", "TB"}
	for x >= 1000 && u < 4 {
		x /= 1000
		u++
	}
	if u < 3 {
		return fmt.Sprintf("%.0f %s", x, units[u])
	}
	return fmt.Sprintf("%.1f %s", x, units[u])
}
