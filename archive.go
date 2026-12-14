package main

// Keep only one version of each sealed journal. The server never receives
// the recovery key. Revision checks prevent stale clients from replacing a
// newer copy, including after an interrupted upload.
import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sync"
)

const archiveLimit = 3 << 20

var archiveMu sync.Mutex

func archiveDir() (string, error) {
	dir, err := os.UserConfigDir()
	return filepath.Join(dir, "kohaku-link", "memory-v2"), err
}
func archiveRequest(w http.ResponseWriter, r *http.Request) {
	dir, err := archiveDir()
	if err != nil {
		http.Error(w, "storage", 507)
		return
	}
	archiveAt(w, r, dir)
}
func archiveAt(w http.ResponseWriter, r *http.Request, dir string) {
	w.Header().Set("Cache-Control", "no-store")
	if r.Method != "POST" || r.Header.Get("Origin") != origin || r.Header.Get("Content-Type") != "application/json" || r.URL.RawQuery != "" {
		http.Error(w, "denied", 403)
		return
	}
	var a struct{ Op, Token, Revision, Sealed string }
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, archiveLimit))
	dec.DisallowUnknownFields()
	if dec.Decode(&a) != nil || dec.Decode(&struct{}{}) != io.EOF || len(a.Token) != 64 {
		http.Error(w, "input", 400)
		return
	}
	token, err := hex.DecodeString(a.Token)
	if err != nil {
		http.Error(w, "invalid token", 400)
		return
	}
	var blob []byte
	switch a.Op {
	case "get", "remove":
		if a.Sealed != "" {
			http.Error(w, "input", 400)
			return
		}
	case "put":
		blob, err = base64.StdEncoding.DecodeString(a.Sealed)
		if err != nil || len(blob) < 30 || len(blob) > 2<<20 {
			http.Error(w, "invalid data", 400)
			return
		}
	default:
		http.Error(w, "operation", 400)
		return
	}
	digest := func(b []byte) string { sum := sha256.Sum256(b); return hex.EncodeToString(sum[:]) }
	file := filepath.Join(dir, digest(token)+".bin")
	archiveMu.Lock()
	defer archiveMu.Unlock()
	fail := func() { http.Error(w, "storage", 507) }
	if err := os.MkdirAll(dir, 0700); err != nil {
		fail()
		return
	}
	st, err := os.Lstat(file)
	exists := err == nil
	if exists && (!st.Mode().IsRegular() || st.Size() > 2<<20) || !exists && !errors.Is(err, os.ErrNotExist) {
		fail()
		return
	}
	var revision string
	var old []byte
	if exists {
		old, err = os.ReadFile(file)
		if err != nil {
			fail()
			return
		}
		revision = digest(old)
	}
	w.Header().Set("Content-Type", "application/json")
	if a.Op == "get" {
		if !exists {
			http.Error(w, "not found", 404)
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"revision": revision, "sealed": old})
		return
	}
	if revision != a.Revision {
		http.Error(w, "conflict", 409)
		return
	}
	if a.Op == "remove" {
		if !exists {
			http.Error(w, "not found", 404)
			return
		}
		if os.Remove(file) != nil {
			fail()
			return
		}
		io.WriteString(w, "{}")
		return
	}
	files, err := os.ReadDir(dir)
	if err != nil {
		fail()
		return
	}
	if !exists && len(files) >= 32 {
		fail()
		return
	}
	tmp, err := os.CreateTemp(dir, ".writing-")
	if err != nil {
		fail()
		return
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(blob)
	if err == nil {
		err = tmp.Sync()
	}
	if closeErr := tmp.Close(); err != nil || closeErr != nil || os.Rename(tmp.Name(), file) != nil {
		fail()
		return
	}
	json.NewEncoder(w).Encode(map[string]string{"revision": digest(blob)})
}
