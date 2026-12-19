package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"image"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

type slowScreenshotSink struct {
	bytes.Buffer
	status   string
	sawWrite bool
}

func (s *slowScreenshotSink) Write(p []byte) (int, error) {
	if bytes.Contains(p, []byte("image/png")) {
		state, _ := os.ReadFile(s.status)
		s.sawWrite = bytes.Contains(state, []byte(" write "))
		time.Sleep(20 * time.Millisecond)
	}
	return s.Buffer.Write(p)
}

func TestScreenshotTimingThroughEncodedReply(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, ".guest"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	pngBytes := encodePreviewFixture(t, image.NewRGBA(image.Rect(0, 0, 20, 12)))
	dst := &slowScreenshotSink{status: filepath.Join(dir, "screenshot.status")}
	g := guest{directory: dir, a11yDirectory: dir}
	g.run = func(ctx context.Context, limit int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "screencap":
			state, _ := os.ReadFile(dst.status)
			if !bytes.Contains(state, []byte(" capture ")) {
				t.Fatal("no capture phase")
			}
			return pngBytes, nil
		}
		return nil, fmt.Errorf("unexpected command")
	}
	input := strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"screenshot"}}
`)
	if err := serve(context.Background(), input, dst, g); err != nil {
		t.Fatal(err)
	}
	if !dst.sawWrite || !strings.Contains(dst.String(), base64.StdEncoding.EncodeToString(pngBytes)) {
		t.Fatal("missing write phase or changed PNG")
	}
	line, err := os.ReadFile(dst.status)
	if err != nil {
		t.Fatal(err)
	}
	fields := strings.Fields(string(line))
	if len(fields) != 6 || fields[1] != "done" || fields[5] != strconv.Itoa(len(pngBytes)) {
		t.Fatalf("bad timing %q", fields)
	}
	for i, f := range fields {
		if i == 1 {
			continue
		}
		n, err := strconv.ParseInt(f, 10, 64)
		if err != nil || n < 0 || i == 4 && n < 18 {
			t.Fatalf("incorrect timing %q", fields)
		}
	}
}

func TestRawFailureAndFormatProbe(t *testing.T) {
	g := guest{a11yDirectory: t.TempDir(), timing: &captureTiming{}}
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte("1000 500 0"), 0600); err != nil {
		t.Fatal(err)
	}
	frame := encodePreviewFixture(t, image.NewRGBA(image.Rect(0, 0, 1000, 500)))
	calls := 0
	g.run = func(context.Context, int, string, ...string) ([]byte, error) {
		calls++
		return nil, context.DeadlineExceeded
	}
	if _, _, err := g.capture(context.Background(), false); err == nil || calls != 1 {
		t.Fatal("retried failed GPU readback")
	}
	g.run = func(_ context.Context, limit int, name string, args ...string) ([]byte, error) {
		calls++
		if calls == 2 && (limit != 2000016 || len(args) != 0) {
			t.Fatal("did not request expected raw size")
		}
		if calls > 2 && len(args) == 0 {
			t.Fatal("repeated unsupported format probe")
		}
		return frame, nil
	}
	for i := 0; i < 2; i++ {
		if _, _, err := g.capture(context.Background(), false); err != nil {
			t.Fatal(err)
		}
	}
	if calls != 3 {
		t.Fatalf("excess readbacks: %d", calls)
	}
	var b [20]byte
	for i, v := range []uint32{1, 1, 2, 1} {
		binary.LittleEndian.PutUint32(b[4*i:], v)
	}
	b[16] = 88
	if image := rawScreen(b[:]); image == nil || image.Pix[0] != 88 || image.Pix[3] != 255 {
		t.Fatal("invalid RGBX conversion")
	}
}
