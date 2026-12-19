package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestOriginalScreenshotIsOptIn(t *testing.T) {
	tool := findTool("screenshot")
	for _, bad := range []string{`{"original":"true"}`, `{"original":1}`, `{"original":null}`} {
		if _, err := tool.parseArguments(json.RawMessage(bad)); err == nil {
			t.Fatal("accepted invalid flag")
		}
	}
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, ".guest"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	geometry := filepath.Join(dir, "display.size")
	if err := os.WriteFile(geometry, []byte("576 1280 0"), 0600); err != nil {
		t.Fatal(err)
	}
	original := encodePreviewFixture(t, screenshotTestUI(576, 1280))
	var taps []string
	g := guest{directory: dir, a11yDirectory: dir, frame: &screenFrame{}, run: func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "screencap":
			if len(args) == 0 {
				return nil, fmt.Errorf("raw unavailable")
			}
			return original, nil
		case "cmd":
			taps = append(taps, strings.Join(args, " "))
			return nil, nil
		}
		return nil, fmt.Errorf("unexpected command")
	}}
	initialized := true
	call := func(tool, args string) toolResult {
		msg := fmt.Sprintf(`{"jsonrpc":"2.0","method":"tools/call","id":1,"params":{"name":"%s","arguments":%s}}`, tool, args)
		r := handle(context.Background(), []byte(msg), g, &initialized)
		if r.Error != nil {
			t.Fatal(r.Error)
		}
		return r.Result.(toolResult)
	}
	for _, args := range []string{"{}", `{"original":true}`, `{"original":false}`, `{"original":true}`, "{}"} {
		result := call("screenshot", args)
		if result.IsError {
			t.Fatal(result.Content[0].Text)
		}
		data, err := base64.StdEncoding.DecodeString(result.Content[0].Data)
		native := strings.Contains(args, "true")
		if err != nil || bytes.Equal(data, original) != native {
			t.Fatalf("unexpected original mode: %v %v", args, err)
		}
		_, err = g.mapUI(content{Type: "text", Text: `<hierarchy width="576" height="1280" rotation="0"><node bounds="[0,0][576,1280]"/></hierarchy>`})
		want := image.Pt(432, 960)
		if native {
			want = image.Pt(576, 1280)
		}
		if err != nil || g.frame.view != want {
			t.Fatalf("wrong geometry %+v", g.frame)
		}
		if r := call("tap", fmt.Sprintf(`{"x":%d,"y":%d}`, want.X-1, want.Y-1)); r.IsError || taps[len(taps)-1] != "input tap 575 1279" {
			t.Fatalf("wrong tap %v", taps)
		}
	}
	if err := os.WriteFile(geometry, []byte("576 1280 2"), 0600); err != nil {
		t.Fatal(err)
	}
	if r := call("tap", `{"x":1,"y":1}`); !r.IsError || len(taps) != 5 {
		t.Fatal("undetected half-turn")
	}
}
