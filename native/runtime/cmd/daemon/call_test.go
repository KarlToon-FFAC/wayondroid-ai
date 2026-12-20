package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestCallOpsAvailableInBothModes(t *testing.T) {
	normal, guide := &daemon{}, &daemon{settings: settings{guide: true}}
	for _, op := range []string{"call_start", "call_audio", "call_stop", "dictate", "dictate_stop"} {
		if !normal.validOp(op) || !guide.validOp(op) {
			t.Errorf("%s: normal=%v guide=%v", op, normal.validOp(op), guide.validOp(op))
		}
	}
	if normal.validOp("guide") || !guide.validOp("guide") || guide.validOp("chat") || !normal.validOp("chat") {
		t.Error("guide/chat isolation changed")
	}
	if normal.realtimeInstructions() == guide.realtimeInstructions() ||
		strings.Contains(normal.realtimeInstructions(), "guide tools already") {
		t.Error("normal realtime prompt must not advertise guide capabilities")
	}
}

func TestNormalCallResumesSavedChatThread(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	root, work := t.TempDir(), t.TempDir()
	if err := os.WriteFile(filepath.Join(root, savedThread), []byte(fixtureThread), 0600); err != nil {
		t.Fatal(err)
	}
	stop := make(chan struct{}, 1)
	var events []event
	d := daemon{settings: settings{root: root, work: work}, emit: func(e event) {
		events = append(events, e)
		if e.Code == "call_assistant" {
			stop <- struct{}{}
		}
	}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		p := f.expect("thread/resume") // the ordinary saved chat thread, not an ephemeral one
		if !strings.Contains(string(p.Params), `"threadId":"`+fixtureThread+`"`) || strings.Contains(string(p.Params), "ephemeral") {
			t.Errorf("normal call did not resume the saved thread: %s", p.Params)
		}
		f.thread(p, work)
		p = f.expect("thread/realtime/start")
		var params map[string]any
		instr, _ := params["realtimeStartInstructions"].(string)
		if json.Unmarshal(p.Params, &params) != nil || params["threadId"] != fixtureThread ||
			params["includeStartupContext"] != false || strings.Contains(string(p.Params), "guide") {
			t.Errorf("normal realtime params: %s", p.Params)
		}
		_ = instr
		f.notice("thread/realtime/started", map[string]any{"version": "v2"})
		f.reply(p, struct{}{})
		f.notice("thread/realtime/transcript/done", map[string]any{"role": "assistant", "text": "好的"})
		f.reply(f.expect("thread/realtime/stop"), struct{}{})
		f.notice("thread/realtime/closed", map[string]any{})
	})
	ev := d.call(ctx, nil, stop)
	if ev.State != "ok" || ev.Code != "call_stopped" {
		t.Fatalf("terminal: %+v", ev)
	}
	raw, err := os.ReadFile(filepath.Join(root, savedThread))
	if err != nil || string(raw) != fixtureThread || d.thread != fixtureThread {
		t.Fatal("saved chat thread lost")
	}
	d.closeServer()
}

func TestCallStopBeforeReadyIsHonoured(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	work := t.TempDir()
	stop := make(chan struct{}, 1)
	stop <- struct{}{}
	d := daemon{settings: settings{root: t.TempDir(), work: work}, emit: func(event) {}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		f.thread(f.expect("thread/start"), work)
		var saw bool
		forbidTurn(f, &saw) // waits for the next request or EOF; must be no realtime/start
	})
	ev := d.call(ctx, nil, stop)
	d.closeServer()
	if ev.State != "error" || ev.Code != "call_cancelled" {
		t.Fatalf("revoked call: %+v", ev)
	}
}
func TestCallLimits(t *testing.T) {
	if maxCommandLine != 4<<20 || 2*maxDictateText+4096 > maxCommandLine {
		t.Fatal("command line cap")
	}
	if maxDictateText < 4*((24000*30*2+2)/3) {
		t.Fatal("cap too small for 30 s of 24 kHz PCM16")
	}
	if _, ok := decodePCM(base64.StdEncoding.EncodeToString(make([]byte, maxCallChunkBytes)), maxCallChunkBytes); !ok {
		t.Error("200 ms chunk rejected")
	}
	for name, text := range map[string]string{
		"too-long": base64.StdEncoding.EncodeToString(make([]byte, maxCallChunkBytes+2)),
		"odd":      base64.StdEncoding.EncodeToString(make([]byte, 3)),
		"empty":    "",
		"not-b64":  "!!!",
	} {
		if _, ok := decodePCM(text, maxCallChunkBytes); ok {
			t.Errorf("%s accepted", name)
		}
	}
}

func TestCallUnsupportedAudioFormatEndsCall(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	work := t.TempDir()
	d := daemon{settings: settings{root: t.TempDir(), work: work, guide: true}, emit: func(event) {}}
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		p := f.expect("thread/start")
		if !strings.Contains(string(p.Params), `"ephemeral":true`) {
			t.Error("call thread is not ephemeral")
		}
		f.thread(p, work)
		p = f.expect("thread/realtime/start")
		var params map[string]any
		if json.Unmarshal(p.Params, &params) != nil || params["threadId"] != fixtureThread ||
			params["outputModality"] != "audio" || params["includeStartupContext"] != false ||
			!strings.Contains(string(p.Params), `"transport":{"type":"websocket"}`) {
			t.Errorf("realtime start params: %s", p.Params)
		}
		f.notice("thread/realtime/started", map[string]any{"version": "v2"})
		f.reply(p, struct{}{})
		f.notice("thread/realtime/outputAudio/delta", map[string]any{"audio": map[string]any{"data": "AAECAw==", "numChannels": 2, "sampleRate": 24000}})
		f.reply(f.expect("thread/realtime/stop"), struct{}{})
		f.notice("thread/realtime/closed", map[string]any{})
	})
	ev := d.call(ctx, nil, nil)
	if ev.Op != "call_start" || ev.State != "error" || ev.Code != "call_audio_format_unsupported" {
		t.Fatalf("unsupported format must fail the call: %+v", ev)
	}
	d.closeServer()
}
func TestCallStopAndSubtitles(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	work := t.TempDir()
	stop := make(chan struct{}, 1)
	audio := make(chan command, 4)
	var events []event
	d := daemon{settings: settings{root: t.TempDir(), work: work, guide: true}, emit: func(e event) {
		events = append(events, e)
		if e.Code == "call_assistant" {
			stop <- struct{}{}
		}
	}}
	audio <- command{Op: "call_audio", Text: "AAECAw=="}
	fixture := func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		f.thread(f.expect("thread/start"), work)
		p := f.expect("thread/realtime/start")
		f.notice("thread/realtime/started", map[string]any{"version": "v2"})
		f.reply(p, struct{}{})
		f.notice("thread/realtime/outputAudio/delta", map[string]any{"audio": map[string]any{"data": "AAECAw==", "numChannels": 1, "sampleRate": 24000}})
		f.notice("thread/realtime/transcript/done", map[string]any{"role": "user", "text": "你好"})
		p = f.expect("thread/realtime/appendAudio")
		if !strings.Contains(string(p.Params), `"numChannels":1`) || !strings.Contains(string(p.Params), `"sampleRate":24000`) ||
			!strings.Contains(string(p.Params), `"threadId":"`+fixtureThread+`"`) {
			t.Errorf("append params: %s", p.Params)
		}
		f.reply(p, struct{}{})
		f.notice("thread/realtime/transcript/done", map[string]any{"role": "assistant", "text": "好的"})
		f.notice("thread/realtime/transcript/done", map[string]any{"role": "system", "text": "ignored"})
		p = f.expect("thread/realtime/stop")
		f.reply(p, struct{}{})
		f.notice("thread/realtime/closed", map[string]any{})
	}
	d.server = newFixture(t, ctx, fixture)
	ev := d.call(ctx, audio, stop)
	if ev.Op != "call_start" || ev.State != "ok" || ev.Code != "call_stopped" {
		t.Fatalf("terminal: %+v", ev)
	}
	var codes []string
	for _, e := range events {
		codes = append(codes, e.Code+":"+e.Text)
	}
	if got := strings.Join(codes, ","); got != "call_ready:,call_audio:AAECAw==,call_user:你好,call_assistant:好的" {
		t.Fatalf("events: %s", got)
	}
	d.closeServer()
}

func TestCallCancellationStopsRealtime(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	callCtx, stopCall := context.WithCancel(ctx)
	work := t.TempDir()
	d := daemon{settings: settings{root: t.TempDir(), work: work, guide: true}, emit: func(e event) {
		if e.Code == "call_ready" {
			stopCall()
		}
	}}
	sawStop := make(chan bool, 1)
	d.server = newFixture(t, ctx, func(f fixtureRPC) {
		f.account("chatgpt")
		f.reply(f.expect("model/list"), map[string]any{"data": []map[string]string{{"model": probeModel}}})
		f.thread(f.expect("thread/start"), work)
		p := f.expect("thread/realtime/start")
		f.notice("thread/realtime/started", map[string]any{"version": "v2"})
		f.reply(p, struct{}{})
		p = f.expect("thread/realtime/stop")
		sawStop <- true
		f.reply(p, struct{}{})
	})
	ev := d.call(callCtx, nil, nil)
	if ev.State != "error" || ev.Code != "call_cancelled" {
		t.Fatalf("cancel: %+v", ev)
	}
	select {
	case <-sawStop:
	case <-time.After(3 * time.Second):
		t.Fatal("cancelled call did not stop realtime")
	}
	d.closeServer()
}
