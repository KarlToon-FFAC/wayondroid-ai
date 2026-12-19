package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image"
	"image/png"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func TestGuestGuard(t *testing.T) {
	marker := filepath.Join(t.TempDir(), ".guest")
	product := "host"
	called := false
	g := guest{directory: filepath.Dir(marker), run: func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		called = true
		if name != "getprop" || !reflect.DeepEqual(args, []string{"ro.product.name"}) {
			t.Fatalf("unexpected command %s %v", name, args)
		}
		return []byte(product + "\n"), nil
	}}
	if err := g.check(context.Background()); err == nil || called {
		t.Fatal("missing marker must refuse before running getprop")
	}
	if err := os.WriteFile(marker, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := g.check(context.Background()); err == nil || !called {
		t.Fatal("unexpected product must refuse after running getprop")
	}
	product = guestProduct
	if err := g.check(context.Background()); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(marker); err != nil {
		t.Fatal(err)
	}
	called = false
	if _, err := g.call(context.Background(), "tap", nil); err == nil || called {
		t.Fatal("removing the marker must block subsequent tool calls")
	}
}

func TestStdioTools(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, ".guest"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	var frame bytes.Buffer
	if err := png.Encode(&frame, image.NewRGBA(image.Rect(0, 0, 16, 16))); err != nil {
		t.Fatal(err)
	}
	var inputCommands [][]string
	g := guest{directory: dir, run: func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "screencap":
			return frame.Bytes(), nil
		case "cmd":
			inputCommands = append(inputCommands, args)
			return nil, nil
		case "uiautomator":
			return nil, errors.New("signal: aborted")
		case "dumpsys":
			return []byte("  unrelated\n    View Hierarchy:\n      DecorView\n        TextView\n    Other:\n      hidden\n"), nil
		default:
			t.Fatalf("unexpected command %s %v", name, args)
			return nil, nil
		}
	}}
	input := strings.NewReader(`{"jsonrpc":"2.0","id":"pre","method":"tools/list"}
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/list"}
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"screenshot"}}
{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"tap","arguments":{"x":0,"y":12}}}
{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"swipe","arguments":{"x1":0,"y1":2,"x2":3,"y2":4}}}
{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"key","arguments":{"keycode":4}}}
{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"ui_dump"}}
{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"tap","arguments":{"x":1,"y":null}}}
{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"key","arguments":{"keycode":"4; reboot"}}}
`)
	var output bytes.Buffer
	if err := serve(context.Background(), input, &output, g); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(output.String()), "\n")
	if len(lines) != 10 {
		t.Fatalf("expected 10 responses, got %d", len(lines))
	}
	for _, line := range lines {
		if !json.Valid([]byte(line)) {
			t.Fatalf("invalid JSON-RPC line: %s", line)
		}
	}
	for _, expect := range []string{
		`"id":"pre","error":{"code":-32002`,
		`"protocolVersion":"2025-06-18"`,
		`"mimeType":"image/png"`,
		base64.StdEncoding.EncodeToString(frame.Bytes()),
		`Fallback activity View Hierarchy\n    View Hierarchy:\n      DecorView\n        TextView\n`,
		`"id":8,"error":{"code":-32602`,
		`"id":9,"error":{"code":-32602`,
	} {
		if !strings.Contains(output.String(), expect) {
			t.Errorf("missing response fragment %q", expect)
		}
	}
	if strings.Contains(output.String(), "hidden") {
		t.Error("fallback returned data outside the view hierarchy")
	}
	expectedCommands := [][]string{
		{"input", "-d", "0", "tap", "0", "12"},
		{"input", "-d", "0", "swipe", "0", "2", "3", "4", "300"},
		{"input", "-d", "0", "keyevent", "4"},
	}
	if !reflect.DeepEqual(inputCommands, expectedCommands) {
		t.Errorf("input commands: got %v, want %v", inputCommands, expectedCommands)
	}
}
