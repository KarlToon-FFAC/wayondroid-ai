package main

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestRunUIScriptPlan(t *testing.T) {
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":0,"y":10},{"action":"wait","duration_ms":3},{"action":"swipe","x1":1,"y1":2,"x2":3,"y2":4}],"repeat":2,"interval_ms":7}`)
	plan, err := parseScript(args)
	want := []scriptStep{
		{action: "tap", values: []int{0, 10}}, {delay: 3 * time.Millisecond}, {action: "swipe", values: []int{1, 2, 3, 4, 300}},
		{delay: 7 * time.Millisecond},
		{action: "tap", values: []int{0, 10}}, {delay: 3 * time.Millisecond}, {action: "swipe", values: []int{1, 2, 3, 4, 300}},
	}
	if err != nil || !reflect.DeepEqual(plan, want) {
		t.Fatalf("plan %v, want %v, err %v", plan, want, err)
	}
	for _, raw := range []string{
		`{"steps":[]}`,
		`{"steps":[{"action":"key","keycode":4}]}`,
		`{"steps":[{"action":"tap","x":null,"y":0}]}`,
		`{"steps":[{"action":"wait","duration_ms":10,"y":0}]}`,
		`{"steps":[{"action":"wait","duration_ms":5001}]}`,
		`{"steps":[{"action":"tap","x":0,"y":0},{"action":"tap","x":0,"y":0}],"repeat":151}`,
		`{"steps":[{"action":"wait","duration_ms":5000}],"repeat":24,"interval_ms":1}`,
		`{"steps":[{"action":"swipe","x1":0,"y1":0,"x2":10,"y2":10,"duration_ms":5000}],"repeat":25}`,
	} {
		if _, err := parseScript(toolArguments(t, "run_ui_script", raw)); err == nil {
			t.Errorf("accepted invalid plan %s", raw)
		}
	}
}

const scriptForeground = "mCurrentFocus=Window{1234567 u0 com.example/.MainActivity}\n"

func TestRunUIScriptStopsWhenForegroundWindowChanges(t *testing.T) {
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":1,"y":2},{"action":"tap","x":3,"y":4},{"action":"tap","x":5,"y":6}]}`)
	for _, foreground := range []string{
		"mCurrentFocus=Window{1234568 u0 com.example/.SettingsActivity}\n",
		"mCurrentFocus=Window{1234568 u0 com.other/.MainActivity}\n",
		"mCurrentFocus=Window{1234568 u0 com.android.permissioncontroller/.GrantPermissionsActivity}\n",
		"mCurrentFocus=null\n",
	} {
		g := accessibilityFixture(t)
		var commands []string
		g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
			switch name {
			case "getprop":
				return []byte(guestProduct), nil
			case "dumpsys":
				if len(commands) == 0 {
					return []byte(scriptForeground), nil
				}
				return []byte(foreground), nil
			case "cmd":
				commands = append(commands, strings.Join(args, " "))
				return nil, nil
			default:
				return nil, fmt.Errorf("unexpected command %s", name)
			}
		}
		_, err := g.runScript(context.Background(), args)
		if err == nil || !strings.Contains(err.Error(), "after 1 gestures") ||
			!reflect.DeepEqual(commands, []string{"input -d 0 tap 1 2"}) {
			t.Fatalf("incorrect script result for %q: %v, commands %v", foreground, err, commands)
		}
		assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "a11y.request"))
	}
}

func TestRunUIScriptCancelsWait(t *testing.T) {
	g := accessibilityFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	gestures := make(chan string, 2)
	g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "dumpsys":
			return []byte(scriptForeground), nil
		case "cmd":
			gestures <- strings.Join(args, " ")
			return nil, nil
		default:
			return nil, fmt.Errorf("unexpected command %s", name)
		}
	}
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":1,"y":2},{"action":"wait","duration_ms":5000},{"action":"tap","x":3,"y":4}]}`)
	done := make(chan error, 1)
	go func() {
		_, err := g.runScript(ctx, args)
		done <- err
	}()
	select {
	case command := <-gestures:
		if command != "input -d 0 tap 1 2" {
			t.Fatalf("unexpected initial gesture %q", command)
		}
	case <-ctx.Done():
		t.Fatal("first gesture did not finish before cancellation")
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("expected cancellation, got %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("script wait did not cancel promptly")
	}
	if len(gestures) != 0 {
		t.Fatal("script injected another gesture after cancellation")
	}
	assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "a11y.request"))
}

func TestRunUIScriptUsesSystemInputWithWaitsAndRepeats(t *testing.T) {
	g := accessibilityFixture(t)
	if err := os.Remove(filepath.Join(g.a11yDirectory, "a11y.enabled")); err != nil {
		t.Fatal(err)
	}
	var commands []string
	var calls []time.Time
	g.run = func(_ context.Context, _ int, name string, args ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "dumpsys":
			return []byte(scriptForeground), nil
		case "cmd":
			commands = append(commands, strings.Join(args, " "))
			calls = append(calls, time.Now())
			return nil, nil
		default:
			return nil, fmt.Errorf("unexpected command %s", name)
		}
	}
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":1,"y":2},{"action":"wait","duration_ms":10},{"action":"swipe","x1":3,"y1":4,"x2":3,"y2":4,"duration_ms":800}],"repeat":2,"interval_ms":12}`)
	got, err := g.runScript(context.Background(), args)
	want := []string{"input -d 0 tap 1 2", "input -d 0 swipe 3 4 3 4 800", "input -d 0 tap 1 2", "input -d 0 swipe 3 4 3 4 800"}
	if err != nil || got.Text != "Completed 4 guest gestures." || !reflect.DeepEqual(commands, want) {
		t.Fatalf("script got %v, %v with commands %v", got, err, commands)
	}
	if calls[1].Sub(calls[0]) < 10*time.Millisecond || calls[2].Sub(calls[1]) < 12*time.Millisecond || calls[3].Sub(calls[2]) < 10*time.Millisecond {
		t.Fatal("script skipped a wait or interval")
	}
	assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "a11y.request"))
}

func TestRunUIScriptChecksApprovalBeforeEveryGesture(t *testing.T) {
	g := accessibilityFixture(t)
	var count int
	g.run = func(_ context.Context, _ int, name string, _ ...string) ([]byte, error) {
		switch name {
		case "getprop":
			return []byte(guestProduct), nil
		case "dumpsys":
			return []byte(scriptForeground), nil
		case "cmd":
			count++
			return nil, os.WriteFile(filepath.Join(g.a11yDirectory, "approval.request"), nil, 0600)
		default:
			return nil, fmt.Errorf("unexpected command %s", name)
		}
	}
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":1,"y":2},{"action":"tap","x":3,"y":4}]}`)
	if _, err := g.runScript(context.Background(), args); err == nil || !strings.Contains(err.Error(), "approval is pending") || count != 1 {
		t.Fatalf("script did not stop before the next gesture: %v, count=%d", err, count)
	}
}

func TestAnnotateScreenShapesAndValidation(t *testing.T) {
	id := strings.Repeat("a", 32)
	args := toolArguments(t, "annotate_screen", `{"items":[{"kind":"circle","x":0,"y":65535,"radius":1,"color":"#ffaabb"},{"kind":"text","x":5,"y":6,"text":"看这里"},{"kind":"arrow","points":[[1,2],[3,4]]},{"kind":"path","points":[[0,2],[1,3],[2,4]]}]}`)
	payload, err := annotationData(id, args)
	if err != nil {
		t.Fatal(err)
	}
	var data struct {
		ID       string            `json:"id"`
		Duration int               `json:"duration_ms"`
		Items    []json.RawMessage `json:"items"`
	}
	if err := json.Unmarshal(payload, &data); err != nil || data.ID != id || data.Duration != 12000 || len(data.Items) != 4 {
		t.Fatalf("invalid annotation payload %s: %v", payload, err)
	}
	clear, err := annotationData(id, toolArguments(t, "annotate_screen", `{"items":[],"duration_ms":250}`))
	if err != nil || !strings.Contains(string(clear), `"items":[]`) || !strings.Contains(string(clear), `"duration_ms":250`) {
		t.Fatalf("invalid clear request %s: %v", clear, err)
	}
	for _, raw := range []string{
		`{"items":[null]}`,
		`{"items":[{"Kind":"circle","x":1,"y":2,"radius":3}]}`,
		`{"items":[{"kind":"circle","x":null,"y":2,"radius":3}]}`,
		`{"items":[{"kind":"circle","x":1,"y":2,"radius":0}]}`,
		`{"items":[{"kind":"arrow","points":[[1,2],[null,4]]}]}`,
		`{"items":[{"kind":"arrow","points":[[1,2],[3,4],[5,6]]}]}`,
		`{"items":[{"kind":"path","points":[[1,-1],[3,4]]}]}`,
		`{"items":[{"kind":"text","x":5,"y":6,"text":"\u001b \n"}]}`,
		`{"items":[{"kind":"text","x":5,"y":6,"text":"good","color":""}]}`,
		`{"items":[{"kind":"text","x":5,"y":6,"text":"good","color":"red"}]}`,
	} {
		if _, err := annotationData(id, toolArguments(t, "annotate_screen", raw)); err == nil {
			t.Errorf("accepted invalid annotation %s", raw)
		}
	}
}

func TestAnnotateScreenWaitsForMatchingResponse(t *testing.T) {
	g := accessibilityFixture(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	request := filepath.Join(g.a11yDirectory, "annotation.request")
	reply := filepath.Join(g.a11yDirectory, "annotation.response")
	args := toolArguments(t, "annotate_screen", `{"items":[]}`)
	if err := os.WriteFile(reply, []byte("old-id\nOK\n"), 0600); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		result, err := g.annotate(ctx, args)
		if err == nil && result.Text != "OK" {
			err = fmt.Errorf("unexpected response %q", result.Text)
		}
		done <- err
	}()

	var data struct{ ID string }
	if err := json.Unmarshal([]byte(waitToolRequest(t, ctx, request, "")), &data); err != nil || !isToolHexID(data.ID) {
		t.Fatalf("invalid request ID %q: %v", data.ID, err)
	}
	if err := writeConsoleRequest(reply, data.ID+"\nOK\n"); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("annotation ignored matching response")
	}
	assertToolRequestAbsent(t, request)
}

func TestAnnotateScreenCancellationAndMalformedResponse(t *testing.T) {
	g := accessibilityFixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := g.annotate(ctx, toolArguments(t, "annotate_screen", `{"items":[]}`)); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected cancellation, got %v", err)
	}
	assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "annotation.request"))

	reply := filepath.Join(g.a11yDirectory, "annotation.response")
	if err := os.Mkdir(reply, 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := readAnnotationResponse(reply, "id"); err == nil {
		t.Fatal("annotation accepted a non-regular response")
	}
	if err := os.Remove(reply); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(reply, []byte("id\nOK"+strings.Repeat(" ", 300)), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := readAnnotationResponse(reply, "id"); err == nil {
		t.Fatal("annotation accepted an oversized response")
	}
}

func TestNewOverlayToolsRespectApproval(t *testing.T) {
	g := accessibilityFixture(t)
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "approval.request"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := g.runScript(context.Background(), toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":0,"y":0}]}`)); err == nil {
		t.Fatal("script accepted during pending approval")
	}
	if _, err := g.annotate(context.Background(), toolArguments(t, "annotate_screen", `{"items":[]}`)); err == nil {
		t.Fatal("annotation accepted during pending approval")
	}
	assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "a11y.request"))
	assertToolRequestAbsent(t, filepath.Join(g.a11yDirectory, "annotation.request"))
}

func TestEndVoiceSessionPublishesFreshRequest(t *testing.T) {
	g := accessibilityFixture(t)
	if err := os.Remove(filepath.Join(g.a11yDirectory, "a11y.enabled")); err != nil {
		t.Fatal(err)
	}
	initialized := true
	path := filepath.Join(g.a11yDirectory, "voice.end")
	var last string
	for i := 0; i < 2; i++ {
		result := handle(context.Background(), []byte(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"end_voice_session","arguments":{}}}`), g, &initialized)
		tool, ok := result.Result.(toolResult)
		if !ok || result.Error != nil || tool.IsError {
			t.Fatalf("unexpected end response %+v", result)
		}
		request, err := os.ReadFile(path)
		text := string(request)
		if err != nil || !strings.HasSuffix(text, "\n") || !isToolHexID(strings.TrimSuffix(text, "\n")) || text == last {
			t.Fatalf("missing fresh voice end ID %q: %v", text, err)
		}
		last = text
	}
	badArgs := handle(context.Background(), []byte(`{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"end_voice_session","arguments":{"text":"stop"}}}`), g, &initialized)
	if badArgs.Error == nil || badArgs.Error.Code != -32602 {
		t.Fatalf("end voice accepted unexpected arguments: %+v", badArgs)
	}
}

func TestEndVoiceSessionGuardAndCancellation(t *testing.T) {
	g := accessibilityFixture(t)
	path := filepath.Join(g.a11yDirectory, "voice.end")
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := g.endVoice(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected cancellation, got %v", err)
	}
	assertToolRequestAbsent(t, path)
	bad := filepath.Join(t.TempDir(), "console-link")
	if err := os.Symlink(g.a11yDirectory, bad); err != nil {
		t.Fatal(err)
	}
	unsafe := g
	unsafe.a11yDirectory = bad
	if _, err := unsafe.endVoice(context.Background()); err == nil {
		t.Fatal("voice end accepted symlink console directory")
	}
	if err := os.Remove(filepath.Join(g.directory, ".guest")); err != nil {
		t.Fatal(err)
	}
	if _, err := g.endVoice(context.Background()); err == nil {
		t.Fatal("voice end accepted missing guest marker")
	}
	assertToolRequestAbsent(t, path)
}

func toolArguments(t *testing.T, name, raw string) parsedArguments {
	t.Helper()
	tool := findTool(name)
	if tool == nil {
		t.Fatalf("tool %s is not registered", name)
	}
	args, err := tool.parseArguments([]byte(raw))
	if err != nil {
		t.Fatal(err)
	}
	return args
}

func waitToolRequest(t *testing.T, ctx context.Context, path, previous string) string {
	t.Helper()
	ticker := time.NewTicker(5 * time.Millisecond)
	defer ticker.Stop()
	for {
		data, err := os.ReadFile(path)
		if err == nil && string(data) != previous {
			return string(data)
		}
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			t.Fatal(err)
		}
		select {
		case <-ctx.Done():
			t.Fatalf("no new request at %s: %v", path, ctx.Err())
		case <-ticker.C:
		}
	}
}

func assertToolRequestAbsent(t *testing.T, path string) {
	t.Helper()
	if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("request not cleaned at %s: %v", path, err)
	}
}

func isToolHexID(id string) bool {
	data, err := hex.DecodeString(id)
	return err == nil && len(data) == 16
}
