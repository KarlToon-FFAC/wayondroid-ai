package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode"
)

const approvalWait = 45 * time.Second

func (g guest) actionLock() (*os.File, error) {
	lock, err := os.OpenFile(filepath.Join(g.directory, ".a11y.lock"),
		os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0600)
	if err != nil {
		return nil, fmt.Errorf("open guest automation lock: %w", err)
	}
	if info, err := lock.Stat(); err != nil || !info.Mode().IsRegular() {
		lock.Close()
		return nil, fmt.Errorf("guest automation lock must be a regular file")
	}
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		lock.Close()
		if errors.Is(err, syscall.EWOULDBLOCK) {
			return nil, fmt.Errorf("another guest operation or approval is pending")
		}
		return nil, fmt.Errorf("acquire guest automation lock: %w", err)
	}
	return lock, nil
}

func (g guest) checkApprovalPending() error {
	if g.a11yDirectory == "" {
		return nil
	}
	info, err := os.Lstat(filepath.Join(g.a11yDirectory, "approval.request"))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("check guest approval state: %w", err)
	}
	if !info.Mode().IsRegular() || time.Since(info.ModTime()) <= approvalWait {
		return fmt.Errorf("a guest approval is pending")
	}
	return nil
}

func (g guest) requestApproval(ctx context.Context, operation string) (content, error) {
	if err := g.check(ctx); err != nil {
		return content{}, err
	}
	lock, err := g.actionLock()
	if err != nil {
		return content{}, err
	}
	defer lock.Close()
	if !g.accessibilityConnected() {
		return content{Type: "text", Text: "DENIED: Guest AccessibilityService is not connected."}, nil
	}
	if err := g.checkApprovalPending(); err != nil {
		return content{}, err
	}
	id, err := requestID()
	if err != nil {
		return content{}, err
	}
	if err := ctx.Err(); err != nil {
		return content{}, err
	}
	path := filepath.Join(g.a11yDirectory, "approval.request")
	if err := writeConsoleRequest(path, id+"\n"+operation+"\n"); err != nil {
		return content{}, err
	}
	defer os.Remove(path)

	ctx, cancel := context.WithTimeout(ctx, approvalWait)
	defer cancel()
	ticker := time.NewTicker(a11yPoll)
	defer ticker.Stop()
	for {
		if ctx.Err() != nil {
			return content{Type: "text", Text: "DENIED: Approval was cancelled or timed out."}, nil
		}
		if !g.accessibilityConnected() {
			return content{Type: "text", Text: "DENIED: Guest AccessibilityService disconnected."}, nil
		}
		decision, err := readApprovalResponse(filepath.Join(g.a11yDirectory, "approval.response"), id)
		if err != nil {
			return content{}, err
		}
		if decision != "" {
			return content{Type: "text", Text: decision}, nil
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
	}
}

func readApprovalResponse(path, id string) (string, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if errors.Is(err, os.ErrNotExist) {
		return "", nil
	}
	if err != nil {
		return "", fmt.Errorf("open approval response: %w", err)
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return "", fmt.Errorf("approval response must be a regular file")
	}
	const limit = 256
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil {
		return "", err
	}
	responseID, value, _ := strings.Cut(string(data), "\n")
	if responseID != id {
		return "", nil
	}
	if len(data) > limit {
		return "", fmt.Errorf("approval response exceeds %d bytes", limit)
	}
	switch strings.TrimSuffix(value, "\n") {
	case "allow":
		return "APPROVED: The user authorized this operation.", nil
	case "deny":
		return "DENIED: The user declined this operation.", nil
	default:
		return "", fmt.Errorf("invalid approval response")
	}
}

func validApprovalOperation(value string) bool {
	if strings.TrimSpace(value) == "" {
		return false
	}
	for _, char := range value {
		if unicode.IsControl(char) || unicode.In(char, unicode.Cf, unicode.Zl, unicode.Zp) {
			return false
		}
	}
	return true
}
