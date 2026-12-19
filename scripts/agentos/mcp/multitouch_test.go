package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func validTwoFingerRequest() map[string]int {
	return map[string]int{
		"x1": 0, "y1": 180, "x2": 50, "y2": 240,
		"x3": 30, "y3": 120, "x4": 90, "y4": 190, "duration_ms": 100,
	}
}

func TestTwoFingerValues(t *testing.T) {
	want := []string{"0", "180", "50", "240", "30", "120", "90", "190", "100"}
	got, err := twoFingerValues(validTwoFingerRequest())
	if err != nil || !reflect.DeepEqual(got, want) {
		t.Fatalf("invalid Android argument order: %v (%v)", got, err)
	}
	for _, change := range []func(map[string]int){
		func(args map[string]int) { delete(args, "x1") },
		func(args map[string]int) { args["x4"] = -1 },
		func(args map[string]int) { args["y1"] = 65_536 },
		func(args map[string]int) { args["duration_ms"] = 99 },
		func(args map[string]int) { args["duration_ms"] = 3001 },
		func(args map[string]int) { args["x3"], args["y3"] = args["x1"], args["y1"] },
	} {
		args := validTwoFingerRequest()
		change(args)
		if _, err := twoFingerValues(args); err == nil {
			t.Fatalf("accepted invalid gesture %v", args)
		}
	}
}

func TestTwoFingerHelperRunsEmbeddedBytesPrivately(t *testing.T) {
	dir := t.TempDir()
	values, err := twoFingerValues(validTwoFingerRequest())
	if err != nil {
		t.Fatal(err)
	}
	compiledHelper := []byte("fixture dex")
	var helperDir string
	g := guest{directory: dir, run: func(_ context.Context, limit int, name string, args ...string) ([]byte, error) {
		if name != "app_process" || limit != 4096 || len(args) != 13 || args[1] != "/system/bin" || args[2] != twoFingerClass {
			t.Fatalf("unexpected Java command %s: %v", name, args)
		}
		helperDir = filepath.Dir(args[0])
		if filepath.Dir(helperDir) != dir || args[3] != filepath.Join(helperDir, "cancel") || !reflect.DeepEqual(args[4:], values) {
			t.Fatalf("unexpected two-finger helper arguments %v", args)
		}
		data, err := os.ReadFile(args[0])
		if err != nil || string(data) != string(compiledHelper) {
			t.Fatalf("helper was not loaded from embedded data: %v %v", data, err)
		}
		for _, path := range []string{helperDir, args[0]} {
			info, err := os.Stat(path)
			if err != nil || info.Mode().Perm()&0077 != 0 {
				t.Fatalf("temporary input helper is not private: %s: %v", path, err)
			}
		}
		return nil, nil
	}}
	if err := g.runTwoFinger(context.Background(), compiledHelper, values); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(helperDir); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("leftover gesture files in %s: %v", helperDir, err)
	}
}

func TestTwoFingerCancellationAllowsHelperToReleaseTouches(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	g := guest{directory: t.TempDir(), run: func(child context.Context, _ int, _ string, args ...string) ([]byte, error) {
		cancel()
		deadline := time.Now().Add(time.Second)
		for time.Now().Before(deadline) {
			if child.Err() != nil {
				t.Fatal("child died before it could finish the gesture")
			}
			if _, err := os.Stat(args[3]); err == nil {
				return nil, nil
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatal("helper did not receive cancellation marker")
		return nil, nil
	}}
	values, err := twoFingerValues(validTwoFingerRequest())
	if err != nil {
		t.Fatal(err)
	}
	if err := g.runTwoFinger(ctx, []byte("fixture dex"), values); !errors.Is(err, context.Canceled) {
		t.Fatalf("want cancellation error, got %v", err)
	}
}
