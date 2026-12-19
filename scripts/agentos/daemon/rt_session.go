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
		offer, answer, closePeer, err := newRTPeer(ctx, in, out, event, accepted)
		if err != nil {
			ready <- realtimePeer{err: fmt.Errorf("peer: %w", err)}
			cancel()
			return
		}
		defer closePeer()
		recordRTStage(ctx, "local_offer_ready")
		ready <- realtimePeer{offer: offer, answer: answer, accepted: accepted}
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

type realtimeTiming struct {
	startedAt time.Time
	mu        sync.Mutex
	stages    []string
	written   int
}

func recordRTStage(ctx context.Context, stage string) {
	if timing, ok := ctx.Value(realtimeTimingKey{}).(*realtimeTiming); ok {
		timing.record(stage)
	}
}

func (timing *realtimeTiming) record(stage string) {
	timing.mu.Lock()
	defer timing.mu.Unlock()
	for _, entry := range timing.stages {
		if name, _, _ := strings.Cut(entry, " "); name == stage {
			return
		}
	}
	timing.stages = append(timing.stages, fmt.Sprintf("%s %d", stage, time.Since(timing.startedAt).Milliseconds()))
}

func (timing *realtimeTiming) publish(dir string) {
	timing.mu.Lock()
	count := len(timing.stages)
	if count == timing.written {
		timing.mu.Unlock()
		return
	}
	data := strings.Join(timing.stages, "\n") + "\n"
	timing.mu.Unlock()
	if writePrivateFile(dir, "rt.timing", []byte(data)) == nil {
		timing.written = count
	}
}
