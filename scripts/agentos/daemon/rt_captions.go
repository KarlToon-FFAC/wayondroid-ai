package main

import (
	"strconv"
	"strings"
)

type rtSpeakerState struct {
	assistant  bool
	interrupts int
}

func (s *rtSpeakerState) update(dir, role, text string) {
	if strings.TrimSpace(text) == "" {
		return
	}
	if role == "assistant" {
		s.assistant = true
		return
	}
	if role != "user" || !s.assistant {
		return
	}
	s.assistant = false
	id := realtimeID(dir)
	if id == "" {
		return
	}
	s.interrupts++
	_ = writePrivateFile(dir, "rt.interrupt", []byte(id+"\n"+strconv.Itoa(s.interrupts)+"\n"))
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

func publishRTCaption(dir, role, text string) {
	if role != "user" && role != "assistant" {
		return
	}
	id := realtimeID(dir)
	if id == "" {
		return
	}
	line := strings.Join(strings.Fields(text), " ")
	if line == "" {
		return
	}
	if runes := []rune(line); len(runes) > 500 {
		line = string(runes[len(runes)-500:])
	}
	_ = writePrivateFile(dir, "rt.caption", []byte(id+"\n"+role+"\n"+line+"\n"))
}
