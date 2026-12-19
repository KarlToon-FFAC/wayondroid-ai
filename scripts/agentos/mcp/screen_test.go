package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"image"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestTransparentScreenRoundTrip(t *testing.T) {
	dir := t.TempDir()
	write := func(file, value string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, file), []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	write(".guest", "")
	write("display.size", "576 1280")
	raw := make([]byte, 16+576*1280*4)
	for i, n := range []uint32{576, 1280, 1, 1} {
		binary.LittleEndian.PutUint32(raw[4*i:], n)
	}
	for i := 19; i < len(raw); i += 4 {
		raw[i] = 255
	}
	commands := []string{}
	rawCalls := 0
	g := guest{directory: dir, a11yDirectory: dir, frame: &screenFrame{}, run: func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "screencap":
			if len(args) != 0 {
				t.Fatal("unexpected PNG recapture")
			}
			rawCalls++
			return raw, nil
		case "cmd":
			commands = append(commands, strings.Join(args, " "))
			return nil, nil
		}
		return nil, fmt.Errorf("unexpected %s", name)
	}}
	ctx := context.Background()
	shot, err := g.call(ctx, "screenshot", nil)
	if err != nil {
		t.Fatal(err)
	}
	data, err := base64.StdEncoding.DecodeString(shot.Data)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := png.DecodeConfig(bytes.NewReader(data))
	if err != nil || rawCalls != 1 || cfg.Width != 432 || cfg.Height != 960 {
		t.Fatalf("capture %v %v", cfg, err)
	}
	_, err = g.call(ctx, "tap", map[string]int{"x": 431, "y": 959})
	if err != nil {
		t.Fatal(err)
	}
	_, err = g.call(ctx, "swipe", map[string]int{"x1": 216, "y1": 480, "x2": 0, "y2": 0, "duration_ms": 350})
	if err != nil {
		t.Fatal(err)
	}
	if len(commands) != 2 || commands[0] != "input tap 575 1279" || commands[1] != "input swipe 288 640 0 0 350" {
		t.Fatalf("wrong injected points: %v", commands)
	}
	write("display.size", "1280 576")
	if _, err = g.call(ctx, "tap", map[string]int{"x": 30, "y": 200}); err == nil || len(commands) != 2 {
		t.Fatal("stale frame accepted")
	}
	if _, err = g.mapUI(content{Type: "text", Text: `<hierarchy width="1280" height="576"><node bounds="[12,20][20,28]"/></hierarchy>`}); err != nil {
		t.Fatal(err)
	}
	if _, err = g.call(ctx, "tap", map[string]int{"x": 959, "y": 431}); err != nil || len(commands) != 3 || commands[2] != "input tap 1279 575" {
		t.Fatalf("new orientation: %v %v", commands, err)
	}
}

func TestRawLayoutFallback(t *testing.T) {
	var pngData bytes.Buffer
	if err := png.Encode(&pngData, image.NewRGBA(image.Rect(0, 0, 1200, 600))); err != nil {
		t.Fatal(err)
	}
	g := guest{a11yDirectory: t.TempDir()}
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte("1200 600"), 0600); err != nil {
		t.Fatal(err)
	}
	calls := 0
	g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		calls++
		if len(args) == 0 {
			return []byte("bad raw header"), nil
		}
		return pngData.Bytes(), nil
	}
	_, frame, err := g.capture(context.Background(), false)
	if err != nil || calls != 2 || frame.view != image.Pt(960, 480) {
		t.Fatalf("fallback: %v, %v", frame, err)
	}
}
