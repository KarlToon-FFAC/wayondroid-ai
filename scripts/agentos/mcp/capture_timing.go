package main

import (
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// Per-stdio-server timings. The final interval includes Base64 serialization
// and stdout backpressure, not any Codex network upload or model processing.
type captureTiming struct {
	dir              string
	start, encodedAt time.Time
	grab, encode     int64
	size             int
	pngOnly          bool
}

func (m *captureTiming) begin() {
	if m == nil {
		return
	}
	m.start = time.Now()
	m.encodedAt = time.Time{}
	m.grab, m.encode, m.size = 0, 0, 0
	m.publish("capture", 0)
}

func (m *captureTiming) captured() {
	if m == nil || m.start.IsZero() {
		return
	}
	m.grab = time.Since(m.start).Milliseconds()
	if m.grab >= 250 {
		m.publish("encode", 0)
	}
}

func (m *captureTiming) ready(n int) {
	if m == nil || m.start.IsZero() {
		return
	}
	m.encodedAt = time.Now()
	m.encode = m.encodedAt.Sub(m.start).Milliseconds() - m.grab
	m.size = n
	m.publish("write", 0)
}

func (m *captureTiming) finish(ok bool) {
	if m == nil || m.start.IsZero() {
		return
	}
	var handoff int64
	if !m.encodedAt.IsZero() {
		handoff = time.Since(m.encodedAt).Milliseconds()
	} else {
		ok = false
	}
	if ok {
		m.publish("done", handoff)
	} else {
		m.publish("failed", handoff)
	}
	m.start = time.Time{}
}

func (m *captureTiming) publish(phase string, handoff int64) {
	if m.dir == "" {
		return
	}
	dir, err := os.Lstat(m.dir)
	if err != nil || !dir.IsDir() {
		return
	}
	// Only numeric metrics and a fixed stage name. Never include pixels, IDs,
	// arguments, screen text, or raw errors. A failed diagnostic is nonfatal.
	line := fmt.Sprintf("%d %s %d %d %d %d\n", m.start.UnixMilli(), phase, m.grab, m.encode, handoff, m.size)
	_ = writeConsoleRequest(filepath.Join(m.dir, "screenshot.status"), line)
}
