package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http/httptest"
	"os"
	"os/exec"
	"testing"
)

// A tiny stand-in for the stdin/stdout worker. Fail if the server drains
// an interrupted turn, or starts a fresh worker for the second request.
func TestSpeechCheckpointWorker(t *testing.T) {
	if os.Getenv("KOH_TEST_CHECKPOINT") != "child" {
		return
	}
	r := bufio.NewScanner(os.Stdin)
	expect := func(want string) {
		if !r.Scan() || r.Text() != want {
			os.Exit(2)
		}
	}
	for i := 1; i <= 2; i++ {
		var request struct {
			Checkpoints, Quick, Rolling bool
			ID                          string
		}
		if !r.Scan() || json.Unmarshal(r.Bytes(), &request) != nil || !request.Checkpoints || request.ID != fmt.Sprint(i) || request.Quick != (i == 1) || request.Rolling != (i == 1) {
			os.Exit(3)
		}
		fmt.Printf(`{"type":"progress","id":"%d","stage":"text"}`+"\n", i)
		expect("go")
		fmt.Printf(`{"type":"chunk","id":"%d","pcm":"AAE="}`+"\n", i)
		if i == 1 {
			fmt.Println(`{"type":"progress","id":"1","stage":"ramp","step":2,"steps":4}`)
			expect("stop")
			fmt.Println(`{"type":"cancelled","id":"1"}`)
		} else {
			fmt.Println(`{"type":"end","id":"2","samples":1}`)
		}
	}
	os.Exit(0)
}

type cancelOnAudio struct {
	*httptest.ResponseRecorder
	cancel context.CancelFunc
}

func (w cancelOnAudio) Write(p []byte) (int, error) {
	if len(p) == 2 {
		w.cancel()
	}
	return w.ResponseRecorder.Write(p)
}

func TestSpeechInterruptReusesWorker(t *testing.T) {
	cmd := exec.Command(os.Args[0], "-test.run=^TestSpeechCheckpointWorker$")
	cmd.Env = append(os.Environ(), "KOH_TEST_CHECKPOINT=child")
	input, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	output, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err = cmd.Start(); err != nil {
		t.Fatal(err)
	}
	prev := synth
	s := &worker{cmd, input, json.NewDecoder(output), 0}
	synth = s
	defer func() {
		synth = prev
		input.Close()
		if cmd.ProcessState == nil {
			cmd.Process.Kill()
			cmd.Wait()
		}
	}()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	w := cancelOnAudio{httptest.NewRecorder(), cancel}
	if !say(ctx, w, "テスト", "IroA", 2, true, true, true) || ctx.Err() == nil || synth != s {
		t.Fatal("interruption did not leave the worker ready")
	}
	next := httptest.NewRecorder()
	if !say(context.Background(), next, "こんにちは", "IroA", 2, false, false, true) || synth != s {
		t.Fatal("second turn failed")
	}
	b, err := io.ReadAll(next.Result().Body)
	if err != nil || string(b) != "\x00\x01" {
		t.Fatal("expected raw PCM")
	}
	if err = cmd.Wait(); err != nil {
		t.Fatal(err)
	}
}
