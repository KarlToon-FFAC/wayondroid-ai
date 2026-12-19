package main

import (
	"context"
	"encoding/json"
	"errors"
	"image"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestSystemInputDispatchAndCue(t *testing.T) {
	for _, test := range []struct {
		action string
		values []int
		want   systemInputCue
	}{
		{"tap", []int{34, 56}, systemInputCue{Action: "tap", X1: 34, Y1: 56, X2: 34, Y2: 56}},
		{"swipe", []int{11, 22, 11, 22, 800}, systemInputCue{Action: "swipe", X1: 11, Y1: 22, X2: 11, Y2: 22, DurationMS: 800}},
		{"draganddrop", []int{11, 22, 33, 44, 1000}, systemInputCue{Action: "draganddrop", X1: 11, Y1: 22, X2: 33, Y2: 44, DurationMS: 1000}},
		{"keyevent", []int{4}, systemInputCue{Action: "keyevent", X1: 4}},
		{"keyevent", []int{66}, systemInputCue{}},
	} {
		t.Run(test.action, func(t *testing.T) {
			dir := t.TempDir()
			path := filepath.Join(dir, "system_input.cue")
			frame := fullPreview(image.Pt(720, 1280))
			frame.rotation = 2
			var command string
			g := guest{a11yDirectory: dir, frame: &frame, run: func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
				assertToolRequestAbsent(t, path)
				command = name + " " + strings.Join(args, " ")
				return nil, nil
			}}
			started := time.Now().UnixMilli()
			result, err := g.systemInput(context.Background(), test.action, test.values...)
			if err != nil || result.Text != "OK" || !strings.HasPrefix(command, "cmd input -d 0 "+test.action+" ") {
				t.Fatalf("system input result %v, %v, command %s", result, err, command)
			}
			if test.want.Action == "" {
				assertToolRequestAbsent(t, path)
				return
			}
			raw, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			var actual systemInputCue
			if err := json.Unmarshal(raw, &actual); err != nil || !isToolHexID(actual.ID) || actual.At < started || actual.At > time.Now().UnixMilli() ||
				actual.Rotation == nil || *actual.Rotation != 2 {
				t.Fatalf("invalid gesture cue %s, %v", raw, err)
			}
			actual.At, actual.ID, actual.Rotation = 0, "", nil
			if !reflect.DeepEqual(actual, test.want) {
				t.Fatalf("wrong gesture cue %+v, want %+v", actual, test.want)
			}
		})
	}
}

func TestSystemInputRejectsUnsupportedCallsAndFailedDispatch(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "system_input.cue")
	var calls int
	g := guest{a11yDirectory: dir, run: func(_ context.Context, _ int, _ string, _ ...string) ([]byte, error) {
		calls++
		return nil, errors.New("synthetic input failure")
	}}
	for _, test := range []struct {
		action string
		values []int
	}{
		{"text", []int{1}},
		{"tap", []int{10}},
		{"tap", []int{-1, 0}},
		{"keyevent", []int{305}},
		{"swipe", []int{0, 0, 0, 0, 5001}},
	} {
		if _, err := g.systemInput(context.Background(), test.action, test.values...); err == nil || calls != 0 {
			t.Fatalf("unsupported %s %v reached the Android command", test.action, test.values)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := g.systemInput(ctx, "tap", 10, 20); !errors.Is(err, context.Canceled) || calls != 0 {
		t.Fatalf("canceled action reached the Android command: %v", err)
	}
	if _, err := g.systemInput(context.Background(), "tap", 10, 20); err == nil || calls != 1 {
		t.Fatalf("expected one unsuccessful injection: %v, calls=%d", err, calls)
	}
	assertToolRequestAbsent(t, path)
	g.run = func(_ context.Context, _ int, _ string, _ ...string) ([]byte, error) {
		return []byte("Error: rejected"), nil
	}
	if _, err := g.systemInput(context.Background(), "tap", 10, 20); err == nil {
		t.Fatal("unexpected Android command output was accepted")
	}
	assertToolRequestAbsent(t, path)
}

func TestSystemDisplayGeometryUsesDefaultDisplayAndLogicalRotation(t *testing.T) {
	const windows = `WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
  Display: mDisplayId=1 (organized)
    init=800x600 cur=800x600 app=800x600
    DisplayRotation
      mRotation=1
  Display: mDisplayId=0 (organized)
    init=720x1600 320dpi cur=1600x720 app=1600x688
    DisplayRotation
      mRotation=3 mDeferredRotationPauseCount=0
  Display: mDisplayId=2
    init=1000x1000 cur=1000x1000 app=1000x1000
    DisplayRotation
      mRotation=0`
	if size, angle := systemDisplayGeometry(windows); size != image.Pt(1600, 720) || angle != 3 {
		t.Fatalf("wrong default display geometry: %v, %d", size, angle)
	}
	for _, data := range []string{
		strings.Replace(windows, "mDisplayId=0", "mDisplayId=5", 1),
		strings.Replace(windows, "mRotation=3", "mRotation=unknown", 1),
		strings.Replace(windows, "cur=1600x720", "cur=0x720", 1),
	} {
		if size, angle := systemDisplayGeometry(data); size != (image.Point{}) || angle != -1 {
			t.Fatalf("accepted unknown default display geometry: %v, %d", size, angle)
		}
	}
}
