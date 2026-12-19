package main

import (
	"bytes"
	"io"
	"os"
	"testing"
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

func TestQuietBacklogPreservesNextWord(t *testing.T) {
	f, err := os.CreateTemp(t.TempDir(), "speech")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	data := make([]byte, 40*inputBytesPerFrame)
	for i := 0; i < 32; i++ {
		data[30*inputBytesPerFrame+i] = 90
	}
	if _, err = f.Write(data); err != nil {
		t.Fatal(err)
	}
	f.Seek(0, io.SeekStart)
	shortenQuietBacklog(f)
	shortenQuietBacklog(f)
	if pos, _ := f.Seek(0, io.SeekCurrent); pos != 24*inputBytesPerFrame {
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
