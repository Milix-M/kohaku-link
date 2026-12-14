package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

type Round func(*http.Request) (*http.Response, error)

func (f Round) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func TestLocalBridge(t *testing.T) {
	key := "sk-key-for-local-testing"
	post := func(path, origin string, obj any, expect int) string {
		data, _ := json.Marshal(obj)
		r := httptest.NewRequest("POST", "http://"+addr+"/"+path, strings.NewReader(string(data)))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		listen(w, r)
		if w.Code != expect || strings.Contains(w.Body.String(), key) {
			t.Fatal(path, w.Code)
		}
		return w.Body.String()
	}
	post("register", "http://malicious.invalid", map[string]string{"key": key}, 403)
	id := post("register", origin, map[string]string{"key": key}, 200)
	if len(id) != 48 {
		t.Fatal("lease")
	}
	cfg := map[string]string{"id": id, "sdp": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111", "voice": "shimmer", "time": "2026-12-13T13:50"}
	post("refresh", origin, cfg, 204)
	post("connect", "null", cfg, 403)
	post("connect", origin, map[string]string{"id": id, "sdp": cfg["sdp"] + "\r\nm=video "}, 400)
	pace := "fast"
	client.Transport = Round(func(r *http.Request) (*http.Response, error) {
		if r.URL.String() != "https://api.openai.com/v1/realtime/calls" || r.Header.Get("Authorization") != "Bearer "+key || r.Method != "POST" {
			t.Fatal("request")
		}
		if r.FormValue("sdp") != cfg["sdp"] {
			t.Fatal("SDP")
		}
		var config map[string]any
		if json.Unmarshal([]byte(r.FormValue("session")), &config) != nil || config["model"] != "gpt-realtime-2.1-mini" || config["type"] != "realtime" || !strings.Contains(r.FormValue("session"), "shimmer") {
			t.Fatal("config")
		}
		if strings.Contains(config["instructions"].(string), "ナツ") != (cfg["facts"] != "") {
			t.Fatal("unexpected realtime memory scope")
		}
		if len(config["tools"].([]any)) != 1 {
			t.Fatal("tool enabled on legacy client")
		}
		turn := config["audio"].(map[string]any)["input"].(map[string]any)["turn_detection"].(map[string]any)
		if turn["interrupt_response"] != true || turn["create_response"] != true {
			t.Fatal("interrupt")
		}
		if pace == "fast" && turn["silence_duration_ms"] != float64(420) || pace == "natural" && turn["type"] != "semantic_vad" || pace == "relaxed" && turn["silence_duration_ms"] != float64(850) {
			t.Fatal(turn)
		}
		return &http.Response{StatusCode: 201, Body: io.NopCloser(strings.NewReader("v=0\r\nanswer"))}, nil
	})
	for _, pace = range []string{"fast", "natural", "relaxed"} {
		if pace == "natural" {
			cfg["facts"] = `{"profile":{"name":"ナツ"}}`
		} else {
			delete(cfg, "facts")
		}
		cfg["pace"] = pace
		if post("connect", origin, cfg, 200) != "v=0\r\nanswer" {
			t.Fatal("response")
		}
	}
	cfg["facts"] = "invalid"
	post("connect", origin, cfg, 400)
	cfg["facts"] = strings.Repeat(" ", 15001) + "{}"
	post("connect", origin, cfg, 400)
	delete(cfg, "facts")
	post("forget", origin, cfg, 204)
	post("connect", origin, cfg, 410)
}
func TestLocalText(t *testing.T) {
	old := client.Transport
	defer func() { client.Transport = old }()
	stub := func(path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", origin+path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		listen(w, r)
		return w
	}
	id := stub("/register", `{"key":"sk-local-test-key-98765"}`).Body.String()
	client.Transport = Round(func(r *http.Request) (*http.Response, error) {
		var conf map[string]any
		if json.Unmarshal([]byte(r.FormValue("session")), &conf) != nil {
			t.Fatal("json")
		}
		if len(conf["tools"].([]any)) != 2 || !strings.Contains(conf["instructions"].(string), "move_live2d") {
			t.Fatal("missing avatar tool")
		}
		if conf["output_modalities"].([]any)[0] != "text" || conf["audio"].(map[string]any)["output"] != nil || conf["audio"].(map[string]any)["input"] == nil {
			t.Fatal("unexpected audio")
		}
		return &http.Response{StatusCode: 201, Body: io.NopCloser(strings.NewReader("v=0\r\nanswer"))}, nil
	})
	for v := range styles {
		if stub("/connect", `{"avatar":true,"id":"`+id+`","sdp":"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111","voice":"`+v+`"}`).Code != 200 {
			t.Fatal(v)
		}
	}
	if stub("/iro/say", `{"voice":"bad","text":"test"}`).Code != 400 {
		t.Fatal("voice")
	}
}

func TestAvatarConfig(t *testing.T) {
	for _, local := range []bool{true, false} {
		c := map[string]any{"instructions": "base", "tools": []any{map[string]string{"name": "end_conversation"}}}
		addAvatar(c, local, 1)
		tools := c["tools"].([]any)
		if len(tools) != 2 || tools[0].(map[string]string)["name"] != "end_conversation" {
			t.Fatal("tools")
		}
		f := tools[1].(map[string]any)
		params := f["parameters"].(map[string]any)
		props := params["properties"].(map[string]any)
		if f["name"] != "move_live2d" || params["additionalProperties"] != false || len(props) != 3 || (props["reply"] != nil) != local || (props["silent"] != nil) == local {
			t.Fatal(f)
		}
		if len(props["gesture"].(map[string]any)["enum"].([]string)) != 9 || len(props["expression"].(map[string]any)["enum"].([]string)) != 6 {
			t.Fatal("pose choices")
		}
	}
}

func TestAvatarSequence(t *testing.T) {
	for _, local := range []bool{true, false} {
		c := map[string]any{"instructions": "base", "tools": []any{}}
		addAvatar(c, local, 2)
		params := c["tools"].([]any)[0].(map[string]any)["parameters"].(map[string]any)
		props := params["properties"].(map[string]any)
		for key, n := range map[string]int{"expression": 9, "gesture": 24, "next_gesture": 24} {
			values := props[key].(map[string]any)["enum"].([]string)
			seen := map[string]bool{}
			for _, v := range values {
				seen[v] = true
			}
			if len(seen) != n || len(values) != n {
				t.Fatal(key, values)
			}
		}
		for _, key := range params["required"].([]string) {
			if key == "next_gesture" {
				t.Fatal("sequences must be optional")
			}
		}
	}
}

func TestAssistant(t *testing.T) {
	old := client.Transport
	defer func() { client.Transport = old }()
	post := func(path string, obj any, code int) string {
		b, _ := json.Marshal(obj)
		req := httptest.NewRequest("POST", origin+path, strings.NewReader(string(b)))
		req.Header.Set("Origin", origin)
		req.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		listen(w, req)
		if w.Code != code {
			t.Fatal(path, w.Code, w.Body.String())
		}
		return w.Body.String()
	}
	key := "sk-local-mocked-ai-only"
	id := post("/register", map[string]string{"key": key}, 200)
	n := 0
	client.Transport = Round(func(r *http.Request) (*http.Response, error) {
		n++
		if r.Header.Get("Authorization") != "Bearer "+key || r.URL.Host != "api.openai.com" {
			t.Fatal("credential")
		}
		body := ""
		switch r.URL.Path {
		case "/v1/audio/transcriptions":
			f, _, err := r.FormFile("file")
			if err != nil {
				t.Fatal(err)
			}
			b, _ := io.ReadAll(f)
			f.Close()
			if len(b) != 800044 || string(b[:4]) != "RIFF" || string(b[8:12]) != "WAVE" || r.FormValue("language") != "ja" {
				t.Fatal("audio")
			}
			body = `{"text":"こんにちは"}`
		case "/v1/responses":
			var a map[string]any
			if json.NewDecoder(r.Body).Decode(&a) != nil || a["store"] != false || !strings.Contains(a["input"].(string), "紅茶") || a["text"] == nil {
				t.Fatal("memory")
			}
			schema := a["text"].(map[string]any)["format"].(map[string]any)["schema"].(map[string]any)
			props := schema["properties"].(map[string]any)
			if props["basis"] == nil || props["replaces"] == nil || props["topic"] == nil || props["quote"] == nil || len(props) != len(schema["required"].([]any)) || schema["additionalProperties"] != false {
				t.Fatal("incomplete memory schema")
			}
			// Responses returns formatting metadata at top-level text, unlike
			// the transcription API where text is the transcript itself.
			body = `{"object":"response","status":"completed","text":{"format":{"type":"json_schema","name":"kohaku_reply","strict":true}},"output":[{"type":"message","content":[{"type":"output_text","text":"{\"reply\":\"紅茶だね。\",\"action\":\"none\"}"}]}]}`
		default:
			t.Fatal("unexpected endpoint")
		}
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(body))}, nil
	})
	post("/transcribe", map[string]any{"id": id, "pcm": []byte{1, 2}}, 400)
	post("/ask", map[string]string{"id": "expired", "line": "test"}, 410)
	if post("/transcribe", map[string]any{"id": id, "pcm": make([]byte, 800000)}, 200) != "こんにちは" {
		t.Fatal("stt")
	}
	if !strings.Contains(post("/ask", map[string]any{"id": id, "line": "好きな飲み物は？", "facts": "紅茶", "learn": true}, 200), "紅茶だね") {
		t.Fatal("answer")
	}
	post("/forget", map[string]string{"id": id}, 204)
	post("/ask", map[string]string{"id": id, "line": "test"}, 410)
	if n != 2 {
		t.Fatal("unexpected API call")
	}
}

func TestCompanion(t *testing.T) {
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	old := client.Transport
	defer func() { client.Transport = old }()
	post := func(path string, obj any, code int) string {
		b, _ := json.Marshal(obj)
		r := httptest.NewRequest("POST", origin+path, strings.NewReader(string(b)))
		r.Header.Set("Origin", origin)
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		listen(w, r)
		if w.Code != code {
			t.Fatal(path, w.Code, w.Body.String())
		}
		return w.Body.String()
	}
	post("/journal", map[string]string{}, 404)
	id := post("/register", map[string]string{"key": "sk-local-mocked-ai-only"}, 200)
	client.Transport = Round(func(r *http.Request) (*http.Response, error) {
		b, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(b), "web_search") || r.URL.Path != "/v1/responses" {
			t.Fatal("search request")
		}
		s := `{"output":[{"content":[{"type":"output_text","text":"結果","annotations":[{"type":"url_citation","url":"https://example.org","title":"出典"},{"type":"url_citation","url":"javascript:alert(1)"}]}]}]}`
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(s))}, nil
	})
	post("/ask", map[string]any{"id": id, "line": "これなに", "picture": []byte("invalid")}, 400)
	out := post("/explore", map[string]string{"id": id, "line": "週末の催し"}, 200)
	if !strings.Contains(out, "https://example.org") || strings.Contains(out, "javascript:") {
		t.Fatal("sources")
	}
	post("/forget", map[string]string{"id": id}, 204)
}

func TestAssistantFailures(t *testing.T) {
	old := client.Transport
	defer func() { client.Transport = old }()
	for _, tc := range []struct {
		path   string
		status int
		body   string
		code   int
		label  string
	}{
		{"/ask", 200, `{"text":{"format":{"type":"json_schema"}},"output":[{"content":[{"type":"output_text","text":"bad JSON"}]}]}`, 502, "answer"},
		{"/ask", 200, `{"status":"incomplete","output":[]}`, 422, "incomplete"},
		{"/ask", 200, `{"output":[{"content":[{"type":"refusal","refusal":"private"}]}]}`, 422, "refusal"},
		{"/ask", 200, `<broken>`, 502, "invalid"},
		{"/transcribe", 200, `{"text":""}`, 422, "empty"},
		{"/transcribe", 200, `{"text":{}}`, 502, "invalid"},
		{"/ask", 403, "private", 403, "upstream"},
		{"/ask", 404, "private", 404, "upstream"},
		{"/ask", 429, "private", 429, "upstream"},
		{"/ask", 500, "private", 502, "upstream"},
		{"/ask", 0, "", 504, "timeout"},
	} {
		client.Transport = Round(func(r *http.Request) (*http.Response, error) {
			if tc.status == 0 {
				return nil, context.DeadlineExceeded
			}
			return &http.Response{StatusCode: tc.status, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})
		req := httptest.NewRequest("POST", origin+tc.path, nil)
		w := httptest.NewRecorder()
		oneTurn(w, req, "test", make([]byte, 10000), "test", "", "", false, nil)
		if w.Code != tc.code || w.Header().Get("X-Kohaku-Error") != tc.label || strings.TrimSpace(w.Body.String()) != tc.label {
			t.Errorf("%s %d: got %d %q, want %d %q", tc.path, tc.status, w.Code, w.Body.String(), tc.code, tc.label)
		}
	}
}
