package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"strconv"
	"strings"
	"time"
)

const (
	callOp            = "call_start"
	callSampleRate    = 24000
	maxCallChunkBytes = 24000 / 5 * 2    // 200 ms of mono PCM16
	maxCallTextBytes  = 16 * 1024        // base64 of one input chunk, with slack
	maxOutAudioBytes  = 256 * 1024       // one model output delta
	maxSubtitleBytes  = 8 * 1024         // one subtitle event
	callStartTimeout  = 15 * time.Second // started notification after response
	callStopGrace     = 3 * time.Second  // closed notification after stop
	callCleanupBudget = 2 * time.Second
)

// Developer text for the Terra-backed thread. Neither adds a capability: guide
// tools exist only in the --guide config, and the normal config has none.
const (
	guideRealtimeInstructions  = "Voice guide call. Keep replies short and speakable. Use only the guide tools already available. Never read out credentials or codes."
	normalRealtimeInstructions = "Voice chat. Keep replies short and speakable. You have no screen, device or phone-control tools; do not claim or offer any. Never read out credentials or codes."
)

func (d *daemon) realtimeInstructions() string {
	if d.guide {
		return guideRealtimeInstructions
	}
	return normalRealtimeInstructions
}

// callSession tracks one thread/realtime session. Only the call goroutine
// touches it, so it needs no locking.
type callSession struct {
	d        *daemon
	thread   string
	started  bool
	closed   bool
	stopping bool
	spoke    bool // a transcript part completed
	fail     string
	appends  map[string]bool
}

type realtimeNotice struct {
	ThreadID string `json:"threadId"`
	Role     string `json:"role"`
	Text     string `json:"text"`
	Audio    struct {
		Data     string `json:"data"`
		Channels int    `json:"numChannels"`
		Rate     int    `json:"sampleRate"`
	} `json:"audio"`
}

func decodePCM(text string, limit int) ([]byte, bool) {
	if text == "" || len(text) > maxCallTextBytes*8 {
		return nil, false
	}
	raw, err := base64.StdEncoding.DecodeString(text)
	if err != nil || len(raw) == 0 || len(raw) > limit || len(raw)%2 != 0 {
		return nil, false
	}
	return raw, true
}

func (s *callSession) handle(p packet) {
	if p.Method == "" {
		// Responses to fire-and-forget appendAudio requests.
		id := string(p.ID)
		if s.appends[id] {
			delete(s.appends, id)
			if len(p.Error) != 0 && string(p.Error) != "null" && s.fail == "" {
				s.fail = "call_audio_rejected"
			}
		}
		return
	}
	var n realtimeNotice
	if json.Unmarshal(p.Params, &n) != nil || n.ThreadID != s.thread {
		return
	}
	switch p.Method {
	case "thread/realtime/started":
		s.started = true
	case "thread/realtime/outputAudio/delta":
		if n.Audio.Channels != 1 || n.Audio.Rate != callSampleRate {
			s.fail = "call_audio_format_unsupported"
			return
		}
		if _, ok := decodePCM(n.Audio.Data, maxOutAudioBytes); ok {
			s.d.emit(event{Op: callOp, State: "info", Code: "call_audio", Text: n.Audio.Data})
		}
	case "thread/realtime/transcript/done":
		code := ""
		switch n.Role {
		case "user":
			code = "call_user"
		case "assistant":
			code = "call_assistant"
		}
		text := strings.TrimSpace(n.Text)
		if code != "" && text != "" {
			s.spoke = true
			if len(text) > maxSubtitleBytes {
				text = text[:maxSubtitleBytes]
				for len(text) > 0 && text[len(text)-1]&0xC0 == 0x80 { // keep valid UTF-8
					text = text[:len(text)-1]
				}
			}
			s.d.emit(event{Op: callOp, State: "info", Code: code, Text: text})
		}
	case "thread/realtime/error":
		if s.fail == "" {
			s.fail = "call_realtime_error" // provider message is never forwarded
		}
	case "thread/realtime/closed":
		s.closed = true
	}
}

// call runs one realtime duplex session on the guide's ephemeral Terra thread.
// audio carries call_audio commands; stop is signalled by call_stop. Neither is
// acknowledged. Returns the terminal event; the app-server pipe is owned here.
func (d *daemon) call(ctx context.Context, audio <-chan command, stop <-chan struct{}) event {
	if code, authenticated := d.account(ctx); !authenticated {
		return failure(callOp, code)
	}
	catalog := d.models(ctx)
	if catalog.State != "ok" || !strings.Contains("\n"+catalog.Text+"\n", "\n"+probeModel+"\n") {
		return failure(callOp, "terra_unavailable")
	}
	if code := d.ensureThread(ctx); code != "" {
		return failure(callOp, code)
	}
	s := &callSession{d: d, thread: d.thread, appends: map[string]bool{}}
	// Handoffs stay on this thread (the only thread the process knows); the
	// thread already passed the Terra standard check above.
	params := map[string]any{
		"threadId": s.thread, "outputModality": "audio",
		"transport":                 map[string]string{"type": "websocket"},
		"includeStartupContext":     false,
		"realtimeStartInstructions": d.realtimeInstructions(),
	}
	select {
	case <-stop: // revoked while starting
		return failure(callOp, "call_cancelled")
	default:
	}
	if code := d.server.call(ctx, "thread/realtime/start", params, nil, s.handle); code != "" {
		d.closeServer()
		return failure(callOp, "call_start_"+code)
	}
	deadline := time.NewTimer(callStartTimeout)
	defer deadline.Stop()
	for !s.started && s.fail == "" && !s.closed {
		select {
		case <-ctx.Done():
			return d.endCall(s, "call_cancelled")
		case <-stop:
			return d.endCall(s, "call_cancelled")
		case <-deadline.C:
			return d.endCall(s, "call_start_timeout")
		case p, ok := <-d.server.packets:
			if !ok {
				return failure(callOp, d.server.exitCode())
			}
			s.handle(p)
		}
	}
	if !s.started {
		return d.endCall(s, orDefault(s.fail, "call_closed_early"))
	}
	d.emit(event{Op: callOp, State: "info", Code: "call_ready"})
	for s.fail == "" && !s.closed {
		select {
		case <-ctx.Done():
			return d.endCall(s, "call_cancelled")
		case <-stop:
			return d.stopCall(s)
		case cmd := <-audio:
			raw, ok := decodePCM(cmd.Text, maxCallChunkBytes)
			if !ok {
				d.emit(failure("call_audio", "invalid_audio"))
				continue
			}
			id, wrote := d.server.send("thread/realtime/appendAudio", map[string]any{
				"threadId": s.thread,
				"audio": map[string]any{"data": base64.StdEncoding.EncodeToString(raw),
					"numChannels": 1, "sampleRate": callSampleRate, "samplesPerChannel": len(raw) / 2},
			})
			if !wrote {
				d.closeServer()
				return failure(callOp, "call_audio_write_failed")
			}
			s.appends[strconv.Itoa(id)] = true
		case p, ok := <-d.server.packets:
			if !ok {
				return failure(callOp, d.server.exitCode())
			}
			s.handle(p)
		}
	}
	if s.closed && s.fail == "" {
		return d.finishCall(s, success(callOp, "call_closed"))
	}
	return d.endCall(s, s.fail)
}

// finishCall keeps the ordinary chat thread resumable after a call that
// actually produced conversation, like a completed text turn does. The guide
// thread is ephemeral and is never written.
func (d *daemon) finishCall(s *callSession, ev event) event {
	if !d.guide && s.spoke && d.thread != "" && atomicWrite(d.root, savedThread, []byte(d.thread)) != nil {
		return failure(callOp, "thread_id_write_failed")
	}
	return ev
}

func orDefault(v, fallback string) string {
	if v != "" {
		return v
	}
	return fallback
}

// stopCall asks for an orderly stop and waits briefly for the closed notice.
func (d *daemon) stopCall(s *callSession) event {
	s.stopping = true
	ctx, cancel := context.WithTimeout(context.Background(), callCleanupBudget+callStopGrace)
	defer cancel()
	if code := d.server.call(ctx, "thread/realtime/stop", map[string]string{"threadId": s.thread}, nil, s.handle); code != "" {
		d.closeServer()
		return failure(callOp, "call_stop_"+code)
	}
	grace := time.NewTimer(callStopGrace)
	defer grace.Stop()
	for !s.closed {
		select {
		case <-grace.C:
			return d.finishCall(s, success(callOp, "call_stopped"))
		case p, ok := <-d.server.packets:
			if !ok {
				return d.finishCall(s, success(callOp, "call_stopped"))
			}
			s.handle(p)
		}
	}
	return d.finishCall(s, success(callOp, "call_stopped"))
}

// endCall is the failure path: best-effort stop within a short budget that
// does not depend on the (possibly cancelled) operation context.
func (d *daemon) endCall(s *callSession, code string) event {
	if d.server != nil && !s.closed {
		ctx, cancel := context.WithTimeout(context.Background(), callCleanupBudget)
		_ = d.server.call(ctx, "thread/realtime/stop", map[string]string{"threadId": s.thread}, nil, s.handle)
		cancel()
	}
	return failure(callOp, code)
}
