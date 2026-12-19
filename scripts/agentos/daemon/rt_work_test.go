package main

import (
	"testing"
	"time"
)

func TestRealtimeDirectWorkLease(t *testing.T) {
	work := make(realtimeWork)
	now := time.Now()
	const add = "thread/realtime/itemAdded"
	work.observe(add, codexItem{Type: "function_call", CallID: "a"}, now)
	work.observe(add, codexItem{Type: "function_call", CallID: "b"}, now)
	work.observe(add, codexItem{Type: "function_call_output", CallID: "b"}, now)
	if !work.running(now.Add(20 * time.Second)) {
		t.Fatal("parallel tool disappeared")
	}
	work.observe(add, codexItem{Type: "function_call_output", CallID: "a"}, now)
	if work.running(now) {
		t.Fatal("completed task left glow on")
	}
	work.observe("item/started", codexItem{Type: "mcpToolCall", ID: "x"}, now)
	if !work.running(now.Add(12 * time.Second)) {
		t.Fatal("long tool disappeared")
	}
	work.observe("item/completed", codexItem{Type: "mcpToolCall", ID: "x"}, now)
	if work.running(now) {
		t.Fatal("stale item")
	}
	work.observe(add, codexItem{Type: "handoff_request"}, now)
	if !work.running(now.Add(3*time.Second)) || work.running(now.Add(time.Minute)) {
		t.Fatal("invalid handoff expiry")
	}
}

func TestRealtimeWorkSignal(t *testing.T) {
	dir := t.TempDir()
	for _, step := range []struct {
		running bool
		want    string
	}{
		{true, "session RUNNING\n"},
		{false, "session PULSE\n"},
	} {
		publishRealtimeWork(dir, "session", step.running)
		data, err := readConsoleFile(dir+"/rt.work", 128)
		if err != nil || string(data) != step.want {
			t.Fatalf("work signal = %q, %v", data, err)
		}
	}
}

func TestRealtimeToolPulse(t *testing.T) {
	for _, step := range []struct {
		method   string
		itemType string
		want     bool
	}{
		{"thread/realtime/itemAdded", "handoff_request", true},
		{"thread/realtime/itemAdded", "function_call", true},
		{"thread/realtime/itemAdded", "message", false},
		{"thread/realtime/itemAdded", "function_call_output", false},
		{"item/started", "mcpToolCall", true},
		{"item/completed", "dynamicToolCall", true},
		{"item/completed", "agentMessage", false},
		{"thread/realtime/transcript/delta", "mcpToolCall", false},
	} {
		if got := realtimeToolPulse(step.method, step.itemType); got != step.want {
			t.Errorf("%s %s pulse = %v, want %v", step.method, step.itemType, got, step.want)
		}
	}
}
