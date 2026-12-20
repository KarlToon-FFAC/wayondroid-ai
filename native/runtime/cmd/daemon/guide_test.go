package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestGuideOpIsolation(t *testing.T) {
	normal, guide := &daemon{}, &daemon{settings: settings{guide: true}}
	for op, want := range map[string][2]bool{ // {normal, guide}
		"chat": {true, false}, "resume": {true, false}, "guide": {false, true},
		"steer": {true, true}, "interrupt": {true, true}, "account": {true, true},
		"registry": {true, true}, "mcp": {true, true}, "shell": {false, false}, "": {false, false},
	} {
		if normal.validOp(op) != want[0] || guide.validOp(op) != want[1] {
			t.Errorf("op %q: normal=%v guide=%v", op, normal.validOp(op), guide.validOp(op))
		}
	}
	if ev := normal.guideTurn(context.Background(), "hi", nil); ev.Code != "unsupported_operation" {
		t.Fatalf("normal daemon ran guide: %+v", ev)
	}
}

func TestGuideConfigIsolation(t *testing.T) {
	base := settings{mcp: "/n/libagentosmcp.so", work: "/r/workspace"}
	normal := base.codexConfigText()
	if strings.Contains(normal, "--guide") || strings.Contains(normal, "screenshot") || strings.Contains(normal, "persistence") {
		t.Fatal("normal config contains guide settings")
	}
	base.guide = true
	guide := base.codexConfigText()
	for _, want := range []string{`args = ["--guide"]`, `persistence = "none"`, `shell_tool = false`,
		`sandbox_mode = "read-only"`, `approval_policy = "never"`, `web_search = "disabled"`, `unified_exec = false`} {
		if !strings.Contains(guide, want) {
			t.Errorf("guide config lacks %s", want)
		}
	}
	if strings.Count(guide, "[mcp_servers.agentos_native]") != 1 || strings.Count(guide, "developer_instructions") != 1 ||
		strings.Contains(guide, "P0-A is a text") {
		t.Fatal("guide config duplicates or keeps normal sections")
	}
	enabled := `enabled_tools = ["native_status", "screenshot", "ui_dump", "annotate_screen", "request_approval", "end_voice_session"]`
	if !strings.Contains(guide, enabled) || len(guideTools) != 6 {
		t.Fatal("guide tool list is not exactly the six permitted tools")
	}
	for _, tool := range guideTools {
		if strings.Count(guide, "[mcp_servers.agentos_native.tools."+tool+"]") != 1 {
			t.Errorf("missing approval table for %s", tool)
		}
	}
	for _, banned := range []string{"tap", "swipe", "input_text", "run_ui_script", "exec"} {
		if strings.Contains(guide[strings.Index(guide, "enabled_tools"):], `"`+banned+`"`) {
			t.Errorf("banned tool %s", banned)
		}
	}
}

func guideTurnFixture(f fixtureRPC, turn, text string, t *testing.T) {
	p := f.expect("turn/start")
	if !strings.Contains(string(p.Params), `"model":"gpt-6.1-terra"`) || !strings.Contains(string(p.Params), `"serviceTier":null`) ||
		!strings.Contains(string(p.Params), `"threadId":"`+fixtureThread+`"`) {
		t.Error("guide turn lost Terra standard or thread")
	}
	info := map[string]string{"id": turn, "status": "inProgress"}
	f.notice("turn/started", map[string]any{"turn": info})
	f.notice("item/agentMessage/delta", map[string]any{"turnId": turn, "itemId": "a-" + turn, "delta": text})
	f.reply(p, map[string]any{"turn": info})
	f.notice("turn/completed", map[string]any{"turn": map[string]string{"id": turn, "status": "completed"}})
}

func TestGuideThreadEphemeralAndNeverPersisted(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	root, work := t.TempDir(), t.TempDir()
	const stored = "11111111-2222-4333-8444-555555555555"
	if err := os.WriteFile(filepath.Join(root, savedThread), []byte(stored), 0600); err != nil {
		t.Fatal(err)
	}
	var events []event
	d := daemon{settings: settings{root: root, work: work, guide: true}, emit: func(e event) { events = append(events, e) }}
	models := map[string]any{"data": []map[string]string{{"model": probeModel}}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), models)
		p := f.expect("thread/start") // never thread/resume of the stored normal thread
		var params map[string]any
		if json.Unmarshal(p.Params, &params) != nil || params["ephemeral"] != true || params["sandbox"] != "read-only" ||
			params["approvalPolicy"] != "never" || params["model"] != probeModel || strings.Contains(string(p.Params), stored) {
			t.Error("guide thread is not ephemeral/constrained")
		}
		f.thread(p, work)
		guideTurnFixture(f, "turn-1", "你好", t)
		f.account("chatgpt")
		f.reply(f.expect("model/list"), models)
		guideTurnFixture(f, "turn-2", "再见", t) // same process: same thread, no new thread/start
	})
	for i := 0; i < 2; i++ {
		if ev := d.guideTurn(ctx, "secret speech text", nil); ev.Op != "guide" || ev.Code != "turn_completed" || ev.State != "done" {
			t.Fatalf("turn %d: %+v", i, ev)
		}
	}
	var streamed string
	for _, e := range events {
		if e.Op != "guide" {
			t.Fatalf("event leaked op %q", e.Op)
		}
		if e.State == "delta" {
			streamed += e.Text
		}
	}
	if streamed != "你好再见" {
		t.Fatalf("streamed %q", streamed)
	}
	raw, err := os.ReadFile(filepath.Join(root, savedThread))
	if err != nil || string(raw) != stored {
		t.Fatal("guide touched the normal stored thread")
	}
	entries, _ := os.ReadDir(root)
	if len(entries) != 1 {
		t.Fatalf("guide wrote extra persistent files: %v", entries)
	}
	d.closeServer()
	if d.thread != "" {
		t.Fatal("guide thread survived server restart")
	}
}

func TestGuideTerraStandardStillEnforced(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	work := t.TempDir()
	var sawTurn bool
	d := daemon{settings: settings{root: t.TempDir(), work: work, guide: true}, emit: func(event) {}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		p := f.expect("thread/start")
		f.reply(p, map[string]any{
			"model": "gpt-5", "serviceTier": nil,
			"thread": map[string]string{"id": fixtureThread}, "cwd": work, "modelProvider": "openai",
			"approvalPolicy": "never", "sandbox": map[string]any{"type": "readOnly", "networkAccess": false},
		})
		forbidTurn(f, &sawTurn)
	})
	ev := d.guideTurn(ctx, "hi", nil)
	d.closeServer()
	if ev.Code != "terra_standard_not_confirmed" || sawTurn {
		t.Fatalf("got %+v turn=%v", ev, sawTurn)
	}
}
