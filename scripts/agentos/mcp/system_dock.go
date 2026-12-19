package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

const dockYieldWait = 350 * time.Millisecond

type dockYieldRequest struct {
	ID     string `json:"id"`
	At     int64  `json:"at_ms"`
	Points []int  `json:"points"`
}

// The passive overlay can briefly become touch-through if it covers an
// intended gesture. The action lock ensures one request at a time per guest.
func (g guest) yieldDock(ctx context.Context, points ...int) (func(), error) {
	noop := func() {}
	if err := ctx.Err(); err != nil {
		return noop, err
	}
	if g.a11yDirectory == "" || !dockRecentlyActive(filepath.Join(g.a11yDirectory, "system_dock.active")) {
		return noop, nil
	}
	id, err := requestID()
	if err != nil {
		return noop, nil
	}
	request := filepath.Join(g.a11yDirectory, "system_dock.yield")
	reply := filepath.Join(g.a11yDirectory, "system_dock.ack")
	data, err := json.Marshal(dockYieldRequest{id, time.Now().UnixMilli(), points})
	if err != nil || writeConsoleRequest(request, string(data)) != nil {
		return noop, nil
	}
	cleanup := func() {
		_ = os.Remove(request)
		_ = os.Remove(reply)
	}
	deadline := time.NewTimer(dockYieldWait)
	defer deadline.Stop()
	poll := time.NewTicker(10 * time.Millisecond)
	defer poll.Stop()
	for {
		switch dockYieldReply(reply, id) {
		case "ok":
			return cleanup, nil
		case "busy":
			cleanup()
			return noop, fmt.Errorf("guest controls are in use")
		}
		select {
		case <-ctx.Done():
			cleanup()
			return noop, ctx.Err()
		case <-deadline.C:
			if dockYieldReply(reply, id) == "busy" {
				cleanup()
				return noop, fmt.Errorf("guest controls are in use")
			}
			return cleanup, nil
		case <-poll.C:
		}
	}
}

func dockRecentlyActive(path string) bool {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() {
		return false
	}
	age := time.Since(info.ModTime())
	return age >= 0 && age <= 4*time.Second
}

func dockYieldReply(path, id string) string {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return ""
	}
	defer file.Close()
	if info, err := file.Stat(); err != nil || !info.Mode().IsRegular() {
		return ""
	}
	const limit = 64
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || len(data) > limit {
		return ""
	}
	fields := strings.Fields(string(data))
	if len(fields) != 2 || fields[0] != id {
		return ""
	}
	return fields[1]
}
