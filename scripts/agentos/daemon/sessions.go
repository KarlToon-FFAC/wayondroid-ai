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
	"sort"
	"strings"
	"time"
)

const maxSessions = 60

type sessionInfo struct {
	ID        string `json:"id"`
	Title     string `json:"title"`
	UpdatedAt int64  `json:"updatedAt"`
	owner     string
}

type archivedSession struct {
	sessionInfo
	Owner string `json:"owner,omitempty"`
}

type indexedSession struct {
	sessionInfo
	path string
}

type sessionHistory struct {
	root     string
	archives map[string]sessionInfo
	imports  map[string]indexedSession
}

func newSessionHistory(root string) *sessionHistory {
	return &sessionHistory{root: root, archives: make(map[string]sessionInfo)}
}

func (history *sessionHistory) archiveDir() string {
	return filepath.Join(history.root, ".console-sessions")
}

func (history *sessionHistory) save(chat *transcript) error {
	chat.mu.Lock()
	defer chat.mu.Unlock()
	id := chat.threadID()
	if id == "" {
		return nil
	}
	var records []chatRecord
	for _, record := range chat.records {
		if value := historyText(record.Role, record.Text); value != "" {
			records = append(records, chatRecord{Role: record.Role, Text: value})
		}
	}
	if len(records) == 0 {
		return nil
	}
	dir := history.archiveDir()
	if err := os.Mkdir(dir, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	if !regularDirectory(dir) {
		return fmt.Errorf("session history directory is unavailable")
	}
	owner, err := chat.owner()
	if err != nil {
		return err
	}
	info := sessionInfo{ID: id, Title: historyTitle(records), UpdatedAt: time.Now().UnixMilli(), owner: owner}
	var data bytes.Buffer
	encoder := json.NewEncoder(&data)
	if err := encoder.Encode(archivedSession{sessionInfo: info, Owner: owner}); err != nil {
		return err
	}
	for _, record := range records {
		if err := encoder.Encode(record); err != nil {
			return err
		}
	}
	if data.Len() > maxChatFile+4096 {
		return fmt.Errorf("saved conversation exceeds its size limit")
	}
	if err := writePrivateFile(dir, id+".jsonl", data.Bytes()); err != nil {
		return err
	}
	history.archives[id] = info
	return nil
}

func (history *sessionHistory) readArchives() map[string]sessionInfo {
	archives := make(map[string]sessionInfo)
	if !regularDirectory(history.archiveDir()) {
		return archives
	}
	files, _ := os.ReadDir(history.archiveDir())
	for _, entry := range files {
		id := strings.TrimSuffix(entry.Name(), ".jsonl")
		if !strings.HasSuffix(entry.Name(), ".jsonl") || !threadIDPattern.MatchString(id) {
			continue
		}
		file, err := openHistoryFile(filepath.Join(history.archiveDir(), entry.Name()))
		if err != nil {
			continue
		}
		var archive archivedSession
		err = json.NewDecoder(io.LimitReader(file, 4096)).Decode(&archive)
		file.Close()
		if err == nil && archive.ID == id {
			info := archive.sessionInfo
			info.owner = archive.Owner
			info.Title = safeHistoryTitle(info.Title)
			archives[id] = info
		}
	}
	return archives
}

func (history *sessionHistory) publish(chat *transcript) error {
	all := make(map[string]sessionInfo)
	owner := conversationOwner(filepath.Join(history.root, "codex-home", "auth.json"))
	for id, found := range history.imports {
		all[id] = found.sessionInfo
	}
	for id, saved := range history.archives {
		if saved.owner == "" || saved.owner == owner {
			all[id] = saved
		} else {
			delete(all, id)
		}
	}
	sessions := make([]sessionInfo, 0, len(all))
	for _, info := range all {
		sessions = append(sessions, info)
	}
	sort.Slice(sessions, func(i, j int) bool {
		if sessions[i].UpdatedAt != sessions[j].UpdatedAt {
			return sessions[i].UpdatedAt > sessions[j].UpdatedAt
		}
		return sessions[i].ID < sessions[j].ID
	})
	if len(sessions) > maxSessions {
		sessions = sessions[:maxSessions]
	}
	data, err := json.Marshal(struct {
		Current  string        `json:"current"`
		Sessions []sessionInfo `json:"sessions"`
	}{chat.threadID(), sessions})
	if err != nil {
		return err
	}
	return writePrivateFile(chat.dir, "sessions.json", append(data, '\n'))
}

func (history *sessionHistory) open(chat *transcript, id string) error {
	if !threadIDPattern.MatchString(id) {
		return fmt.Errorf("invalid conversation ID")
	}
	if id == chat.threadID() {
		return nil
	}
	var records []chatRecord
	owner := conversationOwner(filepath.Join(history.root, "codex-home", "auth.json"))
	current, err := chat.owner()
	if err != nil || (current != "" && owner != current) {
		return fmt.Errorf("current conversation belongs to a different Codex account")
	}
	if archive, saved := history.archives[id]; saved {
		if archive.owner != "" && archive.owner != owner {
			return fmt.Errorf("saved conversation belongs to a different Codex account")
		}
		records, err = history.archivedRecords(id)
	} else if imported, found := history.imports[id]; found {
		records, err = readImportedRecords(imported, history.root)
	} else {
		return fmt.Errorf("conversation ID is not in session history")
	}
	if err != nil {
		return err
	}
	if err := history.save(chat); err != nil {
		return err
	}
	if owner != "" {
		if err := chat.bindOwner(owner); err != nil {
			return err
		}
	}
	return chat.restore(id, records)
}

func (history *sessionHistory) archivedRecords(id string) ([]chatRecord, error) {
	data, err := readConsoleFile(filepath.Join(history.archiveDir(), id+".jsonl"), maxChatFile+4096)
	if err != nil {
		return nil, err
	}
	decoder := bufio.NewScanner(bytes.NewReader(data))
	var info sessionInfo
	if !decoder.Scan() || json.Unmarshal(decoder.Bytes(), &info) != nil || info.ID != id {
		return nil, fmt.Errorf("invalid saved conversation")
	}
	var records []chatRecord
	for decoder.Scan() {
		var record chatRecord
		if json.Unmarshal(decoder.Bytes(), &record) == nil {
			if text := historyText(record.Role, record.Text); text != "" {
				records = append(records, chatRecord{Role: record.Role, Text: text})
			}
		}
	}
	return records, decoder.Err()
}

func (chat *transcript) restore(id string, records []chatRecord) error {
	chat.mu.Lock()
	defer chat.mu.Unlock()
	if !threadIDPattern.MatchString(id) {
		return fmt.Errorf("invalid conversation ID")
	}
	if len(records) > maxChatRecords {
		records = records[len(records)-maxChatRecords:]
	}
	var data bytes.Buffer
	for index := len(records) - 1; index >= 0; index-- {
		line, err := json.Marshal(records[index])
		if err != nil {
			return err
		}
		if data.Len()+len(line)+1 > maxChatFile {
			records = records[index+1:]
			break
		}
		data.Write(line)
		data.WriteByte('\n')
	}
	data.Reset()
	encoder := json.NewEncoder(&data)
	for _, record := range records {
		if err := encoder.Encode(record); err != nil {
			return err
		}
	}
	if err := writeContextUsage(chat.dir, contextUsage{}); err != nil {
		return err
	}
	previous := chat.threadID()
	if err := writePrivateFile(chat.dir, ".chat-thread", []byte(id+"\n")); err != nil {
		return err
	}
	if err := writePrivateFile(chat.dir, "chat.jsonl", data.Bytes()); err != nil {
		if previous == "" {
			_ = os.Remove(filepath.Join(chat.dir, ".chat-thread"))
		} else {
			_ = writePrivateFile(chat.dir, ".chat-thread", []byte(previous+"\n"))
		}
		return err
	}
	chat.records = records
	return nil
}

func historyTitle(records []chatRecord) string {
	for _, record := range records {
		if record.Role == "user" {
			return safeHistoryTitle(record.Text)
		}
	}
	return "未命名会话"
}

func safeHistoryTitle(text string) string {
	title := []rune(strings.Join(strings.Fields(historyText("user", text)), " "))
	if len(title) == 0 {
		return "未命名会话"
	}
	if len(title) > 72 {
		return string(title[:71]) + "…"
	}
	return string(title)
}
