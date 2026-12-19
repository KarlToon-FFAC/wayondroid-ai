package main

import (
	"context"
	"os"
	"testing"
	"time"
)

func TestMediaRequiresBothEvents(t *testing.T) {
	for _, networkFirst := range []bool{true, false} {
		netReady, ack := make(chan struct{}), make(chan struct{})
		result := make(chan bool, 1)
		go func() { result <- mediaAccepted(context.Background(), netReady, ack) }()
		if networkFirst {
			close(netReady)
		} else {
			close(ack)
		}
		select {
		case <-result:
			t.Fatal("started before both gates")
		case <-time.After(10 * time.Millisecond):
		}
		if networkFirst {
			close(ack)
		} else {
			close(netReady)
		}
		select {
		case ok := <-result:
			if !ok {
				t.Fatal("missing media")
			}
		case <-time.After(time.Second):
			t.Fatal("timeout")
		}
	}
	ctx, stop := context.WithCancel(context.Background())
	stop()
	if mediaAccepted(ctx, nil, nil) {
		t.Fatal("cancelled media")
	}
}

func TestVoiceWakeAfterAtomicPublish(t *testing.T) {
	dir := t.TempDir()
	wake := make(chan struct{}, 1)
	f, err := watchVoiceStart(dir, wake)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	publish := func(name string) {
		t.Helper()
		if err := os.WriteFile(dir+"/temp", []byte("fixture\n"), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(dir+"/temp", dir+"/"+name); err != nil {
			t.Fatal(err)
		}
	}
	publish("rt.audio")
	select {
	case <-wake:
		t.Fatal("non-start marker woke voice")
	case <-time.After(30 * time.Millisecond):
	}
	publish("rt.start")
	select {
	case <-wake:
		if readRTID(dir+"/rt.start") != "fixture" {
			t.Fatal("incomplete request")
		}
	case <-time.After(time.Second):
		t.Fatal("no wakeup")
	}
}
