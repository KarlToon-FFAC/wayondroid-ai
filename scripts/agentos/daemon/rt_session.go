package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

type replySink struct {
	enabled atomic.Bool
	output  io.Writer
}

func (s *replySink) Write(data []byte) (int, error) {
	if !s.enabled.Load() {
		return len(data), nil
	}
	return s.output.Write(data)
}

func readRTID(path string) string {
	data, err := readConsoleFile(path, 96)
	if err != nil {
		return ""
	}
	id := strings.TrimSpace(string(data))
	for _, r := range id {
		if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_') {
			return ""
		}
	}
	return id
}

func finishRT(id, state string) {
	os.Remove(consoleDir + "/rt.audio")
	os.Remove(consoleDir + "/rt.caption")
	os.Remove(consoleDir + "/rt.interrupt")
	if readRTID(consoleDir+"/rt.start") == id {
		os.Remove(consoleDir + "/rt.start")
		os.Remove(consoleDir + "/rt.pcm")
	}
	if readRTID(consoleDir+"/rt.stop") == id {
		os.Remove(consoleDir + "/rt.stop")
	}
	os.Remove(consoleDir + "/rt.out")
	_ = writePrivateFile(consoleDir, "rt.status", []byte(id+" "+state+"\n"))
}

func startRT(parent context.Context, id string, chat *transcript, models modelState) *codexJob {
	ctx, cancel := context.WithCancel(parent)
	job := &codexJob{name: "realtime", cancelRealtime: cancel, done: make(chan error, 1), output: &codexOutput{}}
	go func() {
		defer cancel()
		err := serveRT(ctx, id, chat, models)
		state := "CLOSED"
		if err != nil && ctx.Err() == nil {
			state = "ERROR"
		} else {
			err = nil
		}
		finishRT(id, state)
		job.done <- err
	}()
	return job
}

func freshRT() bool {
	info, err := os.Lstat(consoleDir + "/voice.active")
	return err == nil && info.Mode().IsRegular() && time.Since(info.ModTime()) < 8*time.Second
}

func serveRT(parent context.Context, id string, chat *transcript, models modelState) error {
	timing := &realtimeTiming{startedAt: time.Now()}
	parent = context.WithValue(parent, realtimeTimingKey{}, timing)
	timing.record("request_received")
	defer timing.publish(consoleDir)
	if err := checkTaskAuth(guestRoot + "/codex-home/auth.json"); err != nil {
		return err
	}
	// The service publishes the first heartbeat just after opening its capture descriptor.
	for i := 0; i < 20 && !freshRT() && readRTID(consoleDir+"/rt.stop") != id; i++ {
		select {
		case <-parent.Done():
			return nil
		case <-time.After(100 * time.Millisecond):
		}
	}
	if !freshRT() || readRTID(consoleDir+"/rt.stop") == id {
		return nil
	}
	timing.record("capture_ready")
	in, err := os.OpenFile(consoleDir+"/rt.pcm", os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return err
	}
	defer in.Close()
	if f, e := in.Stat(); e != nil || !f.Mode().IsRegular() {
		return errors.New("invalid audio source")
	}
	if err := writePrivateFile(consoleDir, "rt.status", []byte(id+" CONNECTING\n")); err != nil {
		return err
	}
	os.Remove(consoleDir + "/rt.pcm")
	os.Remove(consoleDir + "/rt.start")
	if err := writePrivateFile(consoleDir, "rt.out", nil); err != nil {
		return err
	}
	out, err := os.OpenFile(consoleDir+"/rt.out", os.O_WRONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return err
	}
	defer out.Close()
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	events := make(chan string, 8)
	done := make(chan error, 1)
	destination := &replySink{output: out}
	destination.enabled.Store(realtimePlayback(consoleDir))
	go func() {
		done <- bridgeRT(ctx, in, destination, chat, models, func(event string) {
			if event == "connected" || event == "failed" {
				select {
				case events <- event:
				default:
				}
			}
		})
	}()
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	deadline := time.After(25 * time.Second)
	for {
		select {
		case <-ctx.Done():
			cancel()
			<-done
			return nil
		case err := <-done:
			return err
		case e := <-events:
			if e == "failed" {
				cancel()
				<-done
				return errors.New("peer failed")
			}
			deadline = nil
			timing.record("peer_connected")
			_ = writePrivateFile(consoleDir, "rt.status", []byte(id+" READY\n"))
		case <-deadline:
			cancel()
			<-done
			return errors.New("peer timeout")
		case <-ticker.C:
			timing.publish(consoleDir)
			destination.enabled.Store(readRTID(consoleDir+"/rt.audio") == id)
			if !freshRT() || readRTID(consoleDir+"/rt.stop") == id {
				cancel()
				<-done
				return nil
			}
			if f, err := out.Stat(); err != nil || f.Size() > 32<<20 {
				cancel()
				<-done
				return errors.New("output limit")
			}
		}
	}
}

type realtimePeer struct {
	captions *rtCaptions
	offer    string
	answer   func(string) error
	accepted chan struct{}
	err      error
}

func bridgeRT(ctx context.Context, in io.Reader, out io.Writer, chat *transcript, models modelState, event func(string)) error {
	ctx, cancel := context.WithCancel(ctx)
	ready := make(chan realtimePeer, 1)
	peerDone := make(chan struct{})
	go func() {
		defer close(peerDone)
		accepted := make(chan struct{})
		captions := newRTCaptions(chat.dir, realtimeID(chat.dir))
		offer, answer, closePeer, err := newRTPeer(ctx, in, out, func(name string) {
			if name == "connected" || name == "failed" {
				if event != nil {
					event(name)
				}
				return
			}
			recordRTBufferEvent(ctx, name)
			if ctx.Err() == nil {
				captions.bufferEvent(name)
			}
		}, accepted)
		if err != nil {
			ready <- realtimePeer{err: fmt.Errorf("peer: %w", err)}
			cancel()
			return
		}
		defer closePeer()
		recordRTStage(ctx, "local_offer_ready")
		ready <- realtimePeer{offer: offer, answer: answer, accepted: accepted, captions: captions}
		<-ctx.Done()
	}()
	defer func() {
		cancel()
		<-peerDone
	}()
	err := runRealtimeCodex(ctx, func() (realtimePeer, error) {
		select {
		case peer := <-ready:
			return peer, peer.err
		case <-ctx.Done():
			return realtimePeer{}, ctx.Err()
		}
	}, chat, models)
	select {
	case peer := <-ready:
		if peer.err != nil {
			return peer.err
		}
	default:
	}
	return err
}

type realtimeTimingKey struct{}

// Only these local labels can enter a round. Never log WebRTC payloads,
// item IDs, transcript text, session IDs or tool arguments.
type rtPoint int

const (
	rtSpeechStarted rtPoint = iota
	rtSpeechStopped
	rtCommitted
	rtUserDelta
	rtUserDone
	rtAssistantDelta
	rtAssistantDone
	rtHandoffRequest
	rtFunctionCall
	rtTurnStarted
	rtToolStarted
	rtPointCount
)

var rtPointNames = [rtPointCount]string{
	"speech_started", "speech_stopped", "committed", "user_delta", "user_done",
	"assistant_delta", "assistant_done", "handoff_request", "function_call", "turn_started", "tool_started",
}

const maxRTRounds = 8

type rtRound [rtPointCount]time.Time

func (r *rtRound) has(point rtPoint) bool { return !r[point].IsZero() }

// VAD and app-server notifications arrive on independent transports. Group
// by observed boundaries, without assuming that ASR precedes the reply.
// If the peer doesn't send VAD events, fall back to user transcript boundaries.
func (r *rtRound) startsNext(point rtPoint) bool {
	switch point {
	case rtSpeechStarted:
		return r.has(rtSpeechStopped) || r.has(rtCommitted) || r.has(rtUserDone) || r.has(rtAssistantDone)
	case rtUserDelta:
		return r.has(rtUserDone)
	case rtUserDone:
		// Some sessions only send final transcripts. Repeated done events
		// without a response are treated as duplicates.
		return r.has(rtUserDone) && (r.has(rtAssistantDelta) || r.has(rtAssistantDone) || r.has(rtTurnStarted))
	}
	return false
}

type rtBacklog struct {
	current, peak int64
	valid         bool
}

type realtimeTiming struct {
	startedAt time.Time
	mu        sync.Mutex
	stages    []string
	rounds    []rtRound
	total     int
	dirty     bool

	backlog, reported rtBacklog
	reportedAt        time.Time
	publishMu         sync.Mutex
}

func recordRTStage(ctx context.Context, stage string) {
	if timing, ok := ctx.Value(realtimeTimingKey{}).(*realtimeTiming); ok {
		timing.record(stage)
	}
}

func recordRTBufferEvent(ctx context.Context, name string) {
	switch name {
	case "input_audio_buffer.speech_started":
		recordRTPoint(ctx, rtSpeechStarted)
	case "input_audio_buffer.speech_stopped":
		recordRTPoint(ctx, rtSpeechStopped)
	case "input_audio_buffer.committed":
		recordRTPoint(ctx, rtCommitted)
	}
}

func recordRTPoint(ctx context.Context, point rtPoint) {
	t, ok := ctx.Value(realtimeTimingKey{}).(*realtimeTiming)
	if !ok || point < 0 || point >= rtPointCount {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if len(t.rounds) == 0 || t.rounds[len(t.rounds)-1].startsNext(point) {
		if len(t.rounds) == maxRTRounds {
			copy(t.rounds, t.rounds[1:])
			t.rounds = t.rounds[:maxRTRounds-1]
		}
		t.rounds = append(t.rounds, rtRound{})
		t.total++
	}
	r := &t.rounds[len(t.rounds)-1]
	if !r.has(point) {
		r[point] = time.Now()
		t.dirty = true
	}
}

func recordRTBacklog(ctx context.Context, milliseconds int64) {
	t, ok := ctx.Value(realtimeTimingKey{}).(*realtimeTiming)
	if !ok || milliseconds < 0 {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.backlog.current = milliseconds
	t.backlog.peak = max(t.backlog.peak, milliseconds)
	t.backlog.valid = true
}

func (timing *realtimeTiming) record(stage string) {
	switch stage {
	case "request_received", "capture_ready", "app_server_started", "app_server_initialized",
		"thread_ready", "local_offer_ready", "remote_start_sent", "remote_ack", "remote_answer_applied",
		"ice_connected", "peer_connected", "first_input_packet", "first_voiced_packet",
		"first_user_transcript", "first_assistant_transcript", "first_turn_started":
	default:
		return
	}
	timing.mu.Lock()
	defer timing.mu.Unlock()
	for _, entry := range timing.stages {
		if name, _, _ := strings.Cut(entry, " "); name == stage {
			return
		}
	}
	timing.stages = append(timing.stages, fmt.Sprintf("%s %d", stage, time.Since(timing.startedAt).Milliseconds()))
	timing.dirty = true
}

func (t *realtimeTiming) snapshot(now time.Time) []byte {
	t.mu.Lock()
	defer t.mu.Unlock()
	// Retain short peaks between samples. A burst of captions must not
	// turn per-packet backlog changes into extra writes.
	if t.backlog != t.reported && (t.reportedAt.IsZero() || now.Sub(t.reportedAt) >= time.Second) {
		t.reported, t.reportedAt = t.backlog, now
		t.dirty = true
	}
	if !t.dirty {
		return nil
	}
	var out strings.Builder
	for _, line := range t.stages {
		out.WriteString(line)
		out.WriteByte('\n')
	}
	if t.reported.valid {
		fmt.Fprintf(&out, "backlog_current_ms %d\nbacklog_peak_ms %d\n", t.reported.current, t.reported.peak)
	}
	for i, round := range t.rounds {
		for point, at := range round {
			if !at.IsZero() {
				fmt.Fprintf(&out, "round_%d_%s %d\n", t.total-len(t.rounds)+i+1, rtPointNames[point], at.Sub(t.startedAt).Milliseconds())
			}
		}
	}
	t.dirty = false
	return []byte(out.String())
}

func (t *realtimeTiming) publish(dir string) {
	// Serialize snapshots across the rename without blocking media callbacks
	// on I/O. Changes arriving during the write remain dirty for the next tick.
	t.publishMu.Lock()
	defer t.publishMu.Unlock()
	data := t.snapshot(time.Now())
	if data != nil && writePrivateFile(dir, "rt.timing", data) != nil {
		t.mu.Lock()
		t.dirty = true
		t.mu.Unlock()
	}
}
