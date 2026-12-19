package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCodexEventTranscript(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	if err := chat.publish(chatRecord{Role: "user", Text: "打开设置"}); err != nil {
		t.Fatal(err)
	}
	out := newCodexEvents(chat)
	raw := `{"type":"thread.started","thread_id":"01234567-1234-5678-9abc-0123456789ab"}
{"type":"turn.started"}
{"type":"item.completed","item":{"id":"r","type":"reasoning","text":"PRIVATE-REASONING"}}
{"type":"item.started","item":{"id":"t","type":"mcp_tool_call","server":"agentos","tool":"tap","arguments":{"text":"RAW-ARGS"}}}
{"type":"item.completed","item":{"id":"p","type":"agent_message","phase":"commentary","text":"正在打开设置。"}}
{"type":"item.completed","item":{"id":"t","type":"mcp_tool_call","server":"agentos","tool":"tap","status":"failed","result":{"value":"RAW-RESULT"}}}
{"type":"item.completed","item":{"id":"u","type":"tool_call","name":"RAW-NAME","result":"RAW-RESULT"}}
{"type":"item.completed","item":{"id":"f","type":"agent_message","phase":"final_answer","text":"已打开设置。 Bearer fake-auth-token"}}
{"type":"turn.completed"}`
	for current := 0; current < len(raw); current += 31 {
		end := min(current+31, len(raw))
		_, _ = out.Write([]byte(raw[current:end]))
	}
	out.finish(false, nil)
	path := filepath.Join(chat.dir, "chat.jsonl")
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	text := string(data)
	for _, excluded := range []string{"PRIVATE-REASONING", "RAW-ARGS", "RAW-RESULT", "RAW-NAME", "fake-auth-token"} {
		if strings.Contains(text, excluded) {
			t.Errorf("chat contains private data %q", excluded)
		}
	}
	for _, expected := range []string{
		`"role":"user","text":"打开设置"`,
		`"role":"progress","text":"正在打开设置。"`,
		`"role":"tool","text":"点击界面","status":"failed"`,
		`"role":"assistant","text":"已打开设置。 [redacted]"`,
	} {
		if !strings.Contains(text, expected) {
			t.Errorf("chat lacks public record %q", expected)
		}
	}
	if strings.Count(text, "点击界面") != 1 || strings.Index(text, "点击界面") > strings.Index(text, "正在打开设置。") {
		t.Fatal("tool completion did not replace its started record in place")
	}
	if info, err := os.Stat(path); err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("transcript is not private: %v %v", info, err)
	}
	reloaded, err := loadTranscript(chat.dir)
	if err != nil || len(reloaded.records) != len(chat.records) {
		t.Fatalf("chat did not reload: %v", err)
	}
	if id := reloaded.threadID(); id != "01234567-1234-5678-9abc-0123456789ab" {
		t.Fatalf("thread id was not retained: %q", id)
	}
	if err := reloaded.reset(); err != nil {
		t.Fatal(err)
	}
	if data, err := os.ReadFile(path); err != nil || len(data) != 0 || reloaded.threadID() != "" {
		t.Fatalf("new chat did not clear both transcript and resume ID: %q, %v", data, err)
	}
}

func TestUnphasedFinalAndOversizedToolData(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	out := newCodexEvents(chat)
	out.Write([]byte(strings.Repeat("q", maxEventBytes+1)))
	out.Write([]byte("\n" + `{"type":"item.completed","item":{"id":"final","type":"agent_message","text":"完成"}}` + "\n"))
	out.Write([]byte(`{"type":"turn.completed"}` + "\n"))
	out.finish(false, nil)
	data, err := os.ReadFile(filepath.Join(chat.dir, "chat.jsonl"))
	if err != nil || !strings.Contains(string(data), `"role":"assistant","text":"完成"`) || strings.Contains(string(data), "qqq") {
		t.Fatalf("invalid bounded event handling: %q %v", data, err)
	}
}
