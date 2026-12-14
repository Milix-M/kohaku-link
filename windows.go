package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"syscall"
	"unsafe"
)

func ptr(s string) *uint16 { p, _ := syscall.UTF16PtrFromString(s); return p }
func launch(link string) error {
	for _, suffix := range []string{`Google\Chrome\Application\chrome.exe`, `Microsoft\Edge\Application\msedge.exe`} {
		for _, key := range []string{"ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"} {
			base := os.Getenv(key)
			if !filepath.IsAbs(base) {
				continue
			}
			p := filepath.Join(base, suffix)
			if _, err := os.Stat(p); err == nil {
				cmd := exec.Command(p, "--app="+link, "--window-size=1140,760")
				if cmd.Start() == nil {
					cmd.Process.Release()
					return nil
				}
			}
		}
	}
	r, _, _ := syscall.NewLazyDLL("shell32.dll").NewProc("ShellExecuteW").Call(0, uintptr(unsafe.Pointer(ptr("open"))), uintptr(unsafe.Pointer(ptr(link))), 0, 0, 1)
	if r <= 32 {
		return fmt.Errorf("Chrome または Edge で開いてください。")
	}
	return nil
}
func main() {
	if e := run(); e != nil {
		syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW").Call(0, uintptr(unsafe.Pointer(ptr(e.Error()))), uintptr(unsafe.Pointer(ptr("こはく"))), 0x10)
	}
}

func engineCommand(dir, model string, args []string) *exec.Cmd {
	args[1] = model
	cmd := exec.Command(filepath.Join(dir, "irodori-kohaku.exe"), args...)
	cmd.Dir = dir
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return cmd
}

func probe(dir string) bool {
	cmd := exec.Command(filepath.Join(dir, "irodori-kohaku.exe"), "probe")
	cmd.Dir = dir
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return cmd.Run() == nil
}

// DPAPI is scoped to the current Windows user. Forbid prompts and never use machine scope.
type blob struct {
	size uint32
	data *byte
}

func protect(data []byte, save bool) ([]byte, error) {
	if len(data) == 0 {
		return nil, invalidKey
	}
	method := "CryptUnprotectData"
	if save {
		method = "CryptProtectData"
	}
	proc := syscall.NewLazyDLL("crypt32.dll").NewProc(method)
	if err := proc.Find(); err != nil {
		return nil, err
	}
	in := blob{uint32(len(data)), &data[0]}
	var out blob
	ret, _, err := proc.Call(uintptr(unsafe.Pointer(&in)), 0, 0, 0, 0, 1, uintptr(unsafe.Pointer(&out)))
	runtime.KeepAlive(data)
	if ret == 0 {
		return nil, err
	}
	if out.data == nil {
		return nil, invalidKey
	}
	defer syscall.LocalFree(syscall.Handle(unsafe.Pointer(out.data)))
	mem := unsafe.Slice(out.data, out.size)
	defer clear(mem)
	return append([]byte(nil), mem...), nil
}
