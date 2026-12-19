package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestTaskAuthPreflight(t *testing.T) {
	authFile := filepath.Join(t.TempDir(), "auth.json")
	if err := checkTaskAuth(authFile); err == nil || err.Error() != signedOutMessage {
		t.Fatalf("missing credentials allowed task: %v", err)
	}
	if args, err := codexArgs("login"); err != nil || !strings.Contains(strings.Join(args, " "), "login --device-auth") {
		t.Fatalf("missing credentials prevented login: %q %v", args, err)
	}
	if err := os.WriteFile(authFile, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := checkTaskAuth(authFile); err != nil {
		t.Fatalf("existing credential file prevented task: %v", err)
	}
}

func TestLoginCompletion(t *testing.T) {
	login := codexJob{name: "login", output: &codexOutput{}}
	login.output.Write([]byte("Visit https://auth.openai.com/codex/device\nABCD-EFGH"))
	for _, err := range []error{nil, errors.New("exit status 1")} {
		if _, detail := login.completion(err); strings.Contains(detail, "ABCD-EFGH") || strings.Contains(detail, "openai.com") {
			t.Fatalf("final login response retained the device code: %q", detail)
		}
	}
	status := codexJob{name: "status", output: &codexOutput{}}
	status.output.Write([]byte("WARNING: linker: test\nNot logged in.\n"))
	if state, detail := status.completion(errors.New("exit status 1")); state != "DONE status" || detail != signedOutMessage {
		t.Fatalf("logged-out status turned into a failure: %q %q", state, detail)
	}
	if account := status.accountStatus(errors.New("exit status 1")); account != "signed_out" {
		t.Fatalf("wrong signed-out account state: %q", account)
	}
	signedIn := codexJob{name: "status", output: &codexOutput{}}
	if account := signedIn.accountStatus(nil); account != "signed_in" {
		t.Fatalf("wrong signed-in account state: %q", account)
	}
	if account := signedIn.accountStatus(errors.New("exit status 1")); account != "unknown" {
		t.Fatalf("wrong status for an unclassified failure: %q", account)
	}
}

func TestConsoleRequestAndResponse(t *testing.T) {
	dir := t.TempDir()
	request := filepath.Join(dir, "request")
	prompt := "打开设置\n检查安卓版本"
	if err := os.WriteFile(request, []byte("task\n"+prompt), 0600); err != nil {
		t.Fatal(err)
	}
	name, actual, _, err := takeRequest(dir)
	if err != nil || name != "task" || actual != prompt {
		t.Fatalf("read request: %q %q %v", name, actual, err)
	}
	if _, err := os.Stat(request); !os.IsNotExist(err) {
		t.Fatalf("taken request is still present: %v", err)
	}
	if err := os.WriteFile(request, []byte("newchat\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if name, _, _, err := takeRequest(dir); err != nil || name != "newchat" {
		t.Fatalf("new chat request not accepted: %q %v", name, err)
	}
	target := filepath.Join(dir, "untouched")
	if err := os.WriteFile(target, []byte("status"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, request); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := takeRequest(dir); err == nil {
		t.Fatal("symbolic link request was accepted")
	}
	if value, err := os.ReadFile(target); err != nil || string(value) != "status" {
		t.Fatalf("symbolic link target changed: %q, %v", value, err)
	}
	response := filepath.Join(dir, "response")
	if err := os.Symlink(target, response); err != nil {
		t.Fatal(err)
	}
	if err := writeResponse(dir, "DONE task", "完成"); err != nil {
		t.Fatal(err)
	}
	if value, err := os.ReadFile(response); err != nil || string(value) != "DONE task\n完成" {
		t.Fatalf("invalid response: %q, %v", value, err)
	}
	if value, err := os.ReadFile(target); err != nil || string(value) != "status" {
		t.Fatalf("response followed a symbolic link: %q, %v", value, err)
	}
}

func TestCorrelatedVoiceRequest(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "request")
	if err := os.WriteFile(path, []byte("steer voice-123\n先打开设置\n再查看版本"), 0600); err != nil {
		t.Fatal(err)
	}
	name, prompt, id, err := takeRequest(dir)
	if err != nil || name != "steer" || prompt != "先打开设置\n再查看版本" || id != "voice-123" {
		t.Fatalf("correlated request: %q, %q, %q, %v", name, prompt, id, err)
	}
	if err := os.WriteFile(path, []byte("steer invalid/id\ncommand"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := takeRequest(dir); err == nil {
		t.Fatal("accepted an invalid voice request ID")
	}
}

func TestCodexOutput(t *testing.T) {
	var out codexOutput
	out.Write([]byte("WARNING: linker: expected warning\r\n\x1b[1mhttps://auth.openai.com/codex/device\x1b[0m\nABCD-EFGH\naccess_token=\"private\"\nAuthorization: Bearer also-private\n"))
	clean := out.text()
	for _, expect := range []string{"https://auth.openai.com/codex/device", "ABCD-EFGH", "[redacted]"} {
		if !strings.Contains(clean, expect) {
			t.Errorf("output is missing %q", expect)
		}
	}
	for _, reject := range []string{"WARNING", "\x1b", "private"} {
		if strings.Contains(clean, reject) {
			t.Errorf("output contains %q", reject)
		}
	}
}

func TestStopProcessGroup(t *testing.T) {
	cmd := exec.Command("sh", "-c", "sleep 30 & wait")
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	job := codexJob{process: cmd.Process, done: make(chan error, 1)}
	t.Cleanup(func() { _ = job.stop() })
	go func() { job.done <- cmd.Wait() }()
	if err := job.stop(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-job.done:
		if err == nil {
			t.Fatal("stopped child reported success")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("stopped process group is still running")
	}
}
