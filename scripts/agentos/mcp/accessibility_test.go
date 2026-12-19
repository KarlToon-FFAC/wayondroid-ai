package main

import (
	"context"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestAccessibilityBackend(t *testing.T) {
	g := accessibilityFixture(t)
	for _, test := range []struct {
		name, command, reply, expected string
		args                           map[string]int
	}{
		{"tap", "tap 12 34", "", "OK", map[string]int{"x": 12, "y": 34}},
		{"swipe", "swipe 1 2 3 4 300", "", "OK", map[string]int{"x1": 1, "y1": 2, "x2": 3, "y2": 4}},
		{"key", "key 4", "", "OK", map[string]int{"keycode": 4}},
		{"ui_dump", "dump", "<hierarchy><node/></hierarchy>", "<hierarchy><node/></hierarchy>", nil},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			responsePath := filepath.Join(g.a11yDirectory, "a11y.response")
			if err := os.WriteFile(responsePath, []byte("OK\nold-id\nold body"), 0600); err != nil {
				t.Fatal(err)
			}
			replied := make(chan error, 1)
			go func() {
				ticker := time.NewTicker(10 * time.Millisecond)
				defer ticker.Stop()
				requestPath := filepath.Join(g.a11yDirectory, "a11y.request")
				for {
					select {
					case <-ctx.Done():
						replied <- ctx.Err()
						return
					case <-ticker.C:
					}
					data, err := os.ReadFile(requestPath)
					if os.IsNotExist(err) {
						continue
					}
					if err != nil {
						replied <- err
						return
					}
					lines := strings.Split(string(data), "\n")
					if len(lines) != 3 || lines[0] != test.command || len(lines[1]) != 32 {
						replied <- fmt.Errorf("invalid request %q", data)
						return
					}
					replied <- writeConsoleRequest(responsePath, "OK\n"+lines[1]+"\n"+test.reply)
					return
				}
			}()
			result, err := g.call(ctx, test.name, test.args)
			if replyErr := <-replied; replyErr != nil {
				t.Fatal(replyErr)
			}
			if err != nil || result.Text != test.expected {
				t.Fatalf("result %q err %v", result.Text, err)
			}
		})
	}
}

func TestAccessibilityTimeoutNeverFallsBack(t *testing.T) {
	g := accessibilityFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	_, err := g.call(ctx, "tap", map[string]int{"x": 1, "y": 2})
	if err == nil || !strings.Contains(err.Error(), "already have been delivered") {
		t.Fatalf("expected ambiguous delivery timeout, got %v", err)
	}
	if _, err := os.Lstat(filepath.Join(g.a11yDirectory, "a11y.request")); !os.IsNotExist(err) {
		t.Fatalf("timed-out request was left queued: %v", err)
	}
}

func TestInputTextUsesFocusedFieldAccessibilityAndPreservesUnicode(t *testing.T) {
	g := accessibilityFixture(t)
	want := "你好，世界 🌏\nsecond line\tשלום"
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	responsePath := filepath.Join(g.a11yDirectory, "a11y.response")
	replied := make(chan error, 1)
	go func() {
		ticker := time.NewTicker(10 * time.Millisecond)
		defer ticker.Stop()
		requestPath := filepath.Join(g.a11yDirectory, "a11y.request")
		for {
			select {
			case <-ctx.Done():
				replied <- ctx.Err()
				return
			case <-ticker.C:
			}
			data, err := os.ReadFile(requestPath)
			if os.IsNotExist(err) {
				continue
			}
			if err != nil {
				replied <- err
				return
			}
			lines := strings.SplitN(string(data), "\n", 3)
			if len(lines) != 3 || len(lines[1]) != 32 {
				replied <- fmt.Errorf("invalid accessibility request framing")
				return
			}
			encoded := strings.TrimPrefix(lines[0], "text ")
			decoded, decodeErr := base64.StdEncoding.DecodeString(encoded)
			if decodeErr != nil || string(decoded) != want {
				replied <- fmt.Errorf("request did not preserve Unicode text: %v", decodeErr)
				return
			}
			replied <- writeConsoleRequest(responsePath, "OK\n"+lines[1]+"\n")
			return
		}
	}()

	result, err := g.callWithText(ctx, "input_text", nil, want)
	if replyErr := <-replied; replyErr != nil {
		t.Fatal(replyErr)
	}
	if err != nil || result.Text != "Text set in the focused editable field." {
		t.Fatalf("result %q err %v", result.Text, err)
	}
}

func TestInputTextRequiresAccessibilityAndNeverUsesIMEFallback(t *testing.T) {
	g := accessibilityFixture(t)
	stale := time.Now().Add(-time.Minute)
	if err := os.Chtimes(filepath.Join(g.a11yDirectory, "a11y.enabled"), stale, stale); err != nil {
		t.Fatal(err)
	}
	calledInput := false
	g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		if name == "getprop" {
			return []byte(guestProduct), nil
		}
		calledInput = name == "input"
		return nil, nil
	}
	if _, err := g.callWithText(context.Background(), "input_text", nil, "hello 世界"); err == nil {
		t.Fatal("expected direct text to require a fresh accessibility service")
	}
	if calledInput {
		t.Fatal("whole text unexpectedly fell back to keyboard/IME input")
	}
}

func TestStaleAccessibilityMarkerFallsBack(t *testing.T) {
	g := accessibilityFixture(t)
	stale := time.Now().Add(-time.Minute)
	if err := os.Chtimes(filepath.Join(g.a11yDirectory, "a11y.enabled"), stale, stale); err != nil {
		t.Fatal(err)
	}
	cmdCalled := false
	g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		if name == "getprop" {
			return []byte(guestProduct), nil
		}
		cmdCalled = name == "cmd" && strings.Join(args, " ") == "input tap 1 2"
		return nil, nil
	}
	if _, err := g.call(context.Background(), "tap", map[string]int{"x": 1, "y": 2}); err != nil || !cmdCalled {
		t.Fatalf("disabled accessibility did not fall back: %v", err)
	}
}

func accessibilityFixture(t *testing.T) guest {
	t.Helper()
	g := guest{directory: t.TempDir(), a11yDirectory: t.TempDir(), run: func(_ context.Context, _ int, name string, _ ...string) ([]byte, error) {
		if name == "getprop" {
			return []byte(guestProduct), nil
		}
		t.Fatalf("unexpected Android fallback command %q", name)
		return nil, nil
	}}
	for _, path := range []string{filepath.Join(g.directory, ".guest"), filepath.Join(g.a11yDirectory, "a11y.enabled")} {
		if err := os.WriteFile(path, nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	return g
}
