package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

var engineModel string

// Respect CPU quotas in containers. Leave one logical processor for the UI and audio on larger systems.
var workerThreads = func() int {
	n := min(runtime.NumCPU(), runtime.GOMAXPROCS(0))
	if n > 4 {
		n--
	}
	return min(n, 8)
}()

const modelSize = 1647491296
const modelHash = "4f490910588f6ca63165a397c822f7435d438830bbcbb68b36682c96b163d507"
const modelURL = "https://huggingface.co/sakasegawa/Irodori-TTS-v5-Small-MF-GGUF/resolve/main/Irodori-TTS-1.3B-MF-v5-Q8_0.gguf"

var styles = map[string]string{
	"IroA": "大好きな人を笑顔で迎えるように、嬉しそうに、語尾を弾ませて話す。",
	"IroB": "親しげに甘えるように、優しく微笑みながら話す。自然な会話のテンポで。",
	"IroC": "元気いっぱい、無邪気で人懐っこく、感情表現豊かに話す。",
}

type report struct{ State, Message string }

var status = report{"new", "確認中"}
var stateLock, speechLock sync.Mutex

func setState(s, m string) { stateLock.Lock(); status = report{s, m}; stateLock.Unlock() }
func getState(begin bool) report {
	stateLock.Lock()
	defer stateLock.Unlock()
	if status.State == "new" || (begin && (status.State == "missing" || status.State == "error")) {
		status = report{"busy", "音声を確認中"}
		go install(begin)
	}
	return status
}
func verified(file string) bool {
	f, e := os.Open(file)
	if e != nil {
		return false
	}
	defer f.Close()
	info, e := f.Stat()
	if e != nil || info.Size() != modelSize {
		return false
	}
	h := sha256.New()
	_, e = io.Copy(h, f)
	return e == nil && fmt.Sprintf("%x", h.Sum(nil)) == modelHash
}
func unpack(folder string) error {
	archive, e := zip.NewReader(bytes.NewReader(engine), int64(len(engine)))
	if e != nil {
		return e
	}
	for _, entry := range archive.File {
		if !filepath.IsLocal(entry.Name) {
			return errors.New("bad path")
		}
		path := filepath.Join(folder, entry.Name)
		in, e := entry.Open()
		if e != nil {
			return e
		}
		data, e := io.ReadAll(in)
		in.Close()
		if e != nil {
			return e
		}
		if prior, e := os.ReadFile(path); e == nil && bytes.Equal(data, prior) {
			continue
		}
		tmp, e := os.CreateTemp(folder, "engine-")
		if e != nil {
			return e
		}
		_, e = tmp.Write(data)
		closed := tmp.Close()
		if e != nil || closed != nil || os.Rename(tmp.Name(), path) != nil {
			os.Remove(tmp.Name())
			return errors.New("engine install")
		}
	}
	return nil
}
func download(url, path string, size int64) error {
	part := path + ".part"
	offset := int64(0)
	if info, e := os.Stat(part); e == nil && info.Size() <= size {
		offset = info.Size()
	}
	c := &http.Client{Transport: &http.Transport{Proxy: http.ProxyFromEnvironment, ResponseHeaderTimeout: 60 * time.Second}, Timeout: 2 * time.Hour}
	for offset < size {
		setState("busy", fmt.Sprintf("音声モデルを取得中 %d%%", 100*offset/size))
		req, e := http.NewRequest("GET", url, nil)
		if e != nil {
			return e
		}
		req.Header.Set("Accept-Encoding", "identity")
		if offset > 0 {
			req.Header.Set("Range", fmt.Sprintf("bytes=%d-", offset))
		}
		resp, e := c.Do(req)
		if e != nil {
			return e
		}
		if resp.StatusCode == 200 {
			offset = 0
		} else if resp.StatusCode != 206 || !strings.HasPrefix(resp.Header.Get("Content-Range"), fmt.Sprintf("bytes %d-", offset)) {
			resp.Body.Close()
			return errors.New("download")
		}
		flags := os.O_WRONLY | os.O_CREATE
		if offset == 0 {
			flags |= os.O_TRUNC
		} else {
			flags |= os.O_APPEND
		}
		f, e := os.OpenFile(part, flags, 0600)
		if e != nil {
			resp.Body.Close()
			return e
		}
		start := offset
		for offset < size {
			n, err := io.CopyN(f, resp.Body, min(1024*1024, size-offset))
			offset += n
			setState("busy", fmt.Sprintf("音声モデルを取得中 %d%%", 100*offset/size))
			if err != nil {
				if err != io.EOF {
					e = err
				}
				break
			}
		}
		err := f.Close()
		resp.Body.Close()
		if e != nil || err != nil || start == offset {
			return errors.New("transfer")
		}
	}
	setState("busy", "音声モデルを確認中")
	if !verified(part) {
		os.Remove(part)
		return errors.New("checksum")
	}
	return os.Rename(part, path)
}

var dir, modelPath string

func install(allow bool) {
	root, e := os.UserCacheDir()
	if e != nil {
		setState("error", "保存先を確認してください")
		return
	}
	root = filepath.Join(root, "Kohaku-Irodori")
	folder := filepath.Join(root, engineFolder)
	if e = os.MkdirAll(folder, 0700); e != nil {
		setState("error", "保存先を確認してください")
		return
	}
	if unpack(folder) != nil {
		setState("error", "音声エンジンを展開できません")
		return
	}
	if !probe(folder) {
		setState("error", "AVX2・FMA・F16C 対応CPUと実行許可が必要です")
		return
	}
	path := filepath.Join(folder, "v5-MF.gguf")
	exe, _ := os.Executable()
	if engineModel != "" {
		if !verified(engineModel) {
			setState("error", "指定したモデルのサイズまたは SHA-256 が一致しません")
			return
		}
		path = engineModel
		goto found
	}
	for _, f := range []string{path, filepath.Join(root, "Plus-v1", "v5-MF.gguf"), filepath.Join(root, "Fast-v1", "v5-MF.gguf"), filepath.Join(root, "Live-v1", "v5-MF.gguf"), filepath.Join(root, "v1", "Kohaku", "irodori", "v5-MF.gguf"), filepath.Join(root, "small", "Kohaku", "irodori", "v5-MF.gguf"), filepath.Join(root, "agents-v1", "Kohaku", "irodori", "v5-MF.gguf"), filepath.Join(filepath.Dir(exe), "irodori", "v5-MF.gguf"), filepath.Join(filepath.Dir(exe), "v5-MF.gguf")} {
		if verified(f) {
			path = f
			goto found
		}
	}
	if !allow {
		setState("missing", "初回のみ約1.65 GB")
		return
	}
	if e = download(modelURL, path, modelSize); e != nil {
		setState("error", "取得失敗・通信と空き容量を確認")
		return
	}
found:
	setState("busy", "Irodori を起動中")
	speechLock.Lock()
	defer speechLock.Unlock()
	dir, modelPath = folder, path
	if !startSynth() {
		setState("error", "起動失敗・空きメモリを確認")
		return
	}
	setState("ready", "PC内合成　"+engineName)
}

type response struct {
	Type, ID, Kernel, Stage string
	Step, Steps             int
	Protocol                int
	PCM                     []byte
	Samples                 int
	Model                   struct {
		Rate int `json:"sample_rate"`
	}
}
type worker struct {
	cmd   *exec.Cmd
	input io.WriteCloser
	dec   *json.Decoder
	seq   int
}

var synth *worker
var engineName string

func (s *worker) close() {
	s.input.Close()
	s.cmd.Process.Kill()
	s.cmd.Wait()
}
func startSynth() bool {
	if synth != nil {
		return true
	}
	for attempt := 0; attempt < 1; attempt++ {
		args := []string{"worker", "v5-MF.gguf", "--precision", "int8", "--threads", strconv.Itoa(workerThreads)}
		for _, letter := range []string{"a", "b", "c"} {
			args = append(args, "--add-voice", "Iro"+strings.ToUpper(letter)+"="+letter+".voice.gguf")
		}
		cmd := engineCommand(dir, modelPath, args)
		input, e := cmd.StdinPipe()
		if e != nil {
			continue
		}
		output, e := cmd.StdoutPipe()
		if e != nil {
			input.Close()
			continue
		}
		if cmd.Start() != nil {
			input.Close()
			output.Close()
			continue
		}
		s := &worker{cmd, input, json.NewDecoder(output), 0}
		timeout := time.AfterFunc(50*time.Second, func() { cmd.Process.Kill() })
		var m response
		e = s.dec.Decode(&m)
		timeout.Stop()
		if e == nil && m.Type == "ready" && m.Protocol == 4 && m.Model.Rate == 48000 {
			engineName = "AVX2"
			if m.Kernel == "avxvnni" {
				engineName = "AVX-VNNI"
			}
			if m.Kernel == "avx512" {
				engineName = "AVX-512"
			}
			engineName += fmt.Sprintf(" · %dスレッド", workerThreads)
			if s.prime() {
				synth = s
				return true
			}
		}
		s.close()
	}
	return false
}
func (s *worker) prime() bool {
	timeout := time.AfterFunc(60*time.Second, func() { s.cmd.Process.Kill() })
	defer timeout.Stop()
	r := map[string]any{"type": "synthesize", "id": "warm", "steps": 2, "voice": "IroA", "text": "はーい！", "instructions": styles["IroA"], "seed": 123}
	if json.NewEncoder(s.input).Encode(r) != nil {
		return false
	}
	for {
		var m response
		if s.dec.Decode(&m) != nil || m.ID != "warm" {
			return false
		}
		switch m.Type {
		case "end":
			return m.Samples > 0
		case "chunk", "progress":
			continue
		default:
			return false
		}
	}
}

// The progress stream is opt-in. Each frame is a one-byte tag, a big-endian
// uint32 length, and that many bytes. An unframed request still gets raw PCM.
func speechFrame(w http.ResponseWriter, tag byte, payload []byte) bool {
	var h [5]byte
	h[0] = tag
	binary.BigEndian.PutUint32(h[1:], uint32(len(payload)))
	if _, err := w.Write(h[:]); err != nil {
		return false
	}
	if len(payload) > 0 {
		if _, err := w.Write(payload); err != nil {
			return false
		}
	}
	if f, ok := w.(http.Flusher); ok {
		f.Flush()
	}
	return true
}
func say(ctx context.Context, w http.ResponseWriter, text, voice string, steps int, progress, rolling, quick bool) bool {
	reportStage := func(stage string, step, total int) bool {
		if !progress || ctx.Err() != nil {
			return true
		}
		b, _ := json.Marshal(map[string]any{"stage": stage, "step": step, "steps": total})
		return speechFrame(w, 'S', b)
	}
	if !reportStage("queued", 0, 0) {
		return true
	}
	speechLock.Lock()
	defer speechLock.Unlock()
	if ctx.Err() != nil {
		return true
	}
	if synth == nil && !reportStage("loading", 0, 0) {
		return true
	}
	if !startSynth() {
		return false
	}
	if ctx.Err() != nil {
		return true
	}
	s := synth
	s.seq++
	id := strconv.Itoa(s.seq)
	if steps != 4 && steps != 1 {
		steps = 2
	}
	req := map[string]any{"steps": steps, "type": "synthesize", "id": id, "text": text, "voice": voice, "instructions": styles[voice], "speed": 1.0, "seed": 123}
	req["checkpoints"] = true
	if progress && rolling {
		req["rolling"] = true
		req["quick"] = quick
	}
	timeout := time.AfterFunc(90*time.Second, func() { s.cmd.Process.Kill() })
	defer timeout.Stop()
	ok := false
	defer func() {
		if !ok {
			s.close()
			synth = nil
		}
	}()
	if json.NewEncoder(s.input).Encode(req) != nil {
		return false
	}
	// Each progress message is a safe boundary for interrupting a request.
	// Only the local worker waits for an acknowledgement, never the client.
	abandoned := false
	var count int
	for {
		var m response
		if s.dec.Decode(&m) != nil || m.ID != id {
			return false
		}
		switch m.Type {
		case "progress":
			if !abandoned && !reportStage(m.Stage, m.Step, m.Steps) {
				abandoned = true
			}
			ack := "go\n"
			if abandoned || ctx.Err() != nil {
				ack = "stop\n"
			}
			if _, err := io.WriteString(s.input, ack); err != nil {
				return false
			}
		case "chunk":
			if len(m.PCM)%2 != 0 {
				return false
			}
			if count == 0 && !progress {
				w.Header().Set("X-First-Bytes", strconv.Itoa(len(m.PCM)))
			}
			count += len(m.PCM) / 2
			if !abandoned && ctx.Err() == nil {
				if progress {
					abandoned = !speechFrame(w, 'A', m.PCM)
					continue
				}
				if _, err := w.Write(m.PCM); err != nil {
					abandoned = true
					continue
				}
				if f, yes := w.(http.Flusher); yes {
					f.Flush()
				}
			}
		case "end":
			ok = count > 0 && count == m.Samples
			if ok && progress && !abandoned && ctx.Err() == nil {
				speechFrame(w, 'E', nil)
			}
			return ok
		case "cancelled":
			ok = true
			return abandoned || ctx.Err() != nil
		case "error":
			ok = true
			return false
		default:
			return false
		}
	}
}
func iroRequest(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Origin") != origin || r.Header.Get("Content-Type") != "application/json" {
		http.Error(w, "origin", 403)
		return
	}
	var d struct {
		Install, Progress, Rolling, Quick bool
		Steps                             int
		Text, Voice                       string
	}
	if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&d) != nil {
		http.Error(w, "json", 400)
		return
	}
	if r.URL.Path == "/iro/state" {
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(getState(d.Install))
		return
	}
	if styles[d.Voice] == "" || len([]rune(d.Text)) > 160 || strings.TrimSpace(d.Text) == "" {
		http.Error(w, "text", 400)
		return
	}
	if getState(false).State != "ready" {
		http.Error(w, "not ready", 409)
		return
	}
	if d.Progress {
		w.Header().Set("X-Kohaku-Stream", "1")
		w.Header().Set("X-Accel-Buffering", "no")
		w.Header().Set("Content-Type", "application/vnd.kohaku.speech")
	} else {
		w.Header().Set("Content-Type", "application/octet-stream")
	}
	w.Header().Set("Trailer", "X-Synthesis")
	if !say(r.Context(), w, d.Text, d.Voice, d.Steps, d.Progress, d.Rolling, d.Quick) {
		if r.Context().Err() == nil {
			panic(http.ErrAbortHandler)
		}
		return
	}
	w.Header().Set("X-Synthesis", "ok")
}
