package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"math"
	"math/rand"
	"os"
	"testing"
	"time"
)

func newPCMFile(t *testing.T) *livePCM {
	t.Helper()
	file, err := os.CreateTemp(t.TempDir(), "synthetic")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { file.Close() })
	return &livePCM{file: file}
}

func appendPCM(t *testing.T, in *livePCM, data []byte) {
	t.Helper()
	if n, err := in.file.Write(data); err != nil || n != len(data) {
		t.Fatal(n, err)
	}
}

func readPCM(t *testing.T, in *livePCM, dst []byte, want int) {
	t.Helper()
	n, err := in.readFrame(context.Background(), dst)
	if err != nil || n != want {
		t.Fatalf("got %d bytes, want %d: %v", n, want, err)
	}
}

func tonePCM(frames, hz int) []byte {
	data := make([]byte, frames*inputBytesPerFrame)
	for i := 0; i < len(data)/2; i++ {
		v := int16(9000 * math.Sin(2*math.Pi*float64(i*hz)/16000))
		binary.LittleEndian.PutUint16(data[i*2:], uint16(v))
	}
	return data
}

func TestLivePCMResumesAfterEOF(t *testing.T) {
	in := newPCMFile(t)
	data, dst := tonePCM(1, 153), make([]byte, inputBytesPerFrame)
	readPCM(t, in, dst, 0)
	appendPCM(t, in, data[:139])
	readPCM(t, in, dst, 0)
	appendPCM(t, in, data[139:])
	readPCM(t, in, dst, len(dst))
	if !bytes.Equal(data, dst) {
		t.Fatal("split frame changed")
	}
	for i := 0; i < 100; i++ {
		appendPCM(t, in, data)
		readPCM(t, in, dst, len(dst))
		if !bytes.Equal(data, dst) {
			t.Fatal("unbuffered audio changed")
		}
	}
	appendPCM(t, in, data[:222])
	readPCM(t, in, dst, 0)
	readPCM(t, in, dst, 222)
	if !bytes.Equal(data[:222], dst[:222]) {
		t.Fatal("partial final frame lost")
	}
	readPCM(t, in, dst, 0)
}

func TestLivePCMPersistentBacklog(t *testing.T) {
	// 1 second of old input, then the writer and reader both run at 50 Hz.
	for _, hz := range []int{100, 220, 0} {
		in := newPCMFile(t)
		const ticks = 900
		data := tonePCM(50+ticks, hz)
		if hz == 0 {
			rng := rand.New(rand.NewSource(4))
			for i := 0; i < len(data); i += 2 {
				binary.LittleEndian.PutUint16(data[i:], uint16(int16(rng.NormFloat64()*75)))
			}
		}
		appendPCM(t, in, data[:50*inputBytesPerFrame])
		dst := make([]byte, inputBytesPerFrame)
		var crossings int
		last := int16(0)
		for i := 50; i < 50+ticks; i++ {
			appendPCM(t, in, data[i*inputBytesPerFrame:(i+1)*inputBytesPerFrame])
			readPCM(t, in, dst, len(dst))
			if hz != 0 {
				for j := 0; j < len(dst); j += 2 {
					s := int16(binary.LittleEndian.Uint16(dst[j:]))
					if s > 0 && last <= 0 {
						crossings++
					}
					last = s
				}
			}
		}
		if hz != 0 && math.Abs(float64(crossings-ticks*hz/50)) > 2 {
			t.Errorf("%d Hz pitch changed: %d", hz, crossings)
		}
		backlog := (int64(len(data)) - in.pos) / 32
		t.Logf("synthetic %d Hz (0=noise), 1000 ms initial, %d ms after %d virtual seconds", hz, backlog, ticks/50)
		if backlog < 0 || backlog >= 180 {
			t.Errorf("backlog %d ms", backlog)
		}
	}
}

func TestLivePCMWordsAcrossPause(t *testing.T) {
	in := newPCMFile(t)
	// 6.8 seconds of input accumulated during setup. Keep both words,
	// their boundaries, and the actual end-of-speech pause.
	first, second := tonePCM(10, 100), tonePCM(5, 220)
	pause := make([]byte, 325*inputBytesPerFrame)
	appendPCM(t, in, first)
	appendPCM(t, in, pause)
	appendPCM(t, in, second)
	dst := make([]byte, inputBytesPerFrame)
	seen, quiet := 0, 0
	for i := 0; i < 60; i++ {
		readPCM(t, in, dst, len(dst))
		if activePCMFrame(dst) {
			if quiet > 0 {
				break
			}
			seen++
		} else {
			quiet++
		}
	}
	t.Logf("6800 ms fixture, first word %d packets, pause %d ms, second onset at %d ms", seen, quiet*20, (seen+quiet)*20)
	if seen < 7 || quiet < 20 || quiet > 34 || !bytes.Equal(dst, second[:len(dst)]) {
		t.Fatal("word lost or pause not shortened")
	}
	for i := 1; i < 5; i++ {
		readPCM(t, in, dst, len(dst))
		if !bytes.Equal(dst, second[i*len(dst):(i+1)*len(dst)]) {
			t.Fatal("word tail lost")
		}
	}
}

func TestAudioDeadlineAfterStall(t *testing.T) {
	now := time.Now()
	if deadline := nextAudioDeadline(now, now.Add(2*time.Millisecond)); !deadline.Equal(now.Add(audioFrameDuration)) {
		t.Fatal("clock drift")
	}
	if deadline := nextAudioDeadline(now.Add(-time.Second), now); deadline.Sub(now) < 10*time.Millisecond {
		t.Fatal("packet burst")
	}
}
