package main

import (
	"os"
	"testing"
)

func TestRealtimeCaptions(t *testing.T) {
	dir := t.TempDir()
	if realtimePlayback(dir) {
		t.Fatal("audio must be opt-in")
	}
	for name, data := range map[string]string{"rt.status": "abc READY\n", "rt.audio": "other\n"} {
		if err := os.WriteFile(dir+"/"+name, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if realtimePlayback(dir) {
		t.Fatal("stale audio marker")
	}
	if err := os.WriteFile(dir+"/rt.audio", []byte("abc\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if !realtimePlayback(dir) {
		t.Fatal("missing audio opt-in")
	}
	c := newRTCaptions(dir, "abc")
	c.update(realtimeNotification{Role: "assistant", Text: "测试\n字幕"}, true)
	c.update(realtimeNotification{Role: "system", Text: "ignore"}, true)
	data, err := readConsoleFile(dir+"/rt.caption", 100)
	if err != nil || string(data) != "abc\nassistant\n测试 字幕\n" {
		t.Fatal(string(data), err)
	}
}

func TestRealtimeBargeIn(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(dir+"/rt.status", []byte("test READY\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(dir+"/rt.caption", []byte("test\n"), 0600); err != nil {
		t.Fatal(err)
	}
	c := newRTCaptions(dir, "test")
	c.update(realtimeNotification{Role: "user", Delta: "你"}, false)
	c.update(realtimeNotification{Role: "assistant", Delta: "我来"}, false)
	c.update(realtimeNotification{Role: "user", Text: "你好"}, true)
	if data, _ := os.ReadFile(dir + "/rt.caption"); string(data) != "test\nv2\n1\n你好\n2\n我来\n" {
		t.Fatalf("%q", data)
	}
	if _, err := os.Stat(dir + "/rt.interrupt"); !os.IsNotExist(err) {
		t.Fatal("unexpected interruption")
	}
	c.bufferEvent("input_audio_buffer.speech_started")
	c.bufferEvent("input_audio_buffer.speech_started")
	c.update(realtimeNotification{Role: "user", Delta: "先"}, false)
	c.update(realtimeNotification{Role: "assistant", Text: "我来处理"}, true)
	c.update(realtimeNotification{Role: "user", Delta: "等等"}, false)
	if data, _ := os.ReadFile(dir + "/rt.caption"); string(data) != "test\nv2\n3\n先等等\n2\n我来处理\n" {
		t.Fatalf("%q", data)
	}
	if marker, _ := os.ReadFile(dir + "/rt.interrupt"); string(marker) != "test\n1\nspeech\n" {
		t.Fatal(string(marker))
	}
	c.update(realtimeNotification{Role: "user", Text: "先等等"}, true)
	c.bufferEvent("input_audio_buffer.speech_stopped")
	c.bufferEvent("input_audio_buffer.speech_started")
	c.bufferEvent("input_audio_buffer.committed")
	c.update(realtimeNotification{Role: "assistant", Text: "可以"}, true)
	c.update(realtimeNotification{Role: "user", Text: "继续"}, true)
	if data, _ := os.ReadFile(dir + "/rt.caption"); string(data) != "test\nv2\n4\n继续\n5\n可以\n" {
		t.Fatalf("%q", data)
	}
	if marker, _ := os.ReadFile(dir + "/rt.interrupt"); string(marker) != "test\n2\nspeech\n" {
		t.Fatalf("%q", marker)
	}
	if err := os.WriteFile(dir+"/rt.status", []byte("new READY\n"), 0600); err != nil {
		t.Fatal(err)
	}
	c.update(realtimeNotification{Role: "user", Text: "stale"}, true)
	c.bufferEvent("input_audio_buffer.speech_started")
	if data, _ := os.ReadFile(dir + "/rt.caption"); string(data) != "test\nv2\n4\n继续\n5\n可以\n" {
		t.Fatal("stale write")
	}
}
