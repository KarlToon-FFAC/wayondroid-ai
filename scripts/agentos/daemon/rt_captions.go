package main

import (
	"fmt"
	"strconv"
	"strings"
	"sync"
)

// Input transcripts can finish after the reply has already started. Only an
// actual speech onset on the media channel can request a playback flush.
func (s *rtCaptions) bufferEvent(event, itemID string) {
	if event != "input_audio_buffer.speech_started" && event != "input_audio_buffer.speech_stopped" && event != "input_audio_buffer.committed" {
		return
	}
	var position int64
	if s.playback != nil {
		position = s.playback.position()
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if event != "input_audio_buffer.speech_started" {
		// A late commit for an earlier input cannot close the next input.
		// The first stop/commit fixes the end even if more audio arrives.
		if !s.speaking || (s.speechID != "" && itemID != "" && s.speechID != itemID) {
			return
		}
		s.speaking = false
		if s.playback != nil && s.id == realtimeID(s.dir) {
			s.writeBoundary(position)
		}
		return
	}
	if s.speaking && (itemID == "" || s.speechID == "" || s.speechID == itemID) {
		return
	}
	if s.id == "" || realtimeID(s.dir) != s.id {
		return
	}
	s.speaking, s.speechID, s.startBytes = true, itemID, position
	if s.onSpeechStart != nil {
		s.onSpeechStart()
	}
	// Reserve the input's position even if the first transcript follows
	// the response. Never reorder an already-open user utterance.
	s.serial++
	s.pendingUser = s.serial
	s.interrupts++
	s.writeBoundary(-1)
}

func (s *rtCaptions) writeBoundary(endBytes int64) {
	marker := s.id + "\n" + strconv.Itoa(s.interrupts) + "\n"
	if s.paired {
		marker += "speech\n"
	}
	if s.playback != nil {
		marker += fmt.Sprintf("%d\n%d\n", s.startBytes, endBytes)
	}
	_ = writePrivateFile(s.dir, "rt.interrupt", []byte(marker))
}

// Negotiate before the peer starts. Older consoles require the exact
// three-line onset marker and do not understand offsets or stop events.
func (s *rtCaptions) trackPlayback(sink *replySink) {
	if !s.paired {
		return
	}
	if data, err := readConsoleFile(s.dir+"/rt.interrupt", 128); err == nil && string(data) == s.id+"\nv3\n" {
		s.playback = sink
	}
}

func realtimeID(dir string) string {
	data, err := readConsoleFile(dir+"/rt.status", 128)
	fields := strings.Fields(string(data))
	if err != nil || len(fields) != 2 || (fields[1] != "CONNECTING" && fields[1] != "READY") {
		return ""
	}
	return fields[0]
}

func realtimePlayback(dir string) bool {
	id := realtimeID(dir)
	return id != "" && readRTID(dir+"/rt.audio") == id
}

type rtCaption struct {
	serial    int
	raw, line string
	open      bool
}

type rtCaptions struct {
	mu                              sync.Mutex
	dir, id                         string
	paired, speaking                bool
	playback                        *replySink
	speechID                        string
	onSpeechStart                   func()
	startBytes                      int64
	serial, pendingUser, interrupts int
	user, assistant                 rtCaption
}

func newRTCaptions(dir, id string) *rtCaptions {
	// New clients prime rt.caption with their session ID before rt.start.
	// Older clients continue to receive the three-line single caption.
	return &rtCaptions{dir: dir, id: id, paired: id != "" && readRTID(dir+"/rt.caption") == id}
}

func (c *rtCaptions) update(note realtimeNotification, done bool) {
	if c.id == "" {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	var current *rtCaption
	switch note.Role {
	case "user":
		current = &c.user
	case "assistant":
		current = &c.assistant
	default:
		return
	}
	wasOpen := current.open
	if done {
		current.open = false
		if strings.TrimSpace(note.Text) == "" {
			return
		}
		current.raw = note.Text
	} else {
		if note.Delta == "" {
			return
		}
		if !wasOpen {
			current.raw = ""
		}
		current.raw += note.Delta
	}
	// Bound the rolling tail without splitting a UTF-8 character.
	if runes := []rune(current.raw); len(runes) > 500 {
		current.raw = string(runes[len(runes)-500:])
	}
	line := strings.Join(strings.Fields(current.raw), " ")
	if line == "" {
		return
	}
	if !wasOpen {
		if note.Role == "user" && c.pendingUser > 0 {
			current.serial, c.pendingUser = c.pendingUser, 0
		} else {
			c.serial++
			current.serial = c.serial
		}
	}
	current.open = !done
	if wasOpen && current.line == line {
		return
	}
	current.line = line
	if realtimeID(c.dir) != c.id {
		return
	}
	data := c.id + "\n" + note.Role + "\n" + line + "\n"
	if c.paired {
		// One atomic snapshot survives coalesced file notifications. Order by
		// first delta, never by the arrival time of an ASR final correction.
		data = fmt.Sprintf("%s\nv2\n%d\n%s\n%d\n%s\n", c.id, c.user.serial, c.user.line, c.assistant.serial, c.assistant.line)
	}
	_ = writePrivateFile(c.dir, "rt.caption", []byte(data))
}
