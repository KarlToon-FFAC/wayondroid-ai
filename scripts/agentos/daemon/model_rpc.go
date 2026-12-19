package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"time"
)

const (
	modelRefreshTimeout = 12 * time.Second
	modelCatalogMaxAge  = 5 * time.Minute
)

type modelRefresh struct {
	models []codexModel
	err    error
}

type modelRPCRequest struct {
	JSONRPC string `json:"jsonrpc"`
	ID      int    `json:"id,omitempty"`
	Method  string `json:"method"`
	Params  any    `json:"params"`
}

func recentModelCatalog(dir string, now time.Time) bool {
	info, err := os.Lstat(filepath.Join(dir, modelStateFile))
	if err != nil || !info.Mode().IsRegular() {
		return false
	}
	age := now.Sub(info.ModTime())
	return age >= 0 && age < modelCatalogMaxAge
}

func refreshCodexModels(ctx context.Context) ([]codexModel, error) {
	ctx, cancel := context.WithTimeout(ctx, modelRefreshTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, "/system/bin/sh", guestRoot+"/run-codex.sh",
		"-c", `cli_auth_credentials_store="file"`, "app-server", "--stdio")
	cmd.Env = androidEnvironment()
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
		if errors.Is(err, syscall.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
	cmd.Stderr = io.Discard
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	defer stdin.Close()
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	defer stdout.Close()
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	defer func() {
		_ = cmd.Cancel()
		_ = cmd.Wait()
	}()
	return listCodexModels(stdin, stdout)
}

func listCodexModels(in io.Writer, out io.Reader) ([]codexModel, error) {
	scanner := bufio.NewScanner(out)
	scanner.Buffer(make([]byte, 4096), 1024*1024)
	encoder := json.NewEncoder(in)
	initializer := map[string]any{
		"clientInfo": map[string]string{"name": "agentos_console", "title": "AgentOS Console", "version": "0.1.0"},
	}
	if err := encoder.Encode(modelRPCRequest{"2.0", 1, "initialize", initializer}); err != nil {
		return nil, err
	}
	var initial struct{}
	if err := readModelRPCReply(scanner, 1, &initial); err != nil {
		return nil, err
	}
	if err := encoder.Encode(modelRPCRequest{"2.0", 0, "initialized", struct{}{}}); err != nil {
		return nil, err
	}
	var models []codexModel
	cursor := ""
	for id := 2; id <= 6; id++ {
		params := map[string]any{"includeHidden": false, "limit": 25}
		if cursor != "" {
			params["cursor"] = cursor
		}
		if err := encoder.Encode(modelRPCRequest{"2.0", id, "model/list", params}); err != nil {
			return nil, err
		}
		var reply struct {
			Data       []codexModel `json:"data"`
			NextCursor string       `json:"nextCursor"`
		}
		if err := readModelRPCReply(scanner, id, &reply); err != nil {
			return nil, err
		}
		models = append(models, reply.Data...)
		if len(models) > maxModels {
			break
		}
		if reply.NextCursor == "" {
			return models, nil
		}
		if reply.NextCursor == cursor || len(reply.NextCursor) > 512 {
			break
		}
		cursor = reply.NextCursor
	}
	return nil, fmt.Errorf("model catalog exceeds its pagination bounds")
}

func readModelRPCReply(scanner *bufio.Scanner, id int, dest any) error {
	for count := 0; count < 100 && scanner.Scan(); count++ {
		var reply struct {
			ID     int             `json:"id"`
			Result json.RawMessage `json:"result"`
			Error  json.RawMessage `json:"error"`
		}
		if json.Unmarshal(scanner.Bytes(), &reply) != nil || reply.ID != id {
			continue
		}
		if len(reply.Error) != 0 || len(reply.Result) == 0 || json.Unmarshal(reply.Result, dest) != nil {
			return fmt.Errorf("invalid model service response")
		}
		return nil
	}
	return fmt.Errorf("model service did not respond")
}
