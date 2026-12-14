package main

import "fmt"
import (
	"os/exec"
	"path/filepath"
)

func launch(u string) error { fmt.Println(u); return nil }
func main() {
	if e := run(); e != nil {
		panic(e)
	}
}

func engineCommand(dir, model string, args []string) *exec.Cmd {
	args[1] = model
	app, _ := filepath.Abs("linux/irodori-kohaku")
	cmd := exec.Command(app, args...)
	cmd.Dir = dir
	return cmd
}

func probe(dir string) bool { return true }
func protect(data []byte, save bool) ([]byte, error) {
	return nil, fmt.Errorf("Windows DPAPI required")
}
