package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const maxGuestKeycode = 304 // KeyEvent.getMaxKeyCode() on Android 13.

// The caller has verified the guest and holds the action lock. Keep the shell
// command fixed so a tool can only request the numeric operations exposed here.
func (g guest) systemInput(ctx context.Context, action string, values ...int) (content, error) {
	return g.systemInputInWindow(ctx, "", action, values...)
}

func (g guest) systemInputInWindow(ctx context.Context, window, action string, values ...int) (content, error) {
	if err := validateSystemInput(action, values); err != nil {
		return content{}, err
	}
	if err := ctx.Err(); err != nil {
		return content{}, err
	}
	if err := g.checkApprovalPending(); err != nil {
		return content{}, err
	}
	if action != "keyevent" {
		points := values
		if action != "tap" {
			points = values[:4]
		}
		release, err := g.yieldDock(ctx, points...)
		if err != nil {
			return content{}, err
		}
		defer release()
		if err := g.checkFrame(ctx); err != nil {
			return content{}, err
		}
		if window != "" {
			current, err := g.systemForeground(ctx)
			if err != nil {
				return content{}, err
			}
			if current != window {
				return content{}, fmt.Errorf("foreground guest window changed")
			}
		}
		if err := g.checkApprovalPending(); err != nil {
			return content{}, err
		}
	}
	if err := ctx.Err(); err != nil {
		return content{}, err
	}
	args := []string{"input", "-d", "0", action}
	for _, value := range values {
		args = append(args, strconv.Itoa(value))
	}
	output, err := g.run(ctx, 4096, "cmd", args...)
	if err != nil {
		return content{}, fmt.Errorf("guest Android input: %w", err)
	}
	if strings.TrimSpace(string(output)) != "" {
		return content{}, fmt.Errorf("guest Android input returned an unexpected result")
	}
	g.publishSystemInputCue(action, values...)
	return content{Type: "text", Text: "OK"}, nil
}

func validateSystemInput(action string, values []int) error {
	coordinateCount := 0
	switch action {
	case "tap":
		if len(values) != 2 {
			return fmt.Errorf("tap requires two coordinates")
		}
		coordinateCount = 2
	case "swipe", "draganddrop":
		if len(values) != 5 || values[4] < 1 || values[4] > 5000 {
			return fmt.Errorf("gesture requires four coordinates and a duration of 1–5000 ms")
		}
		coordinateCount = 4
	case "keyevent":
		if len(values) != 1 || values[0] < 1 || values[0] > maxGuestKeycode {
			return fmt.Errorf("keycode must be 1–%d", maxGuestKeycode)
		}
	default:
		return fmt.Errorf("unsupported guest Android input action")
	}
	for _, value := range values[:coordinateCount] {
		if value < 0 || value > 65535 {
			return fmt.Errorf("gesture coordinates must be 0–65535")
		}
	}
	return nil
}

type systemInputCue struct {
	ID         string `json:"id"`
	At         int64  `json:"at_ms"`
	Action     string `json:"action"`
	X1         int    `json:"x1"`
	Y1         int    `json:"y1"`
	X2         int    `json:"x2"`
	Y2         int    `json:"y2"`
	DurationMS int    `json:"duration_ms"`
	Rotation   *int   `json:"rotation,omitempty"`
}

// The cue is a passive annotation after a completed system input command. A
// failed cue write cannot turn an already dispatched gesture into a retry.
func (g guest) publishSystemInputCue(action string, values ...int) {
	if g.a11yDirectory == "" || validateSystemInput(action, values) != nil {
		return
	}
	cue := systemInputCue{Action: action, X1: values[0]}
	switch action {
	case "keyevent":
		if cue.X1 != 3 && cue.X1 != 4 && cue.X1 != 187 {
			return
		}
	case "tap":
		cue.Y1, cue.X2, cue.Y2 = values[1], values[0], values[1]
	case "swipe", "draganddrop":
		cue.Y1, cue.X2, cue.Y2, cue.DurationMS = values[1], values[2], values[3], values[4]
	}
	if g.frame != nil && g.frame.rotation >= 0 && g.frame.rotation <= 3 && g.frame.full.X > 0 {
		rotation := g.frame.rotation
		cue.Rotation = &rotation
	}
	dir, err := os.Lstat(g.a11yDirectory)
	if err != nil || !dir.IsDir() {
		return
	}
	cue.ID, err = requestID()
	if err != nil {
		return
	}
	cue.At = time.Now().UnixMilli()
	data, err := json.Marshal(cue)
	if err == nil {
		_ = writeConsoleRequest(filepath.Join(g.a11yDirectory, "system_input.cue"), string(data))
	}
}
