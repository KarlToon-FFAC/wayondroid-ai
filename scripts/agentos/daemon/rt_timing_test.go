package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

func newTestRTTiming() (context.Context, *realtimeTiming) {
	timing := &realtimeTiming{startedAt: time.Now()}
	return context.WithValue(context.Background(), realtimeTimingKey{}, timing), timing
}

func TestRTConnectionCounts(t *testing.T) {
	ctx, timing := newTestRTTiming()
	recordRTContext(ctx, true, 11)
	recordRTStage(ctx, "remote_session_started")
	recordRTStage(ctx, "ice_connected")
	recordRTStage(ctx, "ice_disconnected")
	recordRTStage(ctx, "ice_connected")
	recordRTStage(ctx, "ice_connected")
	got := timingFields(t, timing.snapshot(time.Now()))
	if got["thread_resumed"] != 1 || got["history_items"] != 11 || got["remote_start_count"] != 1 || got["ice_recovery_count"] != 1 {
		t.Fatal(got)
	}
	recordRTStage(ctx, "remote_session_started")
	got = timingFields(t, timing.snapshot(time.Now()))
	if got["remote_start_count"] != 2 || got["ice_recovery_count"] != 1 {
		t.Fatal(got)
	}
}

func timingFields(t *testing.T, data []byte) map[string]uint64 {
	t.Helper()
	fields := make(map[string]uint64)
	for _, line := range strings.Split(strings.TrimSuffix(string(data), "\n"), "\n") {
		name, value, ok := strings.Cut(line, " ")
		ms, err := strconv.ParseUint(value, 10, 64)
		if _, duplicate := fields[name]; duplicate || !ok || err != nil || name == "" {
			t.Fatalf("invalid or repeated timing line %q", line)
		}
		fields[name] = ms
	}
	return fields
}

func TestRTTimingRound(t *testing.T) {
	ctx, timing := newTestRTTiming()
	recordRTStage(ctx, "private-value\nextra 1")
	recordRTBufferEvent(ctx, "input_audio_buffer.speech_started.private-value")
	recordRTBufferEvent(ctx, "user_delta")
	recordRTTranscript(ctx, "private-value", true, true)
	recordRTTranscript(ctx, "user", false, false)
	recordRTPoint(ctx, rtPointCount)
	if timing.snapshot(time.Now()) != nil {
		t.Fatal("unknown callback or empty delta recorded")
	}
	recordRTStage(ctx, "request_received")
	recordRTStage(ctx, "first_voiced_packet")
	recordRTBufferEvent(ctx, "input_audio_buffer.speech_started")
	recordRTBufferEvent(ctx, "input_audio_buffer.speech_stopped")
	recordRTBufferEvent(ctx, "input_audio_buffer.committed")
	// Response and transcription can arrive out of order.
	recordRTTranscript(ctx, "assistant", false, true)
	recordRTTranscript(ctx, "user", false, true)
	before := timingFields(t, timing.snapshot(time.Now()))
	for i := 0; i < 100; i++ {
		recordRTTranscript(ctx, "assistant", false, true)
		recordRTTranscript(ctx, "user", false, true)
	}
	if timing.snapshot(time.Now()) != nil {
		t.Fatal("subsequent deltas triggered another write")
	}
	recordRTTranscript(ctx, "user", true, false)
	recordRTPoint(ctx, rtHandoffRequest)
	recordRTPoint(ctx, rtFunctionCall)
	recordRTStage(ctx, "first_turn_started")
	recordRTPoint(ctx, rtTurnStarted)
	recordRTPoint(ctx, rtToolStarted)
	recordRTTranscript(ctx, "assistant", true, true)
	got := timingFields(t, timing.snapshot(time.Now()))
	for name, ms := range before {
		if got[name] != ms {
			t.Fatalf("timestamp changed for %s", name)
		}
	}
	want := []string{"request_received", "first_voiced_packet", "first_user_transcript",
		"first_assistant_transcript", "first_turn_started", "round_1_speech_started",
		"round_1_speech_stopped", "round_1_committed", "round_1_user_delta", "round_1_user_done",
		"round_1_assistant_delta", "round_1_assistant_done", "round_1_handoff_request",
		"round_1_function_call", "round_1_turn_started", "round_1_tool_started"}
	for _, name := range want {
		if _, ok := got[name]; !ok {
			t.Errorf("missing %s", name)
		}
	}
	if len(got) != len(want) {
		t.Fatalf("unexpected fields: %v", got)
	}
}

func TestRTTimingBoundedRounds(t *testing.T) {
	ctx, timing := newTestRTTiming()
	for i := 0; i < maxRTRounds+2; i++ {
		recordRTBufferEvent(ctx, "input_audio_buffer.speech_started")
		recordRTBufferEvent(ctx, "input_audio_buffer.speech_started")
		recordRTBufferEvent(ctx, "input_audio_buffer.speech_stopped")
		recordRTTranscript(ctx, "user", true, true)
	}
	got := timingFields(t, timing.snapshot(time.Now()))
	if len(got) != 3*maxRTRounds+1 || len(timing.rounds) != maxRTRounds {
		t.Fatalf("unbounded timing history: %v", got)
	}
	for i := 3; i <= maxRTRounds+2; i++ {
		if _, ok := got[fmt.Sprintf("round_%d_user_done", i)]; !ok {
			t.Fatalf("missing round %d", i)
		}
	}
	if _, ok := got["first_user_transcript"]; !ok {
		t.Fatal("evicted session milestone")
	}
}

func TestRTTimingWithoutVAD(t *testing.T) {
	ctx, timing := newTestRTTiming()
	recordRTTranscript(ctx, "user", true, true)
	recordRTTranscript(ctx, "user", true, true)
	recordRTTranscript(ctx, "assistant", true, true)
	recordRTTranscript(ctx, "user", true, true)
	recordRTTranscript(ctx, "user", false, true)
	recordRTTranscript(ctx, "user", true, true)
	got := timingFields(t, timing.snapshot(time.Now()))
	for _, key := range []string{"round_1_user_done", "round_2_user_done", "round_3_user_delta", "round_3_user_done"} {
		if _, ok := got[key]; !ok {
			t.Fatalf("missing %s", key)
		}
	}
	if timing.total != 3 {
		t.Fatalf("got %d rounds", timing.total)
	}
}

func TestRTTimingBacklog(t *testing.T) {
	ctx, timing := newTestRTTiming()
	now := timing.startedAt
	recordRTBacklog(ctx, -1)
	if timing.snapshot(now) != nil {
		t.Fatal("recorded invalid sample")
	}
	recordRTBacklog(ctx, 100)
	timing.snapshot(now)
	recordRTBacklog(ctx, 920)
	recordRTBacklog(ctx, 40)
	if timing.snapshot(now.Add(500*time.Millisecond)) != nil {
		t.Fatal("published a second sample within one second")
	}
	recordRTPoint(ctx, rtTurnStarted)
	got := timingFields(t, timing.snapshot(now.Add(999*time.Millisecond)))
	if got["backlog_current_ms"] != 100 || got["backlog_peak_ms"] != 100 {
		t.Fatal("unrelated event bypassed sampling limit")
	}
	got = timingFields(t, timing.snapshot(now.Add(time.Second)))
	if got["backlog_current_ms"] != 40 || got["backlog_peak_ms"] != 920 {
		t.Fatalf("lost peak or latest backlog: %v", got)
	}
	if timing.snapshot(now.Add(2*time.Second)) != nil {
		t.Fatal("republished unchanged backlog")
	}
}

func TestRTTimingPublish(t *testing.T) {
	ctx, timing := newTestRTTiming()
	dir := t.TempDir()
	recordRTStage(ctx, "capture_ready")
	timing.publish(filepath.Join(dir, "missing"))
	timing.publish(dir)
	path := filepath.Join(dir, "rt.timing")
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("failed write not retried: %v", err)
	}
	var wg sync.WaitGroup
	for _, point := range []rtPoint{rtSpeechStarted, rtUserDelta, rtAssistantDelta, rtHandoffRequest} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			recordRTPoint(ctx, point)
			timing.publish(dir)
		}()
	}
	wg.Wait()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if got := timingFields(t, data); len(got) != 5 {
		t.Fatalf("lost concurrent events: %v", got)
	}
}
