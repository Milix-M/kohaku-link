package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/json"
	"io"
	"math/big"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const portLink = "18759"

type pairing struct {
	ip      string
	code    string
	calls   bool
	server  *http.Server
	seen    atomic.Int64
	stopped atomic.Bool
	mu      sync.Mutex
	device  string
	slots   chan struct{}
}

var hostMutex sync.Mutex
var sharing *pairing

func networks() []string {
	list := []string{}
	// Resolve the preferred outbound interface without sending a datagram.
	if conn, e := net.Dial("udp4", "192.168.1.1:9"); e == nil {
		if ip := conn.LocalAddr().(*net.UDPAddr).IP; ip.IsPrivate() {
			list = append(list, ip.String())
		}
		conn.Close()
	}
	all, _ := net.InterfaceAddrs()
	for _, a := range all {
		if ip, ok := a.(*net.IPNet); ok && ip.IP.To4() != nil && ip.IP.IsPrivate() {
			if len(list) == 0 || ip.IP.String() != list[0] {
				list = append(list, ip.IP.String())
			}
		}
	}
	return list
}
func linkMac(code string, msg []byte) string {
	h := hmac.New(sha256.New, []byte(code))
	h.Write(msg)
	return hex.EncodeToString(h.Sum(nil))
}
func startLink(ip string, calls bool) (*pairing, error) {
	var buf [16]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return nil, err
	}
	for i, b := range buf {
		buf[i] = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"[b&31]
	}
	p := &pairing{ip: ip, calls: calls, code: string(buf[:]), slots: make(chan struct{}, 6)}
	k, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		return nil, e
	}
	der, e := x509.MarshalPKIXPublicKey(&k.PublicKey)
	if e != nil {
		return nil, e
	}
	now := time.Now()
	cert := x509.Certificate{SerialNumber: big.NewInt(now.UnixNano()), Subject: pkix.Name{CommonName: linkMac(p.code, der)}, NotBefore: now.Add(-24 * time.Hour), NotAfter: now.Add(365 * 24 * time.Hour), KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, IPAddresses: []net.IP{net.ParseIP(ip)}}
	raw, e := x509.CreateCertificate(rand.Reader, &cert, &cert, &k.PublicKey, k)
	if e != nil {
		return nil, e
	}
	sock, e := net.Listen("tcp4", net.JoinHostPort(ip, portLink))
	if e != nil {
		return nil, e
	}
	s := &http.Server{Handler: http.HandlerFunc(p.serve), MaxHeaderBytes: 8192, ReadHeaderTimeout: 6 * time.Second, ReadTimeout: 12 * time.Second, WriteTimeout: 115 * time.Second, IdleTimeout: 35 * time.Second}
	p.server = s
	go s.Serve(tls.NewListener(sock, &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{{Certificate: [][]byte{raw}, PrivateKey: k}}}))
	return p, nil
}
func (p *pairing) close() { p.stopped.Store(true); p.server.Close() }
func (p *pairing) serve(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	remote, _, _ := net.SplitHostPort(r.RemoteAddr)
	peer := net.ParseIP(remote)
	id := r.Header.Get("X-Kohaku-Device")
	if p.stopped.Load() || r.Host != net.JoinHostPort(p.ip, portLink) || (!peer.IsPrivate() && !peer.IsLoopback()) || r.Method != "POST" || r.URL.RawQuery != "" || r.Header.Get("Origin") != "" || len(id) != 32 || !hmac.Equal([]byte(r.Header.Get("Authorization")), []byte("Bearer "+linkMac(p.code, []byte("device:"+id)))) {
		http.Error(w, "denied", 403)
		return
	}
	p.mu.Lock()
	if p.device == "" && r.URL.Path == "/hello" {
		p.device = id
	}
	ok := p.device == id
	p.mu.Unlock()
	if !ok {
		http.Error(w, "already paired", 409)
		return
	}
	select {
	case p.slots <- struct{}{}:
		defer func() { <-p.slots }()
	default:
		http.Error(w, "busy", 429)
		return
	}
	p.seen.Store(time.Now().Unix())
	path := r.URL.Path
	if path == "/hello" {
		json.NewEncoder(w).Encode(map[string]any{"calls": p.calls, "version": 1})
		return
	}
	if path == "/key/status" {
		if p.calls && keyStatus() == "saved" {
			io.WriteString(w, "saved")
		} else {
			io.WriteString(w, "empty")
		}
		return
	}
	b, e := io.ReadAll(io.LimitReader(r.Body, voiceLimit(path)+1))
	if e != nil || int64(len(b)) > voiceLimit(path) {
		http.Error(w, "size", 400)
		return
	}
	dispatchLink(w, r, b, p.calls)
}
func dispatchLink(w http.ResponseWriter, r *http.Request, b []byte, calls bool) {
	path := r.URL.Path
	// Do not proxy the desktop API wholesale. Override any fields that control the key or a download.
	switch path {
	case "/iro/state":
		b = []byte("{}")
	case "/iro/say", "/archive":
	case "/register":
		b = []byte(`{"saved":true}`)
	case "/refresh", "/forget", "/connect", "/ask", "/explore", "/transcribe":
	default:
		http.NotFound(w, r)
		return
	}
	r.Header = make(http.Header)
	r.Header.Set("Origin", origin)
	r.Header.Set("Content-Type", "application/json")
	r.Body = io.NopCloser(bytes.NewReader(b))
	r.ContentLength = int64(len(b))
	if path == "/archive" {
		archiveRequest(w, r)
		return
	}
	if strings.HasPrefix(path, "/iro/") {
		iroRequest(w, r)
		return
	}
	if !calls {
		http.Error(w, "calls disabled", 403)
		return
	}
	voiceRequest(w, r)
}
func manageLink(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Origin") != origin || r.Header.Get("Content-Type") != "application/json" {
		http.Error(w, "local only", 403)
		return
	}
	var body struct {
		Action, IP string
		Calls      bool
	}
	if json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body) != nil {
		http.Error(w, "request", 400)
		return
	}
	hostMutex.Lock()
	defer hostMutex.Unlock()
	nets := networks()
	switch body.Action {
	case "stop":
		if sharing != nil {
			sharing.close()
			sharing = nil
		}
	case "start":
		// The OS also checks that the requested address is assigned to this PC at bind.
		ip := net.ParseIP(body.IP)
		valid := ip != nil && ip.To4() != nil && ip.IsPrivate() && ip.String() == body.IP
		if !valid || sharing != nil {
			http.Error(w, "interface", 409)
			return
		}
		if body.Calls && keyStatus() != "saved" {
			http.Error(w, "key", 412)
			return
		}
		var err error
		sharing, err = startLink(body.IP, body.Calls)
		if err != nil {
			http.Error(w, "cannot bind "+strconv.Itoa(18759), 503)
			return
		}
	case "status":
	default:
		http.Error(w, "request", 400)
		return
	}
	out := map[string]any{"networks": nets, "on": sharing != nil, "saved": keyStatus() == "saved"}
	if p := sharing; p != nil {
		out["ip"] = p.ip
		out["calls"] = p.calls
		last := p.seen.Load()
		if last == 0 {
			out["code"] = p.code
		}
		out["connected"] = time.Now().Unix()-last <= 16
		out["paired"] = last != 0
	}
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(out)
}
