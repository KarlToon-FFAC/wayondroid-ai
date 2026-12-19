package main

import "testing"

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
