package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"syscall"
)

const (
	sessionPrefixBytes = 384 * 1024
	sessionRecordBytes = 128 * 1024
	sessionImportBytes = 12 * 1024 * 1024
)

var keyBlock = regexp.MustCompile(`(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(-----END [A-Z0-9 ]*PRIVATE KEY-----|$)`)

type rolloutLine struct {
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
}

type rolloutMeta struct {
	ID     string          `json:"id"`
	Cwd    string          `json:"cwd"`
	Source json.RawMessage `json:"source"`
}

func openHistoryFile(path string) (*os.File, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		file.Close()
		return nil, fmt.Errorf("history file is not regular")
	}
	return file, nil
}

func (history *sessionHistory) scanRollouts(ctx context.Context) map[string]indexedSession {
	type candidate struct {
		path     string
		modified int64
	}
	var candidates []candidate
	root := filepath.Join(history.root, "codex-home", "sessions")
	if !regularDirectory(root) {
		return nil
	}
	_ = filepath.WalkDir(root, func(path string, entry fs.DirEntry, err error) error {
		if ctx.Err() != nil || len(candidates) >= 5000 {
			return fs.SkipAll
		}
		if err != nil || entry.Type()&os.ModeSymlink != 0 || entry.IsDir() ||
			!strings.HasPrefix(entry.Name(), "rollout-") || !strings.HasSuffix(entry.Name(), ".jsonl") {
			return nil
		}
		if info, err := entry.Info(); err == nil && info.Mode().IsRegular() {
			candidates = append(candidates, candidate{path, info.ModTime().UnixMilli()})
		}
		return nil
	})
	sort.Slice(candidates, func(i, j int) bool { return candidates[i].modified > candidates[j].modified })
	imports := make(map[string]indexedSession)
	for _, candidate := range candidates[:min(len(candidates), maxSessions*4)] {
		if ctx.Err() != nil || len(imports) >= maxSessions {
			break
		}
		file, err := openHistoryFile(candidate.path)
		if err != nil {
			continue
		}
		reader := bufio.NewReaderSize(io.LimitReader(file, sessionPrefixBytes), sessionRecordBytes)
		meta, err := readRolloutMeta(reader, candidate.path, history.root)
		if err == nil {
			title := ""
			_ = visitRolloutLines(reader, func(line rolloutLine) bool {
				message, _, ok := rolloutMessage(line)
				if ok && message.Role == "user" {
					title = safeHistoryTitle(message.Text)
					return false
				}
				return true
			})
			if title != "" {
				if _, exists := imports[meta.ID]; !exists {
					imports[meta.ID] = indexedSession{sessionInfo{ID: meta.ID, Title: title, UpdatedAt: candidate.modified}, candidate.path}
				}
			}
		}
		file.Close()
	}
	return imports
}

func readRolloutMeta(in *bufio.Reader, path, guestRoot string) (rolloutMeta, error) {
	raw, err := in.ReadSlice('\n')
	if err != nil {
		return rolloutMeta{}, err
	}
	var line rolloutLine
	var meta rolloutMeta
	if json.Unmarshal(raw, &line) != nil || line.Type != "session_meta" ||
		json.Unmarshal(line.Payload, &meta) != nil || !threadIDPattern.MatchString(meta.ID) ||
		filepath.Clean(meta.Cwd) != guestRoot || !strings.HasSuffix(filepath.Base(path), "-"+meta.ID+".jsonl") {
		return rolloutMeta{}, fmt.Errorf("conversation does not belong to this guest workspace")
	}
	var source map[string]json.RawMessage
	if json.Unmarshal(meta.Source, &source) == nil && (source["subagent"] != nil || source["subAgent"] != nil) {
		return rolloutMeta{}, fmt.Errorf("rollout belongs to an internal subagent")
	}
	return meta, nil
}

func readImportedRecords(imported indexedSession, guestRoot string) ([]chatRecord, error) {
	file, err := openHistoryFile(imported.path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	reader := bufio.NewReaderSize(file, sessionRecordBytes)
	meta, err := readRolloutMeta(reader, imported.path, guestRoot)
	if err != nil || meta.ID != imported.ID {
		return nil, fmt.Errorf("unexpected conversation metadata")
	}
	info, err := file.Stat()
	if err != nil {
		return nil, err
	}
	if info.Size() > sessionImportBytes {
		if _, err := file.Seek(-sessionImportBytes, io.SeekEnd); err != nil {
			return nil, err
		}
		reader.Reset(file)
		// The tail may start in the middle of a long tool-result record.
		for {
			_, err := reader.ReadSlice('\n')
			if !errors.Is(err, bufio.ErrBufferFull) {
				if err != nil {
					return nil, err
				}
				break
			}
		}
	}
	var messages, fallback []chatRecord
	err = visitRolloutLines(reader, func(line rolloutLine) bool {
		record, canonical, ok := rolloutMessage(line)
		if !ok {
			return true
		}
		target := &messages
		if !canonical {
			target = &fallback
		}
		if len(*target) == maxChatRecords {
			copy(*target, (*target)[1:])
			*target = (*target)[:maxChatRecords-1]
		}
		*target = append(*target, record)
		return true
	})
	if err != nil {
		return nil, err
	}
	if len(messages) == 0 {
		return fallback, nil
	}
	return messages, nil
}

func visitRolloutLines(reader *bufio.Reader, visit func(rolloutLine) bool) error {
	skip := false
	for {
		data, err := reader.ReadSlice('\n')
		if errors.Is(err, bufio.ErrBufferFull) {
			skip = true
			continue
		}
		if !skip && len(data) > 0 {
			var line rolloutLine
			if json.Unmarshal(data, &line) == nil && !visit(line) {
				return nil
			}
		}
		skip = false
		if errors.Is(err, io.EOF) {
			return nil
		}
		if err != nil {
			return err
		}
	}
}

func rolloutMessage(line rolloutLine) (chatRecord, bool, bool) {
	if line.Type != "response_item" && line.Type != "event_msg" {
		return chatRecord{}, false, false
	}
	var message struct {
		Type, Role, Message, Phase string
		Content                    []struct{ Type, Text string }
	}
	if json.Unmarshal(line.Payload, &message) != nil {
		return chatRecord{}, false, false
	}
	canonical := line.Type == "response_item"
	if canonical {
		if message.Type != "message" || (message.Role != "user" && message.Role != "assistant") {
			return chatRecord{}, false, false
		}
		if message.Role == "assistant" {
			switch message.Phase {
			case "", "commentary", "final", "final_answer":
			default:
				return chatRecord{}, false, false
			}
		}
		var parts []string
		for _, part := range message.Content {
			if (message.Role == "user" && part.Type == "input_text") ||
				(message.Role == "assistant" && part.Type == "output_text") {
				if safe := historyText(message.Role, part.Text); safe != "" {
					parts = append(parts, safe)
				}
			}
		}
		message.Message = strings.Join(parts, "\n")
	} else {
		switch message.Type {
		case "user_message":
			message.Role = "user"
		case "agent_message":
			message.Role = "assistant"
		default:
			return chatRecord{}, false, false
		}
	}
	text := historyText(message.Role, message.Message)
	return chatRecord{Role: message.Role, Text: text}, canonical, text != ""
}

func historyText(role, text string) string {
	if role != "user" && role != "assistant" {
		return ""
	}
	text = strings.TrimSpace(text)
	if role == "user" {
		if strings.HasPrefix(text, "Operate only on the Android Guest.") {
			_, userText, found := strings.Cut(text, "\nUser request:\n")
			if !found {
				return ""
			}
			text = userText
		}
		for _, prefix := range []string{"<environment_context>", "# AGENTS.md", "<user_instructions>", "<permissions instructions>", "<developer_instructions>"} {
			if strings.HasPrefix(strings.TrimSpace(text), prefix) {
				return ""
			}
		}
	}
	return chatText(keyBlock.ReplaceAllString(text, "[redacted]"))
}
