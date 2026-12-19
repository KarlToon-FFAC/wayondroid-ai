package main

import (
	"bytes"
	"errors"
	"testing"
	"time"
)

func TestReplyPackets(t *testing.T) {
	var q replyPackets
	var heard bytes.Buffer
	play := func(data []byte) error { _, err := heard.Write(data); return err }
	push := func(seq uint16, data, want string) {
		t.Helper()
		if err := q.push(seq, []byte(data), play); err != nil || heard.String() != want {
			t.Fatalf("seq %d: got %q, want %q (%v)", seq, heard.String(), want, err)
		}
	}
	push(65534, "A", "A")
	if !q.deadline.IsZero() {
		t.Fatal("extra delay for in-order audio")
	}
	before := time.Now()
	push(0, "C", "A")
	deadline := q.deadline
	if deadline.Before(before) || deadline.After(time.Now().Add(30*time.Millisecond)) {
		t.Fatal("bad deadline")
	}
	push(0, "C", "A")
	push(1, "D", "A")
	if q.deadline != deadline {
		t.Fatal("gap deadline extended")
	}
	push(65535, "B", "ABCD")
	if !q.deadline.IsZero() {
		t.Fatal("gap not cleared")
	}
	push(1, "D", "ABCD")
	push(2, "", "ABCD")
	push(3, "E", "ABCDE")
	push(5, "F", "ABCDE")
	if err := q.flush(play); err != nil || heard.String() != "ABCDEF" || !q.deadline.IsZero() {
		t.Fatal("lost last packet after gap", err)
	}
	push(4, "late", "ABCDEF")
	push(9, "I", "ABCDEF")
	push(7, "G", "ABCDEF")
	push(8, "H", "ABCDEFGHI")
	push(480, "J", "ABCDEFGHIJ")
	if err := q.push(481, []byte("K"), func([]byte) error { return rtPlaybackLimit }); !errors.Is(err, rtPlaybackLimit) {
		t.Fatal("output failure lost", err)
	}
}
