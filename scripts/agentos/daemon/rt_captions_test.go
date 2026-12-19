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
	publishRTCaption(dir, "assistant", "测试\n字幕")
	publishRTCaption(dir, "system", "ignore")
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
	var speech rtSpeakerState
	speech.update(dir, "user", "你好")
	speech.update(dir, "assistant", "我来")
	speech.update(dir, "user", " ")
	if _, err := os.Stat(dir + "/rt.interrupt"); !os.IsNotExist(err) {
		t.Fatal("unexpected interruption")
	}
	speech.update(dir, "user", "先")
	speech.update(dir, "user", "等等")
	if marker, _ := os.ReadFile(dir + "/rt.interrupt"); string(marker) != "test\n1\n" {
		t.Fatal(string(marker))
	}
}
