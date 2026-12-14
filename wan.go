//go:build linux && headless

package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/skip2/go-qrcode"
)

const wanListen = "127.0.0.1:18760"

var dnsName = regexp.MustCompile(`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$`)

func wanHost(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.User != nil || len(u.Hostname()) > 253 || !dnsName.MatchString(u.Hostname()) || (raw != "https://"+u.Host && raw != "https://"+u.Host+"/") || strings.HasSuffix(u.Host, ":") {
		return "", errors.New("--wan は https://kohaku.example.com の形式で指定してください")
	}
	if port := u.Port(); port != "" {
		if _, err := net.LookupPort("tcp", port); err != nil || port[0] == '0' {
			return "", errors.New("ポート番号を確認してください")
		}
		if port == "443" {
			return u.Hostname(), nil
		}
	}
	return u.Host, nil
}

func wanToken(path string, create bool) (string, error) {
	if path == "" {
		dir, err := os.UserConfigDir()
		if err != nil {
			return "", err
		}
		path = filepath.Join(dir, "kohaku-link", "wan.token")
	}
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) && create {
		if err = os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			return "", err
		}
		var secret [32]byte
		if _, err = rand.Read(secret[:]); err != nil {
			return "", err
		}
		f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return "", err
		}
		_, err = fmt.Fprintln(f, base64.RawURLEncoding.EncodeToString(secret[:]))
		closeErr := f.Close()
		if err != nil {
			return "", err
		}
		if closeErr != nil {
			return "", closeErr
		}
		fmt.Println("接続トークンを新規作成しました", path)
	}
	fi, err := os.Lstat(path)
	if err != nil {
		return "", err
	}
	if !fi.Mode().IsRegular() || fi.Mode().Perm()&0077 != 0 || fi.Size() > 45 {
		return "", errors.New("WAN トークンは所有者だけが読める通常ファイルにしてください（600 または 400）")
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	token := strings.TrimSpace(string(b))
	raw, err := base64.RawURLEncoding.Strict().DecodeString(token)
	if err != nil || len(raw) != 32 || len(token) != 43 {
		return "", errors.New("WAN トークンの形式が違います。OpenAI API キーとは別のファイルを指定してください")
	}
	return token, nil
}

func printWAN(host, token string) error {
	st, err := os.Stdout.Stat()
	if err != nil || st.Mode()&os.ModeCharDevice == 0 {
		return errors.New("--show-pair は対話端末で実行してください")
	}
	q, err := qrcode.New("KOH2|https://"+host+"|"+token, qrcode.Medium)
	if err != nil {
		return err
	}
	fmt.Printf("URL  https://%s\nTOKEN  %s\n", host, token)
	for _, line := range strings.Split(strings.TrimSuffix(q.ToSmallString(false), "\n"), "\n") {
		fmt.Printf("\033[97;40m%s\033[0m\n", line)
	}
	return nil
}

type wanAPI struct {
	host               string
	digest             [32]byte
	calls              bool
	slots              chan struct{}
	mu                 sync.Mutex
	reset              time.Time
	requests, connects int
}

func newWAN(host, token string, calls bool) *wanAPI {
	return &wanAPI{host: host, digest: sha256.Sum256([]byte("Bearer " + token)), calls: calls, slots: make(chan struct{}, 6)}
}
func (a *wanAPI) permit(costly bool) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := time.Now()
	if !now.Before(a.reset) {
		a.reset = now.Add(time.Minute)
		a.requests = 0
		a.connects = 0
	}
	if a.requests >= 180 || (costly && a.connects >= 6) {
		return false
	}
	a.requests++
	if costly {
		a.connects++
	}
	return true
}

var routes = map[string]string{
	"/v1/assistant/explore": "/explore",
	"/v1/memory/archive":    "/archive",
	"/v1/assistant/ask":     "/ask", "/v1/assistant/transcribe": "/transcribe",
	"/v1/status": "/hello", "/v1/audio/status": "/iro/state", "/v1/realtime/status": "/key/status",
	"/v1/audio/speech": "/iro/say", "/v1/realtime/sessions": "/register",
	"/v1/realtime/calls": "/connect", "/v1/realtime/refresh": "/refresh", "/v1/realtime/close": "/forget",
}

func (a *wanAPI) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	remote, _, _ := net.SplitHostPort(r.RemoteAddr)
	if remote != "127.0.0.1" || r.Host != a.host || r.Header.Get("X-Forwarded-Proto") != "https" || r.Header.Get("Origin") != "" || r.URL.RawQuery != "" || r.URL.ForceQuery || r.URL.RawPath != "" {
		http.Error(w, "denied", 403)
		return
	}
	hash := sha256.Sum256([]byte(r.Header.Get("Authorization")))
	if len(r.Header.Values("Authorization")) != 1 || !hmac.Equal(hash[:], a.digest[:]) {
		w.Header().Set("WWW-Authenticate", `Bearer realm="kohaku"`)
		http.Error(w, "unauthorized", 401)
		return
	}
	path, ok := routes[r.URL.Path]
	if !ok {
		http.NotFound(w, r)
		return
	}
	method := "POST"
	if strings.HasSuffix(r.URL.Path, "/status") {
		method = "GET"
	}
	if r.Method != method {
		w.Header().Set("Allow", method)
		http.Error(w, "method", 405)
		return
	}
	if method == "POST" && r.Header.Get("Content-Type") != "application/json" {
		http.Error(w, "json required", 415)
		return
	}
	if !a.calls && (path == "/explore" || path == "/transcribe" || path == "/ask" || path == "/register" || path == "/connect" || path == "/refresh" || path == "/forget") {
		http.Error(w, "calls disabled", 403)
		return
	}
	if !a.permit(path == "/connect" || path == "/explore") {
		w.Header().Set("Retry-After", "60")
		http.Error(w, "slow down", 429)
		return
	}
	select {
	case a.slots <- struct{}{}:
		defer func() { <-a.slots }()
	default:
		http.Error(w, "busy", 429)
		return
	}
	switch path {
	case "/hello":
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{"calls": a.calls, "version": 1, "transport": "https"})
		return
	case "/key/status":
		if a.calls {
			io.WriteString(w, "saved")
		} else {
			io.WriteString(w, "empty")
		}
		return
	}
	limit := int64(4096)
	if path == "/archive" || path == "/explore" || path == "/connect" || path == "/ask" || path == "/transcribe" {
		limit = voiceLimit(path)
	}
	b, err := io.ReadAll(io.LimitReader(r.Body, limit+1))
	if err != nil || int64(len(b)) > limit {
		http.Error(w, "size", 413)
		return
	}
	if method == "POST" && !json.Valid(b) {
		http.Error(w, "json", 400)
		return
	}
	r.URL.Path = path
	dispatchLink(w, r, b, a.calls)
}
func serveWAN(host, token string, calls bool) error {
	ln, err := net.Listen("tcp4", wanListen)
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: newWAN(host, token, calls), MaxHeaderBytes: 8192, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 12 * time.Second, WriteTimeout: 115 * time.Second, IdleTimeout: 45 * time.Second}
	fmt.Printf("WAN API  https://%s/v1/status  %s  calls=%t\n", host, wanListen, calls)
	fmt.Printf("接続情報は別の端末で同じユーザーとして --wan https://%s --show-pair を指定して表示できます。\n", host)
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, os.Interrupt)
	defer signal.Stop(stop)
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ln) }()
	select {
	case err := <-done:
		return err
	case <-stop:
		return srv.Close()
	}
}
