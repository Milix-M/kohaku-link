package main

import (
	"bytes"
	"compress/gzip"

	_ "embed"

	"fmt"
	"io"
	"net"
	"net/http"

	"sync/atomic"
	"time"
)

const addr = "127.0.0.1:18758"
const origin = "http://" + addr

//go:embed engine.zip
var engine []byte

const engineFolder = "Smooth-v1"

//go:embed talk.gz
var page []byte

var clients atomic.Int64
var last atomic.Int64

func mark() { last.Store(time.Now().Unix()) }
func listen(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "frame-ancestors 'none'; object-src 'none'; base-uri 'none'")
	if r.Host != addr || r.Header.Get("Sec-Fetch-Site") == "cross-site" {
		http.Error(w, "local only", 403)
		return
	}
	switch {
	case r.Method == "POST" && r.URL.Path == "/archive":
		archiveRequest(w, r)
		return
	case r.Method == "POST" && r.URL.Path == "/link":
		manageLink(w, r)
		return
	case r.Method == "POST" && (r.URL.Path == "/iro/state" || r.URL.Path == "/iro/say"):
		iroRequest(w, r)
		return
	case r.Method == "POST" && (r.URL.Path == "/key/status" || r.URL.Path == "/key/delete" || r.URL.Path == "/key/save" || r.URL.Path == "/register" || r.URL.Path == "/explore" || r.URL.Path == "/ask" || r.URL.Path == "/transcribe" || r.URL.Path == "/connect" || r.URL.Path == "/forget" || r.URL.Path == "/refresh"):
		voiceRequest(w, r)
		return
	case r.Method == "GET" && r.URL.Path == "/":
		mark()
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		gz, e := gzip.NewReader(bytes.NewReader(page))
		if e != nil {
			http.Error(w, "app error", 500)
			return
		}
		defer gz.Close()
		io.Copy(w, gz)
	case r.Method == "GET" && r.URL.Path == "/alive":
		f, ok := w.(http.Flusher)
		if !ok {
			return
		}
		clients.Add(1)
		defer func() { mark(); clients.Add(-1) }()
		w.Header().Set("Content-Type", "text/event-stream")
		timer := time.NewTicker(20 * time.Second)
		defer timer.Stop()
		for {
			if _, e := io.WriteString(w, ": kohaku\n\n"); e != nil {
				return
			}
			f.Flush()
			select {
			case <-r.Context().Done():
				return
			case <-timer.C:
			}
		}
	default:
		http.NotFound(w, r)
	}
}

func run() error {
	l, e := net.Listen("tcp4", addr)
	if e != nil {
		conn, err := net.DialTimeout("tcp4", addr, 2*time.Second)
		if err == nil {
			defer conn.Close()
			conn.SetDeadline(time.Now().Add(2 * time.Second))
			fmt.Fprintf(conn, "GET / HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", addr)
			buf, _ := io.ReadAll(io.LimitReader(conn, 2048))
			if bytes.Contains(buf, []byte("こはく | Irodori Link 2.0.0")) {
				return launch(origin)
			}
		}
		return fmt.Errorf("以前のこはくを閉じて約1分待ってから、再度起動してください。（ポート18758）")
	}
	defer l.Close()
	mark()
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { listen(w, r) }), ReadHeaderTimeout: 4 * time.Second, IdleTimeout: 40 * time.Second, MaxHeaderBytes: 16 << 10}
	go server.Serve(l)
	if err := launch(origin); err != nil {
		server.Close()
		return err
	}
	for range time.Tick(5 * time.Second) {
		if clients.Load() == 0 && time.Now().Unix()-last.Load() > 60 {
			break
		}
	}
	return server.Close()
}
