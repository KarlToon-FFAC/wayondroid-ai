package main

import (
	"context"
	"embed"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Source-only builds can still test other tools. The release build puts the
// compiled classes.dex in this embedded directory before invoking Go.
//
//go:embed systemtouch
var systemTouch embed.FS

const twoFingerClass = "ai.agentos.systemtouch.SystemTouch"

func (g guest) systemTwoFinger(ctx context.Context, args map[string]int) (content, error) {
	values, err := twoFingerValues(args)
	if err != nil {
		return content{}, err
	}
	dex, err := systemTouch.ReadFile("systemtouch/classes.dex")
	if err != nil {
		return content{}, fmt.Errorf("guest two-finger input helper is missing from this build")
	}
	if err := g.runTwoFinger(ctx, dex, values); err != nil {
		return content{}, fmt.Errorf("guest Android two-finger input: %w", err)
	}
	return content{Type: "text", Text: "OK"}, nil
}

func twoFingerValues(args map[string]int) ([]string, error) {
	keys := [...]string{"x1", "y1", "x2", "y2", "x3", "y3", "x4", "y4"}
	values := make([]string, 0, len(keys)+1)
	for _, key := range keys {
		value, present := args[key]
		if !present || value < 0 || value > 65_535 {
			return nil, fmt.Errorf("%s must be an integer from 0 to 65535", key)
		}
		values = append(values, strconv.Itoa(value))
	}
	if args["x1"] == args["x3"] && args["y1"] == args["y3"] {
		return nil, fmt.Errorf("two distinct touch starts are required")
	}
	duration := args["duration_ms"]
	if duration < 100 || duration > 3000 {
		return nil, fmt.Errorf("gesture duration must be 100–3000 ms")
	}
	return append(values, strconv.Itoa(duration)), nil
}

func (g guest) runTwoFinger(ctx context.Context, dex []byte, values []string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	dir, err := os.MkdirTemp(g.directory, ".systemtouch-")
	if err != nil {
		return err
	}
	defer os.Remove(dir)
	dexPath := filepath.Join(dir, "classes.dex")
	if err := os.WriteFile(dexPath, dex, 0400); err != nil {
		_ = os.Remove(dexPath)
		return err
	}
	defer os.Remove(dexPath)

	if err := g.checkApprovalPending(); err != nil {
		return err
	}
	cancelPath := filepath.Join(dir, "cancel")
	defer os.Remove(cancelPath)
	// Give the helper time to dispatch ACTION_CANCEL before reaping the
	// process. The private marker is checked before the first touch and
	// before each subsequent event.
	cancelWritten := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(cancelWritten)
		_ = os.WriteFile(cancelPath, nil, 0600)
	})
	defer func() {
		if !stop() {
			<-cancelWritten
		}
	}()
	commandCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 7*time.Second)
	defer cancel()

	command := append([]string{dexPath, "/system/bin", twoFingerClass, cancelPath}, values...)
	if err := ctx.Err(); err != nil {
		return err
	}
	out, err := g.run(commandCtx, 4096, "app_process", command...)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if err != nil {
		return err
	}
	if strings.TrimSpace(string(out)) != "" {
		return fmt.Errorf("touchscreen helper returned an unexpected result")
	}
	return nil
}
