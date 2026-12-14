package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSealedArchive(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "memory-v2")
	token := strings.Repeat("ab", 32)
	encoded := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte("sealed"), 100))
	body := func(op, rev, blob string) string {
		b, _ := json.Marshal(map[string]string{"token": token, "revision": rev, "op": op, "sealed": blob})
		return string(b)
	}
	req := func(from, body string, want int) map[string]string {
		r := httptest.NewRequest("POST", "/archive", strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", from)
		w := httptest.NewRecorder()
		archiveAt(w, r, dir)
		if w.Code != want || w.Header().Get("Cache-Control") != "no-store" || strings.Contains(w.Body.String(), token) {
			t.Fatalf("archive response %d, wanted %d", w.Code, want)
		}
		var result map[string]string
		if want == 200 && json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatal("invalid response")
		}
		return result
	}
	create := body("put", "", encoded)
	req("", create, 403)
	req("https://example.invalid", create, 403)
	req(origin, create+"{}", 400)
	req(origin, strings.Replace(create, token, strings.Repeat("/", 64), 1), 400)
	req(origin, body("get", "", ""), 404)
	req(origin, body("put", "", "invalid"), 400)
	req(origin, body("put", "", base64.StdEncoding.EncodeToString(make([]byte, (2<<20)+1))), 400)
	req(origin, body("put", "", strings.Repeat("a", archiveLimit)), 400)
	rev := req(origin, create, 200)["revision"]
	if len(rev) != 64 {
		t.Fatal("no revision")
	}
	files, err := os.ReadDir(dir)
	if err != nil || len(files) != 1 || strings.Contains(files[0].Name(), token) {
		t.Fatal("file")
	}
	info, err := files[0].Info()
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatal("not private")
	}
	req(origin, create, 409)
	data := req(origin, body("get", "", ""), 200)
	if data["sealed"] != encoded || data["revision"] != rev {
		t.Fatal("round trip")
	}
	newBlob := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte("updated"), 100))
	next := req(origin, body("put", rev, newBlob), 200)["revision"]
	if next == rev {
		t.Fatal("stale revision")
	}
	req(origin, body("put", rev, encoded), 409)
	req(origin, body("remove", rev, ""), 409)
	if req(origin, body("get", "", ""), 200)["sealed"] != newBlob {
		t.Fatal("lost update")
	}
	req(origin, body("remove", next, ""), 200)
	req(origin, body("get", "", ""), 404)
}
