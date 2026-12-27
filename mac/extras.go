package main

import (
	"encoding/json"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"time"
)

// ---------- the system's own Bluetooth sender ----------
//
// This works with any phone that is paired in Bluetooth settings, also one without Hop. Hop's own Bluetooth is in blue.go.

// bluetooth asks for files with a normal Mac dialog and hands them to Bluetooth File Exchange.
func (h *Hub) bluetooth(w http.ResponseWriter, r *http.Request) {
	if runtime.GOOS != "darwin" {
		http.Error(w, "Bluetooth sending needs a Mac.", http.StatusNotImplemented)
		return
	}
	out, err := exec.CommandContext(r.Context(), "osascript",
		"-e", `tell me to activate`,
		"-e", `set fs to choose file with prompt "Choose files to send over Bluetooth" with multiple selections allowed`,
		"-e", `set out to ""`,
		"-e", `repeat with f in fs`,
		"-e", `set out to out & POSIX path of f & linefeed`,
		"-e", `end repeat`,
		"-e", `return out`).Output()
	if err != nil { // closing the dialog ends up here too
		w.WriteHeader(204)
		return
	}
	args := []string{"-a", "Bluetooth File Exchange"}
	for _, p := range strings.Split(string(out), "\n") {
		if p != "" {
			args = append(args, p)
		}
	}
	if len(args) == 2 {
		w.WriteHeader(204)
		return
	}
	if err := exec.Command("open", args...).Run(); err != nil {
		http.Error(w, "Bluetooth File Exchange did not open. You can find it in Applications, Utilities.", 500)
		return
	}
	w.WriteHeader(204)
}

func (h *Hub) openThing(w http.ResponseWriter, r *http.Request) {
	var arg string
	switch r.PathValue("what") {
	case "bluetooth":
		arg = "x-apple.systempreferences:com.apple.BluetoothSettings"
	case "privacy":
		arg = "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?Privacy_Bluetooth"
	case "sharing":
		arg = "x-apple.systempreferences:com.apple.Sharing-Settings.extension"
	case "location":
		arg = "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?Privacy_LocationServices"
	case "wifi":
		arg = "x-apple.systempreferences:com.apple.wifi-settings-extension"
	case "folder":
		h.mu.Lock()
		arg = h.saveDir
		h.mu.Unlock()
		_ = os.MkdirAll(arg, 0o755)
	default:
		http.NotFound(w, r)
		return
	}
	if runtime.GOOS == "darwin" {
		if err := exec.Command("open", arg).Run(); err != nil {
			http.Error(w, "That did not open.", 500)
			return
		}
	}
	w.WriteHeader(204)
}

// openable lists the kinds of file that Hop opens directly. Anything that could run as a program is only shown in Finder.
func openable(name string) bool {
	switch strings.ToLower(filepath.Ext(name)) {
	case ".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic", ".heif", ".dng", ".bmp", ".tif", ".tiff",
		".mp4", ".mov", ".m4v", ".mkv", ".webm", ".3gp", ".avi", ".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg", ".opus",
		".pdf", ".txt", ".csv", ".md", ".rtf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".pages", ".numbers", ".key", ".epub":
		return true
	}
	return false
}

// ---------- settings ----------

func (h *Hub) set(w http.ResponseWriter, r *http.Request) {
	switch r.PathValue("what") {
	case "login":
		var q struct{ On bool }
		if !readJSON(w, r, &q) {
			return
		}
		if err := setLogin(q.On); err != nil {
			http.Error(w, "That setting could not be saved: "+err.Error(), 500)
			return
		}
	case "blue": // from now on Hop may use Bluetooth, and macOS asks once whether that is all right
		h.mu.Lock()
		h.cfg.Blue = true
		err := h.cfg.save()
		h.wakeBlue()
		h.mu.Unlock()
		if err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
	case "folder":
		if runtime.GOOS != "darwin" {
			http.Error(w, "Choosing a folder needs a Mac.", http.StatusNotImplemented)
			return
		}
		out, err := exec.CommandContext(r.Context(), "osascript", "-e", `tell me to activate`,
			"-e", `return POSIX path of (choose folder with prompt "Where should files from your phone go?")`).Output()
		p := strings.TrimSpace(string(out))
		if err != nil || p == "" {
			w.WriteHeader(204)
			return
		}
		if err := h.setFolder(filepath.Clean(p)); err != "" {
			http.Error(w, err, 400)
			return
		}
	default:
		http.NotFound(w, r)
		return
	}
	h.mu.Lock()
	h.dirty = true
	h.mu.Unlock()
	w.WriteHeader(204)
}

func (h *Hub) setFolder(p string) string {
	t := filepath.Join(p, ".hop-test")
	if os.WriteFile(t, []byte("x"), 0o600) != nil {
		return "Hop cannot save in that folder. Choose another one."
	}
	os.Remove(t)
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, b := range h.batches {
		if b.Dir == "mac" && b.live() {
			return "Files are still arriving. Change the folder when they are done."
		}
	}
	h.saveDir, h.cfg.Save = p, p
	if err := h.cfg.save(); err != nil {
		return err.Error()
	}
	return ""
}

func shortPath(p string) string {
	home, _ := os.UserHomeDir()
	if s, ok := strings.CutPrefix(p, home+"/"); ok && home != "" {
		return s
	}
	return p
}

func loginFile() string {
	home, _ := os.UserHomeDir()
	return filepath.Join(home, "Library", "LaunchAgents", "app.hop.transfer.plist")
}

func startsAtLogin() bool {
	_, err := os.Stat(loginFile())
	return err == nil
}

func setLogin(on bool) error {
	if !on {
		if err := os.Remove(loginFile()); err != nil && !os.IsNotExist(err) {
			return err
		}
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(loginFile()), 0o755); err != nil {
		return err
	}
	esc := strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;").Replace(exe)
	return os.WriteFile(loginFile(), []byte(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>app.hop.transfer</string>
<key>ProgramArguments</key><array><string>`+esc+`</string><string>-background</string></array>
<key>RunAtLoad</key><true/>
<key>AbandonProcessGroup</key><true/>
</dict></plist>
`), 0o644)
}

// ---------- history ----------

type past struct {
	ID    string    `json:"id"`
	Dir   string    `json:"dir"`
	Label string    `json:"label"`
	Zip   bool      `json:"zip,omitempty"`
	Count int       `json:"count"`
	Size  int64     `json:"size"`
	At    time.Time `json:"at"`
	Took  float64   `json:"took"`
	Path  string    `json:"path,omitempty"` // the last file saved on this Mac
	First string    `json:"first,omitempty"`
	From  string    `json:"from,omitempty"` // a guest's name
}

// saveHistory remembers finished file transfers, so the list survives a restart. Texts are not kept.
func (h *Hub) saveHistory() {
	if h.history == "" {
		return
	}
	ps := []past{}
	for _, b := range h.batches {
		if b.State == "done" && b.Text == "" {
			n := b.count
			if n == 0 {
				n = len(b.Files)
			}
			ps = append(ps, past{b.ID, b.Dir, b.Label, b.Zip, n, b.Size, b.At, b.took.Seconds(), b.Files[len(b.Files)-1].final, b.Files[0].final, b.From})
		}
	}
	ps = ps[max(0, len(ps)-40):]
	b, _ := json.Marshal(ps)
	if string(b) == h.saved {
		return
	}
	if err := os.WriteFile(h.history, b, 0o600); err != nil {
		log.Print("history: ", err)
	}
	h.saved = string(b)
}

func (h *Hub) loadHistory(p string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.history = p
	b, err := os.ReadFile(p)
	if err != nil {
		return
	}
	var ps []past
	if json.Unmarshal(b, &ps) != nil {
		return
	}
	for _, x := range ps {
		if x.Dir != "mac" && x.Dir != "phone" {
			continue
		}
		fs := []*File{{ID: randHex(8), Name: x.Label, Size: x.Size, Done: true, moved: x.Size, final: x.First}}
		if x.First != "" {
			fs[0].Name = filepath.Base(x.First)
		}
		if x.Path != x.First {
			fs = append(fs, &File{ID: randHex(8), Name: filepath.Base(x.Path), Done: true, final: x.Path})
		}
		guest := ""
		if x.From != "" {
			guest = "past"
		}
		h.batches = append(h.batches, &Batch{ID: x.ID, Dir: x.Dir, Label: x.Label, Zip: x.Zip, Size: x.Size, State: "done", At: x.At,
			took: time.Duration(x.Took * float64(time.Second)), stop: func() {}, Files: fs, count: x.Count, past: true, Guest: guest, From: x.From})
	}
	slices.SortStableFunc(h.batches, func(a, b *Batch) int { return a.At.Compare(b.At) })
}

func link(t string) string {
	if u, err := url.Parse(t); err == nil && len(t) < 4000 && !strings.ContainsAny(t, " \n\t") && (u.Scheme == "http" || u.Scheme == "https") && u.Host != "" {
		return t
	}
	return ""
}
