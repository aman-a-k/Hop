package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"testing"
)

func who(c *Config) identity { return identity{c.Token, c.ID, c.Cert, c.Key} }

func TestPhonesStayKnown(t *testing.T) {
	dir := t.TempDir()
	first, err := loadConfig(dir)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "config.json")

	// Hop 1 writes the file back with only what it knows.
	b, _ := json.Marshal(map[string]any{"port": 4747, "admin": first.Admin, "token": first.Token})
	if err := os.WriteFile(path, b, 0o600); err != nil {
		t.Fatal(err)
	}
	again, err := loadConfig(dir)
	if err != nil || who(again) != who(first) {
		t.Fatalf("an old Hop made this Mac a stranger: %v", err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if again, err = loadConfig(dir); err != nil || who(again) != who(first) {
		t.Fatalf("losing config.json made this Mac a stranger: %v", err)
	}

	// The window and the background copy read and write at the same time.
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for range 60 {
				c, err := loadConfig(dir)
				if err == nil {
					err = c.save()
				}
				if err != nil || who(c) != who(first) {
					t.Errorf("identity changed: %v", err)
					return
				}
			}
		}()
	}
	wg.Wait()
}

func TestOlderSettingsAreKept(t *testing.T) {
	dir := t.TempDir()
	c, err := loadConfig(dir)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(c.whoPath()); err != nil { // as 2.1.1 leaves it
		t.Fatal(err)
	}
	if again, err := loadConfig(dir); err != nil || who(again) != who(c) {
		t.Fatalf("updating forgot the phones: %v", err)
	}
}
