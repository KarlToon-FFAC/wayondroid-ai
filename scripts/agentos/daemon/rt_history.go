package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	maxRealtimeHistoryItems = 88
	maxRealtimeHistoryBytes = 20 * 1024
	maxRealtimeHistoryItem  = 2048
)

// Codex stores the workspace ID beside the authenticated user's ID token.
// Keep a stable local ownership marker across token refresh. The token and
// account IDs must never enter the transcript or the realtime start request.
func conversationOwner(authFile string) string {
	data, err := readConsoleFile(authFile, 1024*1024)
	if err != nil {
		return ""
	}
	var auth struct {
		Tokens struct {
			IDToken      string `json:"id_token"`
			AccountID    string `json:"account_id"`
			LoginOwnerID string `json:"login_owner_id"`
			RefreshToken string `json:"refresh_token"`
			AccessToken  string `json:"access_token"`
		} `json:"tokens"`
	}
	if json.Unmarshal(data, &auth) != nil {
		return ""
	}
	userID, accountID := ownerTokenClaims(auth.Tokens.IDToken)
	accessUserID, accessAccountID := ownerTokenClaims(auth.Tokens.AccessToken)
	if userID == "" {
		userID = accessUserID
	}
	if auth.Tokens.AccountID != "" {
		accountID = auth.Tokens.AccountID
	} else if accessAccountID != "" {
		accountID = accessAccountID
	}
	identity := ""
	switch {
	case userID != "":
		identity = "user\n" + userID
	case auth.Tokens.LoginOwnerID != "":
		identity = "login\n" + auth.Tokens.LoginOwnerID
	case auth.Tokens.RefreshToken != "":
		identity = "refresh\n" + auth.Tokens.RefreshToken
	case auth.Tokens.AccessToken != "":
		identity = "access\n" + auth.Tokens.AccessToken
	default:
		return ""
	}
	digest := sha256.Sum256([]byte(accountID + "\n" + identity))
	return hex.EncodeToString(digest[:])
}

// Read local cache metadata for comparison only. Codex validates the actual
// credentials when starting the session.
func ownerTokenClaims(token string) (userID, accountID string) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return "", ""
	}
	data, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return "", ""
	}
	var claims struct {
		Subject string `json:"sub"`
		Auth    struct {
			ChatGPTUserID    string `json:"chatgpt_user_id"`
			UserID           string `json:"user_id"`
			ChatGPTAccountID string `json:"chatgpt_account_id"`
		} `json:"https://api.openai.com/auth"`
	}
	if json.Unmarshal(data, &claims) != nil {
		return "", ""
	}
	userID = claims.Auth.ChatGPTUserID
	if userID == "" {
		userID = claims.Auth.UserID
	}
	if userID == "" {
		userID = claims.Subject
	}
	return userID, claims.Auth.ChatGPTAccountID
}

func (chat *transcript) owner() (string, error) {
	data, err := readConsoleFile(chat.dir+"/.chat-owner", 128)
	if errors.Is(err, os.ErrNotExist) {
		return "", nil
	}
	return strings.TrimSpace(string(data)), err
}

func (chat *transcript) bindOwner(owner string) error {
	chat.mu.Lock()
	defer chat.mu.Unlock()
	ownedBy, err := chat.owner()
	if err != nil {
		return err
	}
	if ownedBy != "" && ownedBy != owner {
		return fmt.Errorf("conversation belongs to a different Codex account")
	}
	if ownedBy == owner {
		return nil
	}
	return writePrivateFile(chat.dir, ".chat-owner", []byte(owner+"\n"))
}

type realtimeInitialItem struct {
	Role string `json:"role"`
	Text string `json:"text"`
}

func realtimeInitialItems(chat *transcript, isolated bool) []realtimeInitialItem {
	items := []realtimeInitialItem{{Role: "developer", Text: realtimeEnvironment}}
	if isolated {
		return items
	}
	chat.mu.Lock()
	defer chat.mu.Unlock()
	var recent []realtimeInitialItem
	remaining := maxRealtimeHistoryBytes
	previousVoice := false
	for i := len(chat.records) - 1; i >= 0 && len(recent) < maxRealtimeHistoryItems; i-- {
		record := chat.records[i]
		text := historyText(record.Role, record.Text)
		if text == "" || strings.HasPrefix(text, "<realtime_delegation>") ||
			(record.Status != "" && record.Status != "completed") {
			continue
		}
		if len(text) > maxRealtimeHistoryItem {
			end := maxRealtimeHistoryItem
			for !utf8.RuneStart(text[end]) {
				end--
			}
			text = text[:end]
		}
		item := realtimeInitialItem{Role: record.Role, Text: text}
		voice := strings.HasPrefix(record.ID, "voice-")
		if len(recent) > 0 && previousVoice != voice && item.Role == "assistant" && recent[len(recent)-1] == item {
			// A spoken reply can also arrive as a completed agent message.
			continue
		}
		if len(text) > remaining {
			break
		}
		recent = append(recent, item)
		previousVoice = voice
		remaining -= len(text)
	}
	for i := len(recent) - 1; i >= 0; i-- {
		items = append(items, recent[i])
	}
	return items
}

type realtimeSpeech struct {
	sequence int
	id       string
	text     string
	open     bool
}

type realtimeTranscript struct {
	mu              sync.Mutex
	user, assistant realtimeSpeech
	sequence        int
	prefix          string
}

func (rt *realtimeTranscript) speechStarted() {
	if rt == nil {
		return
	}
	rt.mu.Lock()
	defer rt.mu.Unlock()
	if !rt.user.open {
		rt.open(&rt.user)
	}
}

func (rt *realtimeTranscript) open(speech *realtimeSpeech) {
	if rt.prefix == "" {
		rt.prefix = fmt.Sprintf("voice-%d", time.Now().UnixNano())
	}
	rt.sequence++
	speech.sequence = rt.sequence
	speech.id = fmt.Sprintf("%s-%d", rt.prefix, rt.sequence)
	speech.open = true
}

func (rt *realtimeTranscript) record(chat *transcript, note realtimeNotification, done bool) error {
	rt.mu.Lock()
	defer rt.mu.Unlock()
	var current, other *realtimeSpeech
	switch note.Role {
	case "user":
		current, other = &rt.user, &rt.assistant
	case "assistant":
		current, other = &rt.assistant, &rt.user
	default:
		return nil
	}
	if !done && note.Delta == "" {
		return nil
	}
	text := historyText(note.Role, note.Text)
	if done && text == "" {
		current.open = false
		return nil
	}
	if done && !current.open && current.sequence > other.sequence && current.text == text {
		return nil
	}
	if !current.open {
		rt.open(current)
	}
	if !done {
		return nil
	}
	before := ""
	if current.sequence < other.sequence {
		before = other.id
	}
	record := chatRecord{Role: note.Role, Text: text, Status: "completed", ID: current.id}
	if err := chat.publishBefore(record, before); err != nil {
		return err
	}
	current.open, current.text = false, text
	return nil
}
