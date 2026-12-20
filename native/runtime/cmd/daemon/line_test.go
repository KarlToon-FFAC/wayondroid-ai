package main

import (
	"bufio"
	"strings"
	"testing"
)

func TestReadBoundedLineSkipsOversizeWithoutDropping(t *testing.T) {
	big := strings.Repeat("x", 300000)
	r := bufio.NewReaderSize(strings.NewReader("one\n"+big+"\ntwo\r\nlast"), 4096)
	var got []string
	for {
		line, ok := readBoundedLine(r, 100000)
		if !ok {
			break
		}
		if line == nil {
			got = append(got, "<skipped>")
		} else {
			got = append(got, string(line))
		}
	}
	if strings.Join(got, "|") != "one|<skipped>|two|last" {
		t.Fatalf("got %q", got)
	}
}
