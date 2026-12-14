//go:build linux && headless

package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestProvisionWAN(t *testing.T) {
	for _, bad := range []string{"https://example.com:0", "https://example.com:99999", "http://example.org", "https://user@example.org", "https://example.org#x", "https://example.org/api", "https://example.org?x", "https://127.0.0.1", "https://localhost"} {
		if _, err := wanHost(bad); err == nil {
			t.Fatal(bad)
		}
	}
	for _, h := range []string{"kohaku.example.org", "kohaku.example.org:8443"} {
		if host, err := wanHost("https://" + h + "/"); err != nil || host != h {
			t.Fatal(h)
		}
	}
	file := t.TempDir() + "/token"
	if _, err := wanToken(file, false); err == nil {
		t.Fatal("missing token")
	}
	v, err := wanToken(file, true)
	if err != nil || len(v) != 43 {
		t.Fatal("generation")
	}
	if other, err := wanToken(file, true); err != nil || v != other {
		t.Fatal("restart")
	}
	os.Chmod(file, 0644)
	if _, err := wanToken(file, false); err == nil {
		t.Fatal("permissions")
	}
}

type mockAI func(*http.Request) (*http.Response, error)

func (m mockAI) RoundTrip(r *http.Request) (*http.Response, error) { return m(r) }
func TestPublicAPI(t *testing.T) {
	token := strings.Repeat("A", 43)
	const host = "kohaku.example.net"
	api := newWAN(host, token, false)
	check := func(method, path, body string, want int, modify ...func(*http.Request)) string {
		r := httptest.NewRequest(method, "http://"+host+path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		r.RemoteAddr = "127.0.0.1:5566"
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-Forwarded-Proto", "https")
		for _, f := range modify {
			f(r)
		}
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != want || strings.Contains(w.Body.String(), token) || (apiSecret != "" && strings.Contains(w.Body.String(), apiSecret)) {
			t.Fatalf("%s %s %d", method, path, w.Code)
		}
		return w.Body.String()
	}
	check("GET", "/v1/status", "", 200)
	check("GET", "/v1/status", "", 401, func(r *http.Request) { r.Header.Del("Authorization") })
	check("GET", "/v1/status", "", 403, func(r *http.Request) { r.Header.Del("X-Forwarded-Proto") })
	check("GET", "/v1/status", "", 403, func(r *http.Request) { r.Host = "other.net" })
	check("GET", "/v1/status", "", 403, func(r *http.Request) { r.Header.Set("Origin", "https://web.example") })
	check("GET", "/v1/status", "", 403, func(r *http.Request) { r.RemoteAddr = "192.0.2.4:443" })
	check("GET", "/v1/status?query=1", "", 403)
	check("POST", "/key/save", "{}", 404)
	check("POST", "/v1/key/delete", "{}", 404)
	check("POST", "/v1/realtime/sessions", "{}", 403)
	check("GET", "/v1/audio/speech", "", 405)
	check("POST", "/v1/audio/speech", strings.Repeat("x", 4097), 413)
	check("POST", "/v1/audio/speech", "{", 400)
	check("POST", "/v1/audio/speech", "{}", 415, func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") })
	check("POST", "/v1/assistant/ask", "{}", 403)
	check("POST", "/v1/assistant/transcribe", "{}", 403)
	check("POST", "/v1/assistant/explore", "{}", 403)
	check("POST", "/v1/assistant/journal", "{}", 404)
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	sealed := strings.Repeat("c", 80)
	put := `{"op":"put","token":"` + strings.Repeat("b", 64) + `","sealed":"` + sealed + `"}`
	get := `{"op":"get","token":"` + strings.Repeat("b", 64) + `"}`
	check("POST", "/v1/memory/archive", put, 401, func(r *http.Request) { r.Header.Del("Authorization") })
	check("POST", "/v1/memory/archive", put, 200)
	check("POST", "/v1/memory/archive", put, 409)
	if !strings.Contains(check("POST", "/v1/memory/archive", get, 200), sealed) {
		t.Fatal("WAN archive")
	}
	api.calls = true
	check("POST", "/v1/assistant/explore", "{}", 410)
	check("POST", "/v1/assistant/ask", "{}", 410)
	check("POST", "/v1/assistant/transcribe", "{}", 410)
	check("POST", "/v1/assistant/transcribe", strings.Repeat("x", 1100001), 413)
	old := client.Transport
	apiSecret = "sk-dummy-for-unit-tests"
	defer func() { client.Transport = old; apiSecret = "" }()
	client.Transport = mockAI(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Authorization") != "Bearer "+apiSecret || r.URL.String() != "https://api.openai.com/v1/realtime/calls" {
			t.Fatal("credential")
		}
		if !strings.Contains(r.FormValue("session"), "move_live2d") || !strings.Contains(r.FormValue("session"), "next_gesture") {
			t.Fatal("avatar tool was lost over WAN")
		}
		return &http.Response{StatusCode: 201, Body: io.NopCloser(strings.NewReader("v=0\r\nanswer"))}, nil
	})
	id := check("POST", "/v1/realtime/sessions", "{\"key\":\"override\",\"keep\":true}", 200)
	if len(id) != 48 {
		t.Fatal("lease")
	}
	body := "{\"avatar\":true,\"avatarVersion\":2,\"id\":\"" + id + "\",\"sdp\":\"v=0\\r\\nm=audio 9 UDP/TLS/RTP/SAVPF 111\",\"voice\":\"IroA\"}"
	check("POST", "/v1/realtime/refresh", body, 204)
	// The explore request above used one of the six shared slots.
	for i := 0; i < 5; i++ {
		check("POST", "/v1/realtime/calls", body, 200)
	}
	check("POST", "/v1/realtime/calls", body, 429)
	check("POST", "/v1/realtime/close", body, 204)
	check("POST", "/v1/realtime/refresh", body, 410)
}
