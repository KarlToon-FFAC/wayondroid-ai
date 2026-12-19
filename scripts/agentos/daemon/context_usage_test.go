package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestContextUsesLastAndResets(t *testing.T) {
	dir := t.TempDir()
	if err := initializeContextUsage(dir); err != nil {
		t.Fatal(err)
	}
	checkContextUsage(t, dir, contextUsage{})
	usage := turnContextUsage{dir: dir, model: "fixture-model"}
	usage.update([]byte(`{"tokenUsage":{"last":{"totalTokens":3000000000},"total":{"totalTokens":4000000000},"modelContextWindow":5000000000}}`))
	want := contextUsage{Used: 3_000_000_000, Limit: 5_000_000_000, Model: "fixture-model"}
	checkContextUsage(t, dir, want)
	usage.update([]byte(`{"tokenUsage":{"total":{"totalTokens":500},"modelContextWindow":1000}}`))
	checkContextUsage(t, dir, want)
	if err := clearContextOnModelChange(dir, "fixture-model"); err != nil {
		t.Fatal(err)
	}
	checkContextUsage(t, dir, want)
	if err := clearContextOnModelChange(dir, "different-model"); err != nil {
		t.Fatal(err)
	}
	checkContextUsage(t, dir, contextUsage{})
	usage.update([]byte(`{"tokenUsage":{"last":{"totalTokens":120},"modelContextWindow":null}}`))
	checkContextUsage(t, dir, contextUsage{Used: 120, Model: "fixture-model"})
	chat := &transcript{dir: dir}
	if err := chat.reset(); err != nil {
		t.Fatal(err)
	}
	checkContextUsage(t, dir, contextUsage{})
}

func checkContextUsage(t *testing.T, dir string, want contextUsage) {
	t.Helper()
	path := filepath.Join(dir, contextFile)
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("context file is not app-private: %v %v", info, err)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var actual contextUsage
	if err := json.Unmarshal(data, &actual); err != nil || actual != want {
		t.Fatalf("context usage: got %q, want %+v (%v)", data, want, err)
	}
}
