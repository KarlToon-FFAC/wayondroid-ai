package main

import (
	"context"
	"errors"
	"io"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
)

type child struct {
	cmd    *exec.Cmd
	in     *os.File
	out    *os.File
	done   chan struct{}
	result error
}

func (s settings) spawn(path string, args ...string) (*child, error) {
	cmd := exec.Command(path, args...)
	cmd.Dir, cmd.Env, cmd.Stderr = s.work, s.env, io.Discard
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	inputRead, inputWrite, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	outputRead, outputWrite, err := os.Pipe()
	if err != nil {
		inputRead.Close()
		inputWrite.Close()
		return nil, err
	}
	defer inputRead.Close()
	defer outputWrite.Close()
	cmd.Stdin, cmd.Stdout = inputRead, outputWrite
	if err := cmd.Start(); err != nil {
		inputWrite.Close()
		outputRead.Close()
		return nil, err
	}
	child := &child{cmd: cmd, in: inputWrite, out: outputRead, done: make(chan struct{})}
	go func() {
		child.result = cmd.Wait()
		close(child.done)
	}()
	return child, nil
}

func (c *child) stop() {
	c.in.Close()
	timer := time.NewTimer(500 * time.Millisecond)
	defer timer.Stop()
	select {
	case <-c.done:
	case <-timer.C:
		if c.cmd != nil && c.cmd.Process != nil {
			_ = syscall.Kill(-c.cmd.Process.Pid, syscall.SIGTERM)
		}
		select {
		case <-c.done:
		case <-time.After(500 * time.Millisecond):
		}
	}
	// The app-server can start its own stdio MCP children.
	if c.cmd != nil && c.cmd.Process != nil {
		_ = syscall.Kill(-c.cmd.Process.Pid, syscall.SIGKILL)
	}
	c.out.Close()
	<-c.done
}

func execError(err error) string {
	switch {
	case errors.Is(err, syscall.EACCES), errors.Is(err, syscall.EPERM):
		return "child_execution_denied"
	case errors.Is(err, syscall.ENOEXEC):
		return "child_format_unsupported"
	case errors.Is(err, os.ErrNotExist):
		return "child_or_loader_missing"
	default:
		return "child_launch_failed"
	}
}

func (c *child) exitCode() string {
	select {
	case <-c.done:
	case <-time.After(100 * time.Millisecond):
		return "child_pipe_closed"
	}
	var exit *exec.ExitError
	if errors.As(c.result, &exit) {
		status, ok := exit.Sys().(syscall.WaitStatus)
		if ok && status.Signaled() {
			switch status.Signal() {
			case syscall.SIGSYS:
				return "child_sigsys"
			case syscall.SIGSEGV:
				return "child_sigsegv"
			case syscall.SIGABRT:
				return "child_sigabrt"
			case syscall.SIGILL:
				return "child_sigill"
			default:
				return "child_signaled"
			}
		}
		return "child_nonzero_exit"
	}
	return "child_pipe_closed"
}

func (d *daemon) version(ctx context.Context) event {
	c, err := d.spawn(d.codex, "--version")
	if err != nil {
		return failure("version", execError(err))
	}
	defer c.stop()
	result := make(chan []byte, 1)
	go func() {
		raw, err := io.ReadAll(io.LimitReader(c.out, 256))
		if err != nil {
			raw = nil
		}
		result <- raw
	}()
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	select {
	case <-ctx.Done():
		return failure("version", "version_timeout")
	case raw := <-result:
		select {
		case <-ctx.Done():
			return failure("version", "version_timeout")
		case <-c.done:
		}
		if c.result != nil {
			return failure("version", c.exitCode())
		}
		if strings.TrimSpace(string(raw)) != codexVersion {
			return failure("version", "codex_version_unexpected")
		}
		return event{Op: "version", State: "ok", Code: "codex_version_ok", Text: codexVersion}
	}
}
