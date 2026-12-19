package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"syscall"
	"unicode/utf8"
)

const (
	maxChatRecords = 100
	maxChatFile    = 512 * 1024
	maxChatText    = 4096
)

type chatRecord struct {
	Role   string `json:"role"`
	Text   string `json:"text"`
	Status string `json:"status,omitempty"`
	ID     string `json:"id,omitempty"`
}

type transcript struct {
	dir     string
	mu      sync.Mutex
	records []chatRecord
}

func loadTranscript(dir string) (*transcript, error) {
	chat := &transcript{dir: dir}
	data, err := readConsoleFile(filepath.Join(dir, "chat.jsonl"), maxChatFile)
	if errors.Is(err, os.ErrNotExist) {
		return chat, nil
	}
	if err != nil {
		return nil, err
	}
	scanner := bufio.NewScanner(bytes.NewReader(data))
	for scanner.Scan() {
		var record chatRecord
		if json.Unmarshal(scanner.Bytes(), &record) != nil {
			return nil, fmt.Errorf("invalid chat transcript")
		}
		chat.records = append(chat.records, record)
	}
	return chat, scanner.Err()
}

func (chat *transcript) publish(record chatRecord) error {
	return chat.publishBefore(record, "")
}

func (chat *transcript) publishBefore(record chatRecord, before string) error {
	chat.mu.Lock()
	defer chat.mu.Unlock()
	record.Text = chatText(record.Text)
	if record.Text == "" {
		return nil
	}
	records := append([]chatRecord(nil), chat.records...)
	index, insert := len(records), len(records)
	for i, existing := range records {
		if record.ID != "" && existing.ID == record.ID {
			index = i
			break
		}
		if before != "" && existing.ID == before {
			insert = i
		}
	}
	if index == len(records) {
		records = slices.Insert(records, insert, record)
	} else {
		records[index] = record
	}
	if len(records) > maxChatRecords {
		records = trimChatRecords(records)
	}
	var data bytes.Buffer
	for i := len(records) - 1; i >= 0; i-- {
		line, err := json.Marshal(records[i])
		if err != nil {
			return err
		}
		if data.Len()+len(line)+1 > maxChatFile {
			records = records[i+1:]
			break
		}
		data.Write(line)
		data.WriteByte('\n')
	}
	data.Reset()
	for _, item := range records {
		line, err := json.Marshal(item)
		if err != nil {
			return err
		}
		data.Write(line)
		data.WriteByte('\n')
	}
	if err := writePrivateFile(chat.dir, "chat.jsonl", data.Bytes()); err != nil {
		return err
	}
	chat.records = records
	return nil
}

// Keep the most recent activity visible, but don't let a single automation
// with hundreds of tool events evict the whole spoken conversation.
func trimChatRecords(records []chatRecord) []chatRecord {
	const recentActivity = 32
	if len(records) <= maxChatRecords {
		return records
	}
	drop := len(records) - maxChatRecords
	kept := records[:0]
	for i, record := range records {
		dialogue := record.Role == "user" || record.Role == "assistant"
		if drop > 0 && !dialogue && i < len(records)-recentActivity {
			drop--
			continue
		}
		kept = append(kept, record)
	}
	return kept[drop:]
}

func (chat *transcript) reset() error {
	chat.mu.Lock()
	defer chat.mu.Unlock()
	if err := os.Remove(filepath.Join(chat.dir, ".chat-thread")); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := writeContextUsage(chat.dir, contextUsage{}); err != nil {
		return err
	}
	if err := writePrivateFile(chat.dir, "chat.jsonl", nil); err != nil {
		return err
	}
	chat.records = nil
	if err := os.Remove(filepath.Join(chat.dir, ".chat-owner")); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

var threadIDPattern = regexp.MustCompile(`(?i)^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$`)

func (chat *transcript) threadID() string {
	data, err := readConsoleFile(filepath.Join(chat.dir, ".chat-thread"), 128)
	id := strings.TrimSpace(string(data))
	if err != nil || !threadIDPattern.MatchString(id) {
		return ""
	}
	return id
}

func (chat *transcript) rememberThread(id string) {
	if threadIDPattern.MatchString(id) {
		if err := writePrivateFile(chat.dir, ".chat-thread", []byte(id+"\n")); err != nil {
			fmt.Fprintln(os.Stderr, "agentosd: cannot record chat thread")
		}
	}
}

func chatText(value string) string {
	value = cleanCodexText(value)
	if len(value) > maxChatText {
		end := maxChatText
		for !utf8.RuneStart(value[end]) {
			end--
		}
		value = value[:end] + "\n[内容已截断]"
	}
	return value
}

func readConsoleFile(path string, limit int) ([]byte, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return nil, fmt.Errorf("console record must be a regular file")
	}
	data, err := io.ReadAll(io.LimitReader(file, int64(limit)+1))
	if len(data) > limit {
		return nil, fmt.Errorf("console record exceeds its size limit")
	}
	return data, err
}

func writePrivateFile(dir, name string, data []byte) error {
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() {
		return fmt.Errorf("console directory is unavailable")
	}
	owner, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return fmt.Errorf("cannot determine console directory owner")
	}
	file, err := os.CreateTemp(dir, ".agentos-private-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err := file.Write(data); err != nil {
		return err
	}
	if err := file.Chown(int(owner.Uid), int(owner.Gid)); err != nil {
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), filepath.Join(dir, name))
}
