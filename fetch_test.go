package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestTransfer(t *testing.T) {
	d := t.TempDir()
	path := filepath.Join(d, "test")
	source := os.Getenv("KOH_TEST_MODEL")
	if source == "" {
		t.Skip("Set KOH_TEST_MODEL to a local v5-MF.gguf")
	}
	f, e := os.Open(source)
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	partial, _ := os.Create(path + ".part")
	io.CopyN(partial, f, modelSize-500000)
	partial.Close()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Range") == "" {
			t.Error("missing range")
		}
		http.ServeFile(w, r, source)
	}))
	defer server.Close()
	if download(server.URL, path, modelSize) != nil {
		t.Fatal("resume")
	}
	os.Remove(path)
	bad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "bad") }))
	defer bad.Close()
	if download(bad.URL, path, 3) == nil {
		t.Fatal("checksum")
	}
}
