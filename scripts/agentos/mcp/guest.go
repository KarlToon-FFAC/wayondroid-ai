package main

import (
	"bytes"
	"context"
	"encoding/xml"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"

	"strings"
	"time"
	"unicode/utf8"
)

const (
	guestDirectory = "/data/local/tmp/agentos"
	guestProduct   = "lineage_waydroid_arm64_only"
	consoleFiles   = "/data/data/ai.agentos.console/files"
	maxPNG         = 16 * 1024 * 1024
	maxXML         = 2 * 1024 * 1024
)

type guest struct {
	timing        *captureTiming
	frame         *screenFrame
	directory     string
	a11yDirectory string
	run           func(context.Context, int, string, ...string) ([]byte, error)
}

func newGuest() guest {
	return guest{directory: guestDirectory, a11yDirectory: consoleFiles, run: runAndroid}
}

func (g guest) check(ctx context.Context) error {
	directory, err := os.Lstat(g.directory)
	if err != nil || !directory.IsDir() {
		return fmt.Errorf("guest directory %s is required", g.directory)
	}
	marker := filepath.Join(g.directory, ".guest")
	info, err := os.Lstat(marker)
	if err != nil || !info.Mode().IsRegular() {
		return fmt.Errorf("regular guest marker %s is required", marker)
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := g.run(ctx, 1024, "getprop", "ro.product.name")
	if err != nil || strings.TrimSpace(string(out)) != guestProduct {
		return fmt.Errorf("guest product must be %s", guestProduct)
	}
	return nil
}

func (g guest) call(ctx context.Context, name string, args map[string]int) (content, error) {
	return g.callWithText(ctx, name, args, "")
}

func (g guest) callWithText(ctx context.Context, name string, args map[string]int, text string) (content, error) {
	if err := g.check(ctx); err != nil {
		return content{}, err
	}
	lock, err := g.actionLock()
	if err != nil {
		return content{}, err
	}
	defer lock.Close()
	if err := g.checkApprovalPending(); err != nil {
		return content{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	switch name {
	case "screenshot":
		g.timing.begin()
		data, frame, err := g.capture(ctx, args["original"] == 1)
		if err != nil {
			return content{}, err
		}
		if g.frame != nil {
			*g.frame = frame
		}
		g.timing.ready(len(data))
		return content{Type: "image", MIMEType: "image/png", Data: data}, nil
	case "tap", "swipe", "drag", "long_press", "double_tap", "two_finger":
		mapped, err := g.screenActions(ctx, name, parsedArguments{numbers: args})
		if err != nil {
			return content{}, err
		}
		args = mapped.numbers
		switch name {
		case "tap":
			return g.systemInput(ctx, "tap", args["x"], args["y"])
		case "two_finger":
			before, err := g.systemForeground(ctx)
			if err != nil {
				return content{}, err
			}
			release, err := g.yieldDock(ctx, args["x1"], args["y1"], args["x2"], args["y2"], args["x3"], args["y3"], args["x4"], args["y4"])
			if err != nil {
				return content{}, err
			}
			defer release()
			if err = g.checkFrame(ctx); err != nil {
				return content{}, err
			}
			if after, e := g.systemForeground(ctx); e != nil || before != after {
				return content{}, fmt.Errorf("guest window changed before two-finger gesture")
			}
			if args["duration_ms"] == 0 {
				args["duration_ms"] = 450
			}
			result, err := g.systemTwoFinger(ctx, args)
			if err == nil {
				g.publishSystemInputCue("swipe", args["x1"], args["y1"], args["x2"], args["y2"], args["duration_ms"])
			}
			return result, err
		case "double_tap":
			before, e := g.systemForeground(ctx)
			if e != nil {
				return content{}, e
			}
			if _, e = g.systemInputInWindow(ctx, before, "tap", args["x"], args["y"]); e != nil {
				return content{}, e
			}
			select {
			case <-ctx.Done():
				return content{}, ctx.Err()
			case <-time.After(55 * time.Millisecond):
			}
			return g.systemInputInWindow(ctx, before, "tap", args["x"], args["y"])
		case "long_press":
			duration := args["duration_ms"]
			if duration == 0 {
				duration = 900
			}
			return g.systemInput(ctx, "swipe", args["x"], args["y"], args["x"], args["y"], duration)
		case "drag":
			duration := args["duration_ms"]
			if duration == 0 {
				duration = 1500
			}
			return g.systemInput(ctx, "draganddrop", args["x1"], args["y1"], args["x2"], args["y2"], duration)
		}
		duration := args["duration_ms"]
		if duration == 0 {
			duration = 300
		}
		return g.systemInput(ctx, "swipe", args["x1"], args["y1"], args["x2"], args["y2"], duration)
	case "key":
		return g.systemInput(ctx, "keyevent", args["keycode"])
	case "input_text":
		return g.inputText(ctx, text)
	case "ui_dump":
		tree, err := g.dumpUI(ctx)
		if err != nil || g.frame == nil {
			return tree, err
		}
		return g.mapUI(tree)
	default:
		return content{}, fmt.Errorf("unknown tool %q", name)
	}
}

func (g guest) dumpUI(ctx context.Context) (content, error) {
	if tree, handled, err := g.accessibility(ctx, "dump"); handled {
		if err != nil {
			return content{}, err
		}
		return hierarchyContent([]byte(tree), "accessibility service")
	}
	accessibilityCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	result, err := g.dumpAccessibility(accessibilityCtx)
	if err == nil {
		return result, nil
	}
	data, fallbackErr := g.run(ctx, maxXML, "dumpsys", "activity", "top")
	if fallbackErr != nil {
		return content{}, fmt.Errorf("accessibility hierarchy unavailable (%v); activity hierarchy unavailable (%v)", err, fallbackErr)
	}
	hierarchy := activityHierarchy(string(data))
	if hierarchy == "" {
		return content{}, fmt.Errorf("accessibility hierarchy unavailable (%v); no activity View Hierarchy section found", err)
	}
	return content{Type: "text", Text: "Fallback activity View Hierarchy\n" + hierarchy}, nil
}

func activityHierarchy(output string) string {
	const viewLimit = 24 * 1024
	var hierarchy strings.Builder
	headingIndent := -1
	for _, line := range strings.Split(output, "\n") {
		trimmed := strings.TrimSpace(line)
		if trimmed == "" {
			continue
		}
		indent := len(line) - len(strings.TrimLeft(line, " \t"))
		if trimmed == "View Hierarchy:" {
			headingIndent = indent
		} else if headingIndent < 0 || indent <= headingIndent {
			headingIndent = -1
			continue
		}
		if hierarchy.Len()+len(line)+1 > viewLimit {
			remaining := viewLimit - hierarchy.Len()
			for remaining > 0 && remaining < len(line) && !utf8.RuneStart(line[remaining]) {
				remaining--
			}
			hierarchy.WriteString(line[:remaining])
			hierarchy.WriteString("\n[truncated]")
			break
		}
		hierarchy.WriteString(line)
		hierarchy.WriteByte('\n')
	}
	return hierarchy.String()
}

func (g guest) dumpAccessibility(ctx context.Context) (content, error) {
	dir, err := os.MkdirTemp(g.directory, "ui-")
	if err != nil {
		return content{}, fmt.Errorf("create UI dump directory: %w", err)
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "hierarchy.xml")
	if _, err := g.run(ctx, 4096, "uiautomator", "dump", path); err != nil {
		return content{}, err
	}
	file, err := os.Open(path)
	if err != nil {
		return content{}, fmt.Errorf("open UI hierarchy: %w", err)
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, maxXML+1))
	if err != nil {
		return content{}, err
	}
	if len(data) > maxXML {
		return content{}, fmt.Errorf("UI hierarchy exceeds %d bytes", maxXML)
	}
	return hierarchyContent(data, "uiautomator")
}

func hierarchyContent(data []byte, source string) (content, error) {
	var hierarchy struct {
		XMLName xml.Name `xml:"hierarchy"`
	}
	if err := xml.Unmarshal(data, &hierarchy); err != nil {
		return content{}, fmt.Errorf("%s returned invalid hierarchy XML: %w", source, err)
	}
	return content{Type: "text", Text: string(data)}, nil
}

type limitedBuffer struct {
	buffer   bytes.Buffer
	limit    int
	exceeded bool
}

func (b *limitedBuffer) Write(data []byte) (int, error) {
	available := b.limit - b.buffer.Len()
	if len(data) > available {
		b.exceeded = true
		b.buffer.Write(data[:available])
		return len(data), nil
	}
	return b.buffer.Write(data)
}

func runAndroid(ctx context.Context, limit int, name string, args ...string) ([]byte, error) {
	var dex string
	if name == "app_process" {
		if len(args) != 13 || args[1] != "/system/bin" || args[2] != "ai.agentos.systemtouch.SystemTouch" ||
			filepath.Dir(filepath.Dir(args[0])) != guestDirectory || filepath.Base(args[0]) != "classes.dex" ||
			!strings.HasPrefix(filepath.Base(filepath.Dir(args[0])), ".systemtouch-") || strings.ContainsAny(args[0], ":\r\n") || filepath.Clean(args[0]) != args[0] {
			return nil, fmt.Errorf("invalid guest gesture helper")
		}
		dex, args = args[0], args[1:]
	}
	cmd := exec.CommandContext(ctx, "/system/bin/"+name, args...)
	cmd.WaitDelay = time.Second
	for _, value := range os.Environ() {
		if !strings.HasPrefix(value, "LD_") && !strings.HasPrefix(value, "PATH=") && !strings.HasPrefix(value, "CLASSPATH=") {
			cmd.Env = append(cmd.Env, value)
		}
	}
	if dex != "" {
		cmd.Env = append(cmd.Env, "CLASSPATH="+dex)
	}
	cmd.Env = append(cmd.Env,
		"PATH=/system/bin:/system/xbin",
		"LD_LIBRARY_PATH=/apex/com.android.i18n/lib64:/apex/com.android.art/lib64:/apex/com.android.runtime/lib64:/system/lib64",
	)
	stdout := limitedBuffer{limit: limit}
	if name == "screencap" && len(args) == 0 && limit > 0 && limit <= rawLimit {
		stdout.buffer.Grow(limit)
	}
	stderr := limitedBuffer{limit: 4096}
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		if ctx.Err() != nil {
			return nil, fmt.Errorf("%s: %w", name, ctx.Err())
		}
		if detail := strings.TrimSpace(stderr.buffer.String()); detail != "" {
			return nil, fmt.Errorf("%s: %w: %s", name, err, detail)
		}
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	if stdout.exceeded {
		return nil, fmt.Errorf("%s output exceeds %d bytes", name, limit)
	}
	return stdout.buffer.Bytes(), nil
}
