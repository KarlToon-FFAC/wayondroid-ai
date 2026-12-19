package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestSystemTouchYieldsDockAndHonorsBusy(t *testing.T) {
	for _, status := range []string{"ok", "busy"} {
		t.Run(status, func(t *testing.T) {
			dir := t.TempDir()
			request := filepath.Join(dir, "system_dock.yield")
			reply := filepath.Join(dir, "system_dock.ack")
			if err := os.WriteFile(filepath.Join(dir, "system_dock.active"), nil, 0600); err != nil {
				t.Fatal(err)
			}
			var dispatched bool
			g := guest{a11yDirectory: dir, run: func(_ context.Context, _ int, _ string, _ ...string) ([]byte, error) {
				if _, err := os.Stat(request); err != nil {
					return nil, err
				}
				dispatched = true
				return nil, nil
			}}
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			done := make(chan error, 1)
			go func() {
				_, err := g.systemInput(ctx, "swipe", 1, 2, 3, 4, 300)
				done <- err
			}()
			var pending dockYieldRequest
			raw := waitToolRequest(t, ctx, request, "")
			if err := json.Unmarshal([]byte(raw), &pending); err != nil || !isToolHexID(pending.ID) ||
				!reflect.DeepEqual(pending.Points, []int{1, 2, 3, 4}) || pending.At <= 0 {
				t.Fatalf("bad dock request %s, %v", raw, err)
			}
			if err := writeConsoleRequest(reply, pending.ID+" "+status+"\n"); err != nil {
				t.Fatal(err)
			}
			select {
			case err := <-done:
				if status == "ok" && (err != nil || !dispatched) {
					t.Fatalf("yielded dock prevented the system gesture: %v", err)
				}
				if status == "busy" && (err == nil || !strings.Contains(err.Error(), "controls are in use") || dispatched) {
					t.Fatalf("busy dock did not prevent the system gesture: %v", err)
				}
			case <-ctx.Done():
				t.Fatal("dock wait did not finish")
			}
			assertToolRequestAbsent(t, request)
			assertToolRequestAbsent(t, reply)
		})
	}
}

func TestDockYieldSkipsStaleMarkerAndIgnoresUnrelatedReply(t *testing.T) {
	dir := t.TempDir()
	g := guest{a11yDirectory: dir}
	active := filepath.Join(dir, "system_dock.active")
	request := filepath.Join(dir, "system_dock.yield")
	reply := filepath.Join(dir, "system_dock.ack")
	if err := os.WriteFile(active, nil, 0600); err != nil {
		t.Fatal(err)
	}
	stale := time.Now().Add(-5 * time.Second)
	if err := os.Chtimes(active, stale, stale); err != nil {
		t.Fatal(err)
	}
	release, err := g.yieldDock(context.Background(), 10, 20)
	if err != nil {
		t.Fatal(err)
	}
	assertToolRequestAbsent(t, request)
	release()
	now := time.Now()
	if err := os.Chtimes(active, now, now); err != nil {
		t.Fatal(err)
	}
	if err := writeConsoleRequest(reply, strings.Repeat("0", 32)+" busy\n"); err != nil {
		t.Fatal(err)
	}
	release, err = g.yieldDock(context.Background(), 10, 20)
	if err != nil {
		t.Fatal("an unrelated reply blocked the system gesture")
	}
	if _, err := os.Stat(request); err != nil {
		t.Fatal("the optional request should remain live until gesture completion")
	}
	release()
	assertToolRequestAbsent(t, request)
	assertToolRequestAbsent(t, reply)
}

func TestDockYieldCancellationClearsRequest(t *testing.T) {
	dir := t.TempDir()
	g := guest{a11yDirectory: dir}
	if err := os.WriteFile(filepath.Join(dir, "system_dock.active"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	request := filepath.Join(dir, "system_dock.yield")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		release, err := g.yieldDock(ctx, 1, 2)
		release()
		done <- err
	}()
	wait, stopWaiting := context.WithTimeout(context.Background(), time.Second)
	defer stopWaiting()
	waitToolRequest(t, wait, request, "")
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("unexpected dock cancellation: %v", err)
		}
	case <-wait.Done():
		t.Fatal("dock did not cancel promptly")
	}
	assertToolRequestAbsent(t, request)
}
