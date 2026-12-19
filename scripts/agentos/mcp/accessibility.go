package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

const (
	a11yWait     = 8 * time.Second
	a11yPoll     = 80 * time.Millisecond
	a11yFreshFor = 20 * time.Second
)

// A handled request can fail after the service has acted. Callers must not retry
// it through Android input when the service reports an error or times out.
func (g guest) accessibility(ctx context.Context, command string) (body string, handled bool, err error) {
	if !g.accessibilityConnected() {
		return "", false, nil
	}
	body, err = g.accessibilityRequest(ctx, command)
	return body, true, err
}

func (g guest) accessibilityConnected() bool {
	if g.a11yDirectory == "" {
		return false
	}
	dir, err := os.Lstat(g.a11yDirectory)
	if err != nil || !dir.IsDir() {
		return false
	}
	marker, err := os.Lstat(filepath.Join(g.a11yDirectory, "a11y.enabled"))
	return err == nil && marker.Mode().IsRegular() && time.Since(marker.ModTime()) <= a11yFreshFor
}

func (g guest) accessibilityRequest(ctx context.Context, command string) (string, error) {
	if err := ctx.Err(); err != nil {
		return "", err
	}
	id, err := requestID()
	if err != nil {
		return "", err
	}
	path := filepath.Join(g.a11yDirectory, "a11y.request")
	if err := writeConsoleRequest(path, command+"\n"+id+"\n"); err != nil {
		return "", err
	}
	defer os.Remove(path)

	ctx, cancel := context.WithTimeout(ctx, a11yWait)
	defer cancel()
	ticker := time.NewTicker(a11yPoll)
	defer ticker.Stop()
	for {
		body, matched, err := readAccessibilityResponse(filepath.Join(g.a11yDirectory, "a11y.response"), id)
		if err != nil || matched {
			return body, err
		}
		select {
		case <-ctx.Done():
			return "", fmt.Errorf("accessibility response timed out; the request may already have been delivered: %w", ctx.Err())
		case <-ticker.C:
		}
	}
}

func requestID() (string, error) {
	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		return "", fmt.Errorf("generate console request ID: %w", err)
	}
	return hex.EncodeToString(id[:]), nil
}

func writeConsoleRequest(path, data string) error {
	file, err := os.CreateTemp(filepath.Dir(path), ".a11y-request-*")
	if err != nil {
		return fmt.Errorf("create console request: %w", err)
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err := io.WriteString(file, data); err != nil {
		return err
	}
	if err := file.Chmod(0644); err != nil {
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), path)
}

func readAccessibilityResponse(path, id string) (string, bool, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if errors.Is(err, os.ErrNotExist) {
		return "", false, nil
	}
	if err != nil {
		return "", false, fmt.Errorf("open accessibility response: %w", err)
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return "", false, fmt.Errorf("accessibility response must be a regular file")
	}
	reader := bufio.NewReaderSize(file, 512)
	header, err := reader.ReadSlice('\n')
	if err != nil {
		return "", false, err
	}
	status := string(header)
	responseID, err := reader.ReadSlice('\n')
	if err != nil && !errors.Is(err, io.EOF) {
		return "", false, err
	}
	if string(responseID) != id+"\n" {
		return "", false, nil
	}
	data, err := io.ReadAll(io.LimitReader(reader, maxXML+1))
	if err != nil {
		return "", true, err
	}
	if len(data) > maxXML || !utf8.Valid(data) {
		return "", true, fmt.Errorf("invalid accessibility response size or encoding")
	}
	switch status {
	case "OK\n":
		return string(data), true, nil
	case "ERROR\n":
		return "", true, fmt.Errorf("accessibility service: %s", strings.TrimSpace(string(data)))
	default:
		return "", true, fmt.Errorf("invalid accessibility response status")
	}
}
