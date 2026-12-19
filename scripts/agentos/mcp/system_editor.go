package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

const systemEditor = "ai.agentos.console/.SystemEditorService"
const restoreMarker = ".editor-restore"

var focusedWindow = regexp.MustCompile("(?m)^[ \\t]*mCurrentFocus=Window\\{[0-9a-fA-F]+ u0 ([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)*)/[a-zA-Z0-9_.$]+[}]\\s*$")
var keyboardID = regexp.MustCompile("^[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)*/[a-zA-Z0-9_.$]+$")

// Only use the focused application window. A resumed activity behind a
// system dialog or lock screen is not a substitute for input focus.
func (g guest) systemForeground(ctx context.Context) (string, error) {
	win, _, err := g.systemWindow(ctx)
	return win, err
}

func (g guest) systemWindow(ctx context.Context) (string, string, error) {
	data, err := g.run(ctx, 2<<20, "dumpsys", "window", "displays")
	if err != nil {
		return "", "", fmt.Errorf("guest window manager is unavailable")
	}
	if strings.Count(string(data), "mCurrentFocus=") != 1 {
		return "", "", fmt.Errorf("no unique focused guest window")
	}
	m := focusedWindow.FindSubmatch(data)
	if m == nil {
		return "", "", fmt.Errorf("focus a guest application window first")
	}
	pkg := string(m[1])
	switch pkg {
	case "android", "com.android.systemui", "com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller", "com.google.android.packageinstaller", "ai.agentos.console":
		return "", "", fmt.Errorf("this operation requires an ordinary foreground application")
	}
	return strings.TrimSpace(string(m[0])), pkg, nil
}

func (g guest) keyboardSetting(ctx context.Context, key string) (string, error) {
	data, err := g.run(ctx, 16384, "settings", "--user", "0", "get", "secure", key)
	if err != nil {
		return "", fmt.Errorf("cannot read the guest keyboard selection")
	}
	value := strings.TrimSpace(string(data))
	if value == "null" || value == "" || (key == "default_input_method" && !keyboardID.MatchString(value)) {
		return "", fmt.Errorf("guest has no verifiable keyboard selection")
	}
	return value, nil
}

func keyboardEnabled(list, id string) bool {
	for _, field := range strings.Split(list, ":") {
		name, _, _ := strings.Cut(field, ";")
		if name == id {
			return true
		}
	}
	return false
}

func (g guest) ime(ctx context.Context, action, id string) error {
	if _, err := g.run(ctx, 4096, "ime", action, "--user", "0", id); err != nil {
		return fmt.Errorf("guest system keyboard %s failed", action)
	}
	return nil
}

// Recover an interrupted switch on the next MCP launch as well as on normal
// completion. Never switch over a keyboard chosen by the user in the meantime.
func (g guest) restoreKeyboard() error {
	path := filepath.Join(g.directory, restoreMarker)
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("cannot open guest keyboard recovery record")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() < 3 || info.Size() > 512 {
		return fmt.Errorf("invalid keyboard recovery record")
	}
	raw := make([]byte, info.Size())
	if _, err = f.ReadAt(raw, 0); err != nil {
		return err
	}
	previous, wasEnabled, _ := strings.Cut(string(raw), "\n")
	if !keyboardID.MatchString(previous) || previous == systemEditor || (wasEnabled != "true" && wasEnabled != "false") {
		return fmt.Errorf("invalid saved keyboard")
	}
	g.clearEditorRequest()
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	current, err := g.keyboardSetting(ctx, "default_input_method")
	if err != nil {
		return err
	}
	if current == systemEditor {
		if err = g.ime(ctx, "set", previous); err != nil {
			return err
		}
		current, err = g.keyboardSetting(ctx, "default_input_method")
		if err != nil || current == systemEditor {
			return fmt.Errorf("original keyboard not restored")
		}
	}
	if wasEnabled == "false" {
		if err = g.ime(ctx, "disable", systemEditor); err != nil {
			return err
		}
	}
	return os.Remove(path)
}

func (g guest) clearEditorRequest() {
	if g.a11yDirectory == "" {
		return
	}
	for _, ext := range []string{"request", "claimed", "response"} {
		_ = os.Remove(filepath.Join(g.a11yDirectory, "system_editor."+ext))
	}
}

func (g guest) queueEditorRequest(data string) error {
	info, err := os.Lstat(g.a11yDirectory)
	if err != nil || !info.IsDir() {
		return fmt.Errorf("AgentOS system editor is not installed")
	}
	owner, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return fmt.Errorf("guest editor directory unavailable")
	}
	f, err := os.CreateTemp(g.a11yDirectory, ".editor-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if _, err = f.WriteString(data); err != nil {
		return err
	}
	if err = f.Chown(int(owner.Uid), int(owner.Gid)); err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), filepath.Join(g.a11yDirectory, "system_editor.request"))
}

func (g guest) inputText(ctx context.Context, text string) (result content, err error) {
	if !validDirectText(text) || text == "" || utf8.RuneCountInString(text) > 16000 {
		return content{}, fmt.Errorf("text must contain 1–16000 Unicode characters and only supported control characters")
	}
	if err = g.restoreKeyboard(); err != nil {
		return content{}, err
	}
	win, pkg, err := g.systemWindow(ctx)
	if err != nil {
		return content{}, err
	}
	previous, err := g.keyboardSetting(ctx, "default_input_method")
	if err != nil {
		return content{}, err
	}
	enabled, err := g.keyboardSetting(ctx, "enabled_input_methods")
	if err != nil {
		return content{}, err
	}
	if previous == systemEditor || !keyboardEnabled(enabled, previous) {
		return content{}, fmt.Errorf("select the regular guest keyboard first")
	}
	id, err := requestID()
	if err != nil {
		return content{}, err
	}
	wasEnabled := keyboardEnabled(enabled, systemEditor)
	rollback := filepath.Join(g.directory, restoreMarker)
	recovery, err := os.OpenFile(rollback, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return content{}, fmt.Errorf("cannot save the original guest keyboard")
	}
	_, saveErr := fmt.Fprintf(recovery, "%s\n%t", previous, wasEnabled)
	if closeErr := recovery.Close(); saveErr != nil || closeErr != nil {
		os.Remove(rollback)
		return content{}, fmt.Errorf("cannot save the original guest keyboard")
	}
	defer func() {
		if restoreErr := g.restoreKeyboard(); restoreErr != nil {
			err = fmt.Errorf("guest keyboard restoration failed; inspect the field before retrying: %w", restoreErr)
		}
	}()
	if !wasEnabled {
		if err = g.ime(ctx, "enable", systemEditor); err != nil {
			return content{}, err
		}
	}
	if current, e := g.systemForeground(ctx); e != nil || current != win {
		return content{}, fmt.Errorf("guest focus changed before text entry")
	}
	if current, e := g.keyboardSetting(ctx, "default_input_method"); e != nil || current != previous {
		return content{}, fmt.Errorf("guest keyboard changed before text entry")
	}
	if err = g.checkApprovalPending(); err != nil {
		return content{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	g.clearEditorRequest()
	data := fmt.Sprintf("%s\n%d\n%s\n%s\n", id, deadline.UnixMilli(), pkg, base64.StdEncoding.EncodeToString([]byte(text)))
	if err = g.queueEditorRequest(data); err != nil {
		return content{}, err
	}
	if err = g.ime(ctx, "set", systemEditor); err != nil {
		return content{}, err
	}
	ticker := time.NewTicker(50 * time.Millisecond)
	defer ticker.Stop()
	nextCheck := time.Now().Add(200 * time.Millisecond)
	response := filepath.Join(g.a11yDirectory, "system_editor.response")
	for {
		body, matched, e := readConsoleResponse(response, id, "system editor")
		if e != nil {
			return content{}, e
		}
		if matched {
			if body != "system_editor" {
				return content{}, fmt.Errorf("unexpected system editor response; check the field before retrying")
			}
			if current, e := g.systemForeground(ctx); e != nil || current != win {
				return content{}, fmt.Errorf("guest focus changed; verify text before any retry")
			}
			return content{Type: "text", Text: "System editor verified the whole field. Nothing was submitted."}, nil
		}
		select {
		case <-ctx.Done():
			return content{}, fmt.Errorf("system editor did not confirm text; inspect the field before retrying")
		case <-ticker.C:
			if !time.Now().Before(nextCheck) {
				if current, e := g.systemForeground(ctx); e != nil || current != win {
					return content{}, fmt.Errorf("guest focus changed; inspect before retrying")
				}
				if e := g.checkApprovalPending(); e != nil {
					return content{}, e
				}
				nextCheck = time.Now().Add(200 * time.Millisecond)
			}
		}
	}
}
