//go:build agentos_live

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type countPCM struct {
	n      atomic.Int64
	voiced atomic.Int64
}

func (c *countPCM) Write(p []byte) (int, error) {
	for i := 0; i+1 < len(p); i += 2 {
		sample := int16(binary.LittleEndian.Uint16(p[i:]))
		if sample > 250 || sample < -250 {
			c.voiced.Add(1)
			break
		}
	}
	c.n.Add(int64(len(p)))
	return len(p), nil
}

// Opt-in only. Run on a guest with non-sensitive content visible and a synthetic fixture.
func TestRealtimeFixture(t *testing.T) {
	const dir = guestRoot + "/rtcheck"
	ctx, cancel := context.WithTimeout(context.Background(), 33*time.Second)
	defer cancel()
	if checkGuest(ctx) != nil {
		t.Skip("Guest only")
	}
	f, err := os.Open(dir + "/test.pcm")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	chat := &transcript{dir: dir}
	if err := writePrivateFile(dir, "rt.status", []byte("fixture READY\n")); err != nil {
		t.Fatal(err)
	}
	defer os.Remove(dir + "/rt.status")
	defer os.Remove(dir + "/rt.caption")
	_ = os.Remove(dir + "/rt.interrupt")
	defer os.Remove(dir + "/rt.interrupt")
	var response strings.Builder
	ctx = context.WithValue(ctx, fixtureTranscriptKey{}, func(part string) { response.WriteString(strings.ToLower(part)) })
	out := &countPCM{}
	input := io.MultiReader(bytes.NewReader(make([]byte, 32000)), f, bytes.NewReader(make([]byte, 32000*34)))
	started := time.Now()
	timing := &realtimeTiming{startedAt: started}
	ctx = context.WithValue(ctx, realtimeTimingKey{}, timing)
	defer func() { timing.mu.Lock(); defer timing.mu.Unlock(); t.Log("stage ms", timing.stages) }()
	sink := &replySink{output: out}
	sink.enabled.Store(true)
	err = bridgeRT(ctx, input, sink, chat, loadModels(guestRoot), func(e string) {
		if e == "connected" {
			t.Log("connected in", time.Since(started))
		}
	})
	t.Log("non-silent audio packets", out.voiced.Load())
	if out.voiced.Load() == 0 {
		t.Error("missing audible packets")
	}
	t.Log("audio bytes received", out.n.Load(), "session result", err)
	log, _ := readConsoleFile(dir+"/realtime-events.log", 32768)
	t.Log(string(log))
	if os.Getenv("AGENTOS_ENVIRONMENT_FIXTURE") == "1" {
		if !strings.Contains(response.String(), "android") {
			t.Fatal("missing Android context")
		}
		return
	}
	if os.Getenv("AGENTOS_BARGE_FIXTURE") == "1" {
		if marker, err := readConsoleFile(dir+"/rt.interrupt", 96); err != nil || !strings.HasPrefix(string(marker), "fixture\n") {
			t.Fatal("missing interrupt")
		}
		if !strings.Contains(response.String(), "banana") {
			t.Fatal("missing new reply")
		}
		return
	}
	if !strings.Contains(string(log), "item/completed mcp agentos/") || !strings.Contains(string(log), "thread/realtime/transcript/done") {
		t.Fatal("no confirmed spoken tool roundtrip")
	}
}
