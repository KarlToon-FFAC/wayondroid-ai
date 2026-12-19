package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

const contextFile = "context.json"

type contextUsage struct {
	Used  int64  `json:"used"`
	Limit int64  `json:"limit"`
	Model string `json:"model"`
}

func writeContextUsage(dir string, usage contextUsage) error {
	data, err := json.Marshal(usage)
	if err != nil {
		return err
	}
	return writePrivateFile(dir, contextFile, append(data, '\n'))
}

func initializeContextUsage(dir string) error {
	_, err := os.Lstat(filepath.Join(dir, contextFile))
	if errors.Is(err, os.ErrNotExist) {
		return writeContextUsage(dir, contextUsage{})
	}
	return err
}

func clearContextOnModelChange(dir, model string) error {
	data, err := readConsoleFile(filepath.Join(dir, contextFile), 1024)
	var previous contextUsage
	if err == nil && json.Unmarshal(data, &previous) == nil && previous.Model == model {
		return nil
	}
	return writeContextUsage(dir, contextUsage{})
}

type turnContextUsage struct {
	dir         string
	model       string
	lastWritten *contextUsage
	loggedError bool
}

func (usage *turnContextUsage) rerouted(params json.RawMessage) {
	var note struct {
		ToModel string `json:"toModel"`
	}
	if json.Unmarshal(params, &note) == nil && validModelID(note.ToModel) {
		usage.model = note.ToModel
	}
}

func (usage *turnContextUsage) update(params json.RawMessage) {
	var note struct {
		TokenUsage struct {
			Last struct {
				TotalTokens *int64 `json:"totalTokens"`
			} `json:"last"`
			ModelContextWindow *int64 `json:"modelContextWindow"`
		} `json:"tokenUsage"`
	}
	if json.Unmarshal(params, &note) != nil || note.TokenUsage.Last.TotalTokens == nil ||
		*note.TokenUsage.Last.TotalTokens < 0 {
		return
	}
	// Last describes the latest model request in this turn. Cumulative usage
	// counts overlapping context repeatedly and is not a window measurement.
	current := contextUsage{Used: *note.TokenUsage.Last.TotalTokens, Model: usage.model}
	if limit := note.TokenUsage.ModelContextWindow; limit != nil && *limit > 0 {
		current.Limit = *limit
	}
	if usage.lastWritten != nil && *usage.lastWritten == current {
		return
	}
	if err := writeContextUsage(usage.dir, current); err != nil {
		if !usage.loggedError {
			fmt.Fprintln(os.Stderr, "agentosd: cannot publish context usage")
			usage.loggedError = true
		}
		return
	}
	usage.lastWritten = &current
}
