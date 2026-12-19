package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
)

func TestReplyToggle(t *testing.T) {
	var buffer bytes.Buffer
	sink := replySink{output: &buffer}
	for _, enabled := range []bool{false, true, false, true} {
		sink.enabled.Store(enabled)
		if n, e := sink.Write([]byte("a")); n != 1 || e != nil {
			t.Fatal(n, e)
		}
	}
	if buffer.String() != "aa" {
		t.Fatal(buffer.String())
	}
}

func TestRTPlaybackLimitAllowsLongCalls(t *testing.T) {
	sink := replySink{output: io.Discard, limit: maxRTPlaybackBytes}
	oneSecond := make([]byte, 24_000*2)
	if _, err := sink.Write(oneSecond); err != nil || sink.written != 0 {
		t.Fatalf("disabled playback used the file budget: %v", err)
	}
	sink.enabled.Store(true)
	for second := 0; second < 60*60; second++ {
		if _, err := sink.Write(oneSecond); err != nil {
			t.Fatalf("hit the playback limit at second %d: %v", second, err)
		}
	}
	for sink.limit-sink.written >= int64(len(oneSecond)) {
		if _, err := sink.Write(oneSecond); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := sink.Write(oneSecond[:int(sink.limit-sink.written)]); err != nil {
		t.Fatal(err)
	}
	if n, err := sink.Write(oneSecond[:2]); n != 0 || !errors.Is(err, rtPlaybackLimit) || sink.written != sink.limit {
		t.Fatalf("write crossed the file limit: %d, %v", n, err)
	}
}

func TestRTStatusDoesNotPublishErrorDetails(t *testing.T) {
	for _, test := range []struct {
		err  error
		want string
	}{
		{rtStopped, "test CLOSED stopped\n"},
		{rtCancelled, "test CLOSED cancelled\n"},
		{rtRemoteClosed, "test ERROR remote_closed\n"},
		{rtPlaybackLimit, "test ERROR playback_limit\n"},
		{fmt.Errorf("private URI: %w", rtNetworkFailed), "test ERROR network_failed\n"},
		{errors.New("private server payload"), "test ERROR setup_failed\n"},
	} {
		if got := string(rtStatus("test", test.err)); got != test.want {
			t.Errorf("got %q, want %q", got, test.want)
		}
	}
}

func TestRTICERecoversFromDisconnection(t *testing.T) {
	ctx, timing := newTestRTTiming()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var failures []error
	report := func(err error) { failures = append(failures, err) }
	realtimeICEEvent(ctx, webrtc.ICEConnectionStateConnected, report)
	realtimeICEEvent(ctx, webrtc.ICEConnectionStateDisconnected, report)
	realtimeICEEvent(ctx, webrtc.ICEConnectionStateConnected, report)
	if len(failures) != 0 {
		t.Fatalf("transient disconnect ended the call: %v", failures)
	}
	if _, ok := timingFields(t, timing.snapshot(time.Now()))["ice_disconnected"]; !ok {
		t.Fatal("missing ICE disconnection timing")
	}
	realtimeICEEvent(ctx, webrtc.ICEConnectionStateFailed, report)
	cancel()
	realtimeICEEvent(ctx, webrtc.ICEConnectionStateFailed, report)
	if len(failures) != 1 || !errors.Is(failures[0], rtNetworkFailed) {
		t.Fatalf("unexpected failure diagnostics: %v", failures)
	}
}

func TestQuietBacklogPreservesNextWord(t *testing.T) {
	data := make([]byte, 40*inputBytesPerFrame)
	for i := 0; i < 32; i++ {
		data[30*inputBytesPerFrame+i] = 90
	}
	pos := quietBytesToSkip(data)
	pos += quietBytesToSkip(data[pos:])
	if pos != 24*inputBytesPerFrame {
		t.Fatal(pos)
	}
}

func TestLeadingSilence(t *testing.T) {
	for _, before := range []int{0, 4, 80} {
		f, err := os.CreateTemp(t.TempDir(), "pcm")
		if err != nil {
			t.Fatal(err)
		}
		data := make([]byte, (before+32)*inputBytesPerFrame)
		for frame := before; frame < before+2; frame++ {
			for sample := 0; sample < 12; sample++ {
				data[frame*inputBytesPerFrame+sample*2+1] = 8
			}
		}
		if before > 20 {
			// One active frame early in the backlog is a click, not sustained speech.
			for sample := 0; sample < 12; sample++ {
				data[2*inputBytesPerFrame+sample*2+1] = 8
			}
		}
		if _, err := f.Write(data); err != nil {
			t.Fatal(err)
		}
		f.Seek(0, io.SeekStart)
		trimConnectionSilence(f)
		pos, _ := f.Seek(0, io.SeekCurrent)
		if pos != int64(max(0, before-15)*inputBytesPerFrame) {
			t.Fatalf("wrong offset: %d", pos)
		}
		f.Close()
	}
}

func TestSpeedSelection(t *testing.T) {
	dir := t.TempDir()
	state := modelState{Models: []codexModel{
		{Model: "sol", publicModel: publicModel{ID: "sol", IsDefault: true, ServiceTiers: []serviceTier{{"priority"}, {"ultrafast"}}}},
		{Model: "other", publicModel: publicModel{ID: "other", ServiceTiers: []serviceTier{{"priority"}}}},
	}, Selected: "sol"}
	if state.selectSpeed("ultrafast") != nil || state.save(dir) != nil || loadModels(dir).SelectedSpeed != "ultrafast" {
		t.Fatal("lost speed")
	}
	if state.selectModel("other") != nil || state.SelectedSpeed != "" || state.selectSpeed("ultrafast") == nil {
		t.Fatal("unsupported tier")
	}
	if state.selectSpeed("priority") != nil || state.SelectedSpeed != "priority" || state.selectSpeed("default") != nil || state.SelectedSpeed != "" {
		t.Fatal("standard reset failed")
	}
}
