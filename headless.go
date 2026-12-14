//go:build linux && headless

package main

import (
	_ "embed"
	"errors"
	"flag"
	"fmt"
	"github.com/skip2/go-qrcode"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

//go:embed linux/engine.zip
var engine []byte

const engineFolder = "Link-Linux-v1"
const origin = "internal:authenticated-link"

var apiSecret string

func keyStatus() string {
	if apiSecret != "" {
		return "saved"
	}
	return "empty"
}
func savedKey() (string, error) {
	if apiSecret == "" {
		return "", os.ErrNotExist
	}
	return apiSecret, nil
}
func saveKey(string) error { return os.ErrPermission }
func deleteKey() error     { return os.ErrPermission }
func probe(folder string) bool {
	file := filepath.Join(folder, "irodori-kohaku")
	if os.Chmod(file, 0700) != nil {
		return false
	}
	return exec.Command(file, "probe").Run() == nil
}
func engineCommand(folder, model string, args []string) *exec.Cmd {
	args[1] = model
	cmd := exec.Command(filepath.Join(folder, "irodori-kohaku"), args...)
	cmd.Dir = folder
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	return cmd
}
func loadSecret(path string) error {
	if path != "" {
		st, e := os.Stat(path)
		if e != nil {
			return e
		}
		if !st.Mode().IsRegular() || st.Mode().Perm()&0077 != 0 || st.Size() > 1026 {
			return errors.New("API キーのファイルを確認してください。権限は 600 または 400 にします")
		}
		b, e := os.ReadFile(path)
		if e != nil {
			return e
		}
		apiSecret = strings.TrimSpace(string(b))
		clear(b)
	} else {
		apiSecret = strings.TrimSpace(os.Getenv("OPENAI_API_KEY"))
	}
	if !validKey(apiSecret) {
		return errors.New("--calls には --key-file または OPENAI_API_KEY が必要です")
	}
	return nil
}
func endpoint(ip string) (string, error) {
	if ip == "" {
		ns := networks()
		if len(ns) == 0 {
			return "", errors.New("LAN の IPv4 アドレスがありません。--ip で指定してください")
		}
		ip = ns[0]
	}
	a := net.ParseIP(ip)
	if a == nil || a.To4() == nil || a.String() != ip || !a.IsPrivate() {
		return "", errors.New("--ip にはこのサーバーのプライベート IPv4 アドレスを指定してください")
	}
	return ip, nil
}
func showPair(p *pairing, path string) error {
	s := fmt.Sprintf("IP   %s\nCODE %s %s %s %s\n", p.ip, p.code[:4], p.code[4:8], p.code[8:12], p.code[12:])
	if path != "" {
		tmp, e := os.CreateTemp(filepath.Dir(path), ".kohaku-pair-")
		if e != nil {
			return e
		}
		defer os.Remove(tmp.Name())
		_, err := tmp.WriteString(s)
		e = tmp.Close()
		if err != nil {
			return err
		}
		if e != nil {
			return e
		}
		if e = os.Rename(tmp.Name(), path); e != nil {
			return e
		}
		fmt.Println("接続情報を保存しました", path)
		return nil
	}
	fmt.Print(s)
	if st, e := os.Stdout.Stat(); e == nil && st.Mode()&os.ModeCharDevice != 0 {
		q, e := qrcode.New("KOH1|"+p.ip+"|"+p.code, qrcode.Medium)
		if e == nil {
			for _, line := range strings.Split(strings.TrimSpace(q.ToSmallString(false)), "\n") {
				fmt.Printf("\033[97;40m%s\033[0m\n", line)
			}
		}
	}
	return nil
}
func main() {
	if e := runHeadless(); e != nil {
		fmt.Fprintln(os.Stderr, e)
		os.Exit(1)
	}
}
func runHeadless() error {
	wan := flag.String("wan", "", "外部 HTTPS オリジン。ローカルのリバースプロキシ経由で API を提供")
	tokenPath := flag.String("token-file", "", "WAN 用接続トークン（既定 ~/.config/kohaku-link/wan.token）")
	show := flag.Bool("show-pair", false, "既存の WAN 用接続トークンと QR を端末に表示して終了")
	ip := flag.String("ip", "", "待ち受ける LAN の IPv4 アドレス（既定は自動）")
	calls := flag.Bool("calls", false, "接続端末から有料の OpenAI 通話を許可")
	key := flag.String("key-file", "", "API キーを1行で記載した権限 600 のファイル")
	pairingPath := flag.String("pair-file", "", "接続情報を標準出力の代わりに保存する専用ファイル（起動時に更新）")
	offline := flag.Bool("offline", false, "音声モデルを自動取得しない")
	check := flag.Bool("check", false, "合成動作を確認して終了（待ち受けなし）")
	flag.StringVar(&engineModel, "model", "", "既存の v5-MF.gguf のパス")
	flag.IntVar(&workerThreads, "threads", workerThreads, "合成のスレッド数（1〜32、自動設定は最大8）")
	flag.Parse()
	if workerThreads < 1 || workerThreads > 32 {
		return errors.New("--threads には 1〜32 の数を指定してください")
	}
	if flag.NArg() != 0 {
		return errors.New("使い方は --help を確認してください")
	}
	var host, token string
	if *wan != "" {
		if *ip != "" || *pairingPath != "" || *check {
			return errors.New("--wan は --ip、--pair-file、--check と併用できません")
		}
		var err error
		host, err = wanHost(*wan)
		if err != nil {
			return err
		}
		token, err = wanToken(*tokenPath, !*show)
		if err != nil {
			return err
		}
		if *show {
			return printWAN(host, token)
		}
	} else if *show || *tokenPath != "" {
		return errors.New("--wan の URL が必要です")
	}
	if *key != "" && !*calls {
		return errors.New("通話を有効にするには --calls も指定してください")
	}
	if *calls {
		if e := loadSecret(*key); e != nil {
			return e
		}
	}
	if token != "" && token == apiSecret {
		return errors.New("接続トークンと OpenAI API キーを分けてください")
	}
	os.Unsetenv("OPENAI_API_KEY")
	if engineModel != "" {
		abs, e := filepath.Abs(engineModel)
		if e != nil {
			return e
		}
		engineModel = abs
	}
	if !*check && host == "" {
		a, e := endpoint(*ip)
		if e != nil {
			return e
		}
		*ip = a
	}
	fmt.Println("Kohaku Link 1.12.7  /  Linux x86_64")
	if !*offline && engineModel == "" {
		fmt.Println("モデルがない場合は初回のみ約1.65 GBを取得します。")
	}
	last := ""
	for {
		s := getState(!*offline && last == "")
		if s.State == "error" || s.State == "missing" {
			return errors.New(s.Message + "。--model でファイルを指定するか、ダウンロード設定を確認してください")
		}
		if last != s.Message {
			fmt.Println(s.Message)
			last = s.Message
		}
		if s.State == "ready" {
			break
		}
		time.Sleep(400 * time.Millisecond)
	}
	defer func() {
		speechLock.Lock()
		if synth != nil {
			synth.close()
			synth = nil
		}
		speechLock.Unlock()
	}()
	if *check {
		return nil
	}
	if host != "" {
		return serveWAN(host, token, *calls)
	}
	p, e := startLink(*ip, *calls)
	if e != nil {
		return e
	}
	defer p.close()
	if *calls {
		fmt.Println("音声合成と通話を許可しています。通話時は API 料金が発生します。")
	} else {
		fmt.Println("音声合成のみ")
	}
	if e = showPair(p, *pairingPath); e != nil {
		return e
	}
	fmt.Println("接続待ち  TCP " + portLink + "   Ctrl+C で停止")
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGTERM, os.Interrupt)
	defer signal.Stop(ch)
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	connected := false
	for {
		select {
		case <-ch:
			return nil
		case <-tick.C:
			now := time.Now().Unix()-p.seen.Load() < 17
			if now != connected {
				connected = now
				if now {
					fmt.Println("Android 接続中")
				} else {
					fmt.Println("再接続待ち")
				}
			}
		}
	}
}
