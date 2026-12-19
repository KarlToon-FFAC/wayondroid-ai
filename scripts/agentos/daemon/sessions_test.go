package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSessionHistoryImportsAndSwitchesWithoutOverwritingCurrent(t *testing.T) {
	root := t.TempDir()
	console := t.TempDir()
	history := newSessionHistory(root)
	currentID := "11111111-1111-4111-8111-111111111111"
	importID := "22222222-2222-4222-8222-222222222222"
	foreignID := "33333333-3333-4333-8333-333333333333"
	subagentID := "44444444-4444-4444-8444-444444444444"
	chat := &transcript{dir: console}
	chat.rememberThread(currentID)
	if err := chat.publish(chatRecord{Role: "user", Text: "Current conversation"}); err != nil {
		t.Fatal(err)
	}
	if err := chat.publish(chatRecord{Role: "tool", Text: "Temporary tool status"}); err != nil {
		t.Fatal(err)
	}
	rolloutDir := filepath.Join(root, "codex-home", "sessions", "2026", "12", "18")
	if err := os.MkdirAll(rolloutDir, 0700); err != nil {
		t.Fatal(err)
	}
	makeImport := func(id, cwd string, source any) {
		t.Helper()
		meta, err := json.Marshal(map[string]any{"id": id, "cwd": cwd, "source": source})
		if err != nil {
			t.Fatal(err)
		}
		data := `{"type":"session_meta","payload":` + string(meta) + "}\n" +
			`{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"# AGENTS.md instructions for workspace"}]}}
{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"Operate only on the Android Guest.\n\nUser request:\n打开设置"}]}}
{"type":"event_msg","payload":{"type":"user_message","message":"duplicate fallback text"}}
{"type":"response_item","payload":{"type":"function_call_output","role":"assistant","output":"PRIVATE TOOL CONTENT"}}
{"type":"response_item","payload":{"type":"reasoning","role":"assistant","content":[{"type":"output_text","text":"PRIVATE REASONING"}]}}
{"type":"response_item","payload":{"type":"message","role":"assistant","phase":"analysis","content":[{"type":"output_text","text":"PRIVATE ASSISTANT ANALYSIS"}]}}
{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"设置已打开 Bearer fake-private-token"}]}}
`
		file := filepath.Join(rolloutDir, "rollout-2026-12-18T12-00-00-"+id+".jsonl")
		if err := os.WriteFile(file, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	makeImport(importID, root, "cli")
	makeImport(foreignID, t.TempDir(), "cli")
	makeImport(subagentID, root, map[string]string{"subagent": "review"})
	history.imports = history.scanRollouts(context.Background())
	if len(history.imports) != 1 || history.imports[importID].Title != "打开设置" {
		t.Fatalf("wrong imported catalog: %+v", history.imports)
	}
	if chat.threadID() != currentID || len(chat.records) != 2 {
		t.Fatal("listing imported sessions modified the active chat")
	}
	if err := history.open(chat, foreignID); err == nil || chat.threadID() != currentID {
		t.Fatal("session outside guest workspace was opened")
	}
	if err := history.open(chat, importID); err != nil {
		t.Fatal(err)
	}
	if chat.threadID() != importID || len(chat.records) != 2 ||
		chat.records[0].Text != "打开设置" || chat.records[1].Text != "设置已打开 [redacted]" {
		t.Fatalf("incorrect restored transcript: %q %+v", chat.threadID(), chat.records)
	}
	if err := history.publish(chat); err != nil {
		t.Fatal(err)
	}
	index, err := os.ReadFile(filepath.Join(console, "sessions.json"))
	if err != nil || !strings.Contains(string(index), `"current":"`+importID+`"`) ||
		!strings.Contains(string(index), currentID) || strings.Contains(string(index), foreignID) {
		t.Fatalf("incorrect session index: %s, %v", index, err)
	}
	if err := history.open(chat, currentID); err != nil {
		t.Fatal(err)
	}
	if len(chat.records) != 1 || chat.records[0].Text != "Current conversation" {
		t.Fatalf("original conversation wasn't saved: %+v", chat.records)
	}
}

func TestOnlyLatestVersionPerVisibleModelFamily(t *testing.T) {
	state := modelState{Selected: automaticModel}
	var models []codexModel
	for _, name := range []string{"gpt-6.9-astra", "gpt-6.10-astra", "gpt-6.2-sol", "gpt-6.3-sol",
		"gpt-6.1-terra", "gpt-6.2-terra", "gpt-6-luna", "gpt-6.1-luna", "gpt-6.3-other"} {
		models = append(models, codexModel{Model: name, publicModel: publicModel{ID: name, IsDefault: name == "gpt-6.9-astra"}})
	}
	if err := state.replaceCatalog(models); err != nil {
		t.Fatal(err)
	}
	if len(state.pickerModels()) != 5 || state.isPickerChoice("gpt-6.9-astra") ||
		!state.isPickerChoice("gpt-6.10-astra") || !state.isPickerChoice("gpt-6.3-other") {
		t.Fatalf("incorrect visible models: %+v", state.pickerModels())
	}
	if err := state.selectModel("gpt-6.9-astra"); err == nil {
		t.Fatal("older hidden model was selectable")
	}
	if state.forTask("resumed") != "gpt-6.9-astra" {
		t.Fatal("filtering changed the account's actual automatic model")
	}
}
