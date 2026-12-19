//go:build agentos_live

package main

import (
	"context"
	"encoding/binary"
	"os"
	"sync"
	"testing"
	"time"
)

// Opt in explicitly on an idle instance. Only the staged synthetic fixture is
// sent over the existing signed-in transport. Never open the microphone or
// render the reply. No user history, transcript text or media in the results.
func TestRealtimeSyntheticLatency(t *testing.T) {
	if os.Getenv("AGENTOS_SYNTHETIC_LATENCY") != "1" {
		t.Skip("synthetic live test only")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 42*time.Second)
	defer cancel()
	if checkGuest(ctx) != nil || freshRT() {
		t.Fatal("requires an idle test instance")
	}
	const root = guestRoot + "/rtcheck"
	if !regularDirectory(root) {
		t.Fatal("missing test directory")
	}
	clip, err := os.ReadFile(root + "/latency-synthetic.pcm")
	if err != nil || len(clip) < 3200 || len(clip) > 160000 || len(clip)%2 != 0 {
		t.Fatal("expected 16 kHz synthetic mono fixture")
	}
	dir, err := os.MkdirTemp(root, "latency-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(dir)
	for name, data := range map[string]string{"rt.status": "fixture READY\n", "rt.caption": "fixture\n"} {
		if err := writePrivateFile(dir, name, []byte(data)); err != nil {
			t.Fatal(err)
		}
	}
	writer, err := os.Create(dir + "/input.pcm")
	if err != nil {
		t.Fatal(err)
	}
	defer writer.Close()
	reader, err := os.Open(writer.Name())
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	start := time.Now()
	timing := &realtimeTiming{startedAt: start}
	ctx = context.WithValue(ctx, realtimeTimingKey{}, timing)
	out := &timedReply{start: start}
	connected := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		done <- bridgeRT(ctx, reader, out, &transcript{dir: dir}, loadModels(guestRoot), func(e string) {
			if e == "connected" {
				timing.record("peer_connected")
				close(connected)
			}
		})
	}()
	var ends []int64
	defer func() {
		cancel()
		<-done
		t.Logf("fixture end ms %v, reply onset ms %v", ends, out.onsets())
		t.Logf("timing ms\n%s", timing.snapshot(time.Now()))
	}()
	select {
	case <-ctx.Done():
		t.Fatal("connection timeout")
	case err := <-done:
		done <- err
		t.Fatalf("connection failed: %v", err)
	case <-connected:
	}
	// Mirror the app's 20 ms writes and file EOF boundaries. Two turns on
	// one connection separate cold negotiation from steady-state latency.
	begin := time.Now()
	utterance := time.Second
	next := 0
	for frame := 0; ctx.Err() == nil; frame++ {
		at := time.Duration(frame) * audioFrameDuration
		if !waitUntil(ctx, begin.Add(at)) {
			break
		}
		if frame%25 == 0 && freshRT() {
			t.Fatal("user session started")
		}
		var data [inputBytesPerFrame]byte
		offset := int((at-utterance)/audioFrameDuration) * len(data)
		if next < 2 && offset >= 0 && offset < len(clip) {
			copy(data[:], clip[offset:])
			if offset+len(data) >= len(clip) {
				ends = append(ends, time.Since(start).Milliseconds())
				next++
				utterance = at + 9*time.Second
			}
		}
		if _, err := writer.Write(data[:]); err != nil {
			t.Fatal(err)
		}
		if next == 2 && at >= utterance-time.Second {
			break
		}
		select {
		case e := <-done:
			done <- e
			t.Fatalf("early session end: %v", e)
		default:
		}
	}
	if len(ends) != 2 || len(out.onsets()) < 2 {
		t.Error("missing synthetic response")
	}
}

type timedReply struct {
	mu              sync.Mutex
	start, previous time.Time
	heard           []int64
}

func (r *timedReply) onsets() []int64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]int64(nil), r.heard...)
}

func (r *timedReply) Write(b []byte) (int, error) {
	var energy int64
	for i := 0; i+1 < len(b); i += 2 {
		v := int64(int16(binary.LittleEndian.Uint16(b[i:])))
		energy += v * v
	}
	if len(b) > 0 && energy >= 180*180*int64(len(b)/2) {
		r.mu.Lock()
		now := time.Now()
		if now.Sub(r.previous) > 2*time.Second {
			r.heard = append(r.heard, now.Sub(r.start).Milliseconds())
		}
		r.previous = now
		r.mu.Unlock()
	}
	return len(b), nil
}
