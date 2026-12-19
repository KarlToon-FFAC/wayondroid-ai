package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestInputTextArgumentsPreserveMultilineUnicode(t *testing.T) {
	tool := findTool("input_text")
	if tool == nil {
		t.Fatal("input_text tool is not registered")
	}
	const raw = `{"text":"你好 🌏\nsecond line\tשלום"}`
	args, err := tool.parseArguments(json.RawMessage(raw))
	if err != nil {
		t.Fatal(err)
	}
	if want := "你好 🌏\nsecond line\tשלום"; args.text != want {
		t.Fatalf("text %q, want %q", args.text, want)
	}
}

func TestInputTextArgumentsRejectUnsafeOrOversizedValues(t *testing.T) {
	tool := findTool("input_text")
	for _, raw := range []string{
		`{"text":""}`,
		`{"text":"bad\u0000text"}`,
		`{"text":"bad\u0001text"}`,
		`{"text":5}`,
	} {
		if _, err := tool.parseArguments(json.RawMessage(raw)); err == nil {
			t.Errorf("accepted invalid input %s", raw)
		}
	}

	tooLong := strings.Repeat("你", 16001)
	encoded, err := json.Marshal(map[string]string{"text": tooLong})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tool.parseArguments(encoded); err == nil {
		t.Fatal("accepted text exceeding the character limit")
	}
	if validDirectText(strings.Repeat("界", 64*1024)) {
		t.Fatal("accepted text exceeding the UTF-8 byte limit")
	}
}
