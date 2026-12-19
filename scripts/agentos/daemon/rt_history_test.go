package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestRealtimeHistoryRestoresVoiceOnlyExchange(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	spoken := &realtimeTranscript{}
	spoken.speechStarted()
	for _, note := range []realtimeNotification{
		{Role: "assistant", Text: "我记下了。"},
		{Role: "user", Text: "暗号是罗勒。"},
		{Role: "assistant", Text: "我记下了。"}, // Repeated completion after late ASR.
	} {
		if err := spoken.record(chat, note, true); err != nil {
			t.Fatal(err)
		}
	}
	if err := spoken.record(chat, realtimeNotification{Role: "user", Delta: "尚未确认的字幕"}, false); err != nil {
		t.Fatal(err)
	}
	if err := chat.publish(chatRecord{Role: "assistant", Text: "我记下了。", Status: "completed", ID: "handoff"}); err != nil {
		t.Fatal(err)
	}
	if err := chat.publish(chatRecord{Role: "tool", Text: "tool contents"}); err != nil {
		t.Fatal(err)
	}
	chat, err := loadTranscript(chat.dir)
	if err != nil {
		t.Fatal(err)
	}
	if chat.threadID() != "" || len(chat.records) != 4 {
		t.Fatal("voice exchange should be readable before rollout materialization")
	}
	items := realtimeInitialItems(chat, false)
	if len(items) != 3 || items[1] != (realtimeInitialItem{"user", "暗号是罗勒。"}) ||
		items[2] != (realtimeInitialItem{"assistant", "我记下了。"}) {
		t.Fatal("voice exchange order, role or deduplication was lost after reload")
	}
	if isolated := realtimeInitialItems(chat, true); len(isolated) != 1 || isolated[0].Role != "developer" {
		t.Fatal("isolated diagnostic inherited conversation history")
	}
	if err := chat.reset(); err != nil {
		t.Fatal(err)
	}
	if len(realtimeInitialItems(chat, false)) != 1 {
		t.Fatal("new chat replayed the previous conversation")
	}
}

func TestRealtimeHistoryBoundsAndFiltersStartupItems(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	for i := 0; i < 42; i++ {
		chat.records = append(chat.records,
			chatRecord{Role: "user", Text: fmt.Sprintf("发言 %d", i)},
			chatRecord{Role: "assistant", Text: fmt.Sprintf("回复 %d", i)},
		)
	}
	chat.records = append(chat.records,
		chatRecord{Role: "user", Text: "<realtime_delegation>internal payload</realtime_delegation>"},
		chatRecord{Role: "assistant", Text: "partial", Status: "running"},
		chatRecord{Role: "tool", Text: "internal tool payload"},
	)
	if got := len(realtimeInitialItems(chat, false)); got != 85 {
		t.Fatalf("realtime lost short history or carried internal entries: %d items", got)
	}
	for i := range chat.records {
		chat.records[i].Text += strings.Repeat("语", 900)
	}
	items := realtimeInitialItems(chat, false)[1:]
	var size int
	for _, item := range items {
		size += len(item.Text)
		if len(item.Text) > maxRealtimeHistoryItem || !utf8.ValidString(item.Text) {
			t.Fatal("invalid startup item text")
		}
	}
	if size > maxRealtimeHistoryBytes || !strings.HasPrefix(items[len(items)-1].Text, "回复 41") {
		t.Fatal("startup item budget did not retain the newest messages")
	}
}

func TestLongAutomationRetainsRecentVoice(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	chat.records = []chatRecord{{Role: "user", Text: "记住这次行程"}, {Role: "assistant", Text: "好的"}}
	for i := 0; i < 500; i++ {
		chat.records = trimChatRecords(append(chat.records, chatRecord{Role: "tool", Text: fmt.Sprint(i)}))
	}
	items := realtimeInitialItems(chat, false)
	if len(chat.records) != maxChatRecords || chat.records[maxChatRecords-1].Text != "499" ||
		len(items) != 3 || items[1].Text != "记住这次行程" || items[2].Text != "好的" {
		t.Fatal("automation evicted conversation or latest activity")
	}
}

func TestRealtimeShutdownDrainsFinalsAfterStopAcknowledgement(t *testing.T) {
	const thread = "32345678-1234-5678-9abc-0123456789ab"
	packets := make(chan steeringPacket, 4)
	packets <- steeringPacket{ID: []byte(`5`), Result: []byte(`{}`)}
	packets <- steeringPacket{Method: "thread/realtime/transcript/done", Params: []byte(`{"threadId":"other","role":"user","text":"foreign"}`)}
	packets <- steeringPacket{Method: "thread/realtime/transcript/done", Params: []byte(`{"threadId":"` + thread + `","role":"user","text":"late final"}`)}
	packets <- steeringPacket{Method: "thread/realtime/closed", Params: []byte(`{"threadId":"` + thread + `"}`)}
	close(packets)
	chat := &transcript{dir: t.TempDir()}
	spoken := &realtimeTranscript{}
	var wire bytes.Buffer
	shutdownRealtime(steeringRPC{&wire, packets}, thread, "", false, func(note realtimeNotification, done bool) {
		if err := spoken.record(chat, note, done); err != nil {
			t.Fatal(err)
		}
	})
	if !strings.Contains(wire.String(), `"method":"thread/realtime/stop"`) || len(chat.records) != 1 || chat.records[0].Text != "late final" {
		t.Fatal("stop did not retain the final transcript from the correct thread")
	}
}

func TestRealtimeResumePreservesSelectedThread(t *testing.T) {
	const thread = "42345678-1234-5678-9abc-0123456789ab"
	for _, returned := range []string{thread, "52345678-1234-5678-9abc-0123456789ab"} {
		packets := make(chan steeringPacket, 2)
		packets <- steeringPacket{ID: []byte(`1`), Result: []byte(`{}`)}
		packets <- steeringPacket{ID: []byte(`2`), Result: []byte(`{"thread":{"id":"` + returned + `"}}`)}
		close(packets)
		var wire bytes.Buffer
		actual, _, err := setupRealtimeThread(context.Background(), steeringRPC{&wire, packets}, thread, modelState{}, false)
		if !strings.Contains(wire.String(), `"method":"thread/resume"`) || strings.Contains(wire.String(), `"method":"thread/start"`) {
			t.Fatal("existing conversation was not resumed")
		}
		if returned == thread && (err != nil || actual.id != thread) {
			t.Fatal("did not preserve the selected thread")
		}
		if returned != thread && err == nil {
			t.Fatal("app-server substituted a different thread")
		}
	}
}

func TestRealtimeThreadRequiresMaterializedRollout(t *testing.T) {
	const thread = "62345678-1234-5678-9abc-0123456789ab"
	root := t.TempDir()
	dir := filepath.Join(root, "codex-home", "sessions")
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "rollout-fixture-"+thread+".jsonl")
	if realtimeRolloutExists(root, path, thread) {
		t.Fatal("planned rollout path was treated as durable")
	}
	meta := fmt.Sprintf("{\"type\":\"session_meta\",\"payload\":{\"id\":%q,\"cwd\":%q}}\n", thread, root)
	if err := os.WriteFile(path, []byte(meta), 0600); err != nil {
		t.Fatal(err)
	}
	if !realtimeRolloutExists(root, path, thread) {
		t.Fatal("voice-only rollout was not recognized after materialization")
	}
}

func TestConversationOwnerSurvivesTokenRefreshAndRejectsAnotherWorkspace(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "auth.json")
	chat := &transcript{dir: dir}
	owner := func(user, account, refresh string) string {
		t.Helper()
		claims := base64.RawURLEncoding.EncodeToString([]byte(fmt.Sprintf(`{"sub":%q}`, user)))
		auth := fmt.Sprintf(`{"tokens":{"id_token":"head.%s.sig","account_id":%q,"refresh_token":%q}}`, claims, account, refresh)
		if err := os.WriteFile(path, []byte(auth), 0600); err != nil {
			t.Fatal(err)
		}
		return conversationOwner(path)
	}
	first := owner("synthetic-a", "workspace-a", "initial")
	if first == "" || first != owner("synthetic-a", "workspace-a", "rotated") || chat.bindOwner(first) != nil {
		t.Fatal("the active account did not survive token refresh")
	}
	if chat.bindOwner(owner("synthetic-a", "workspace-b", "another")) == nil ||
		chat.bindOwner(owner("synthetic-b", "workspace-a", "another")) == nil {
		t.Fatal("another user or workspace inherited the active conversation")
	}
	if err := os.WriteFile(path, []byte(`{"tokens":{"account_id":"fixture","login_owner_id":"local-login","access_token":"opaque"}}`), 0600); err != nil {
		t.Fatal(err)
	}
	if fallback := conversationOwner(path); fallback == "" || fallback == first {
		t.Fatal("opaque auth did not derive a separate ownership marker")
	}
}

func TestRealtimeArchiveRestoresOnlyForItsOwner(t *testing.T) {
	const thread = "72345678-1234-5678-9abc-0123456789ab"
	chat := &transcript{dir: t.TempDir()}
	root := t.TempDir()
	authDir := filepath.Join(root, "codex-home")
	if err := os.Mkdir(authDir, 0700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(authDir, "auth.json")
	writeOwner := func(login string) {
		t.Helper()
		auth := fmt.Sprintf(`{"tokens":{"account_id":"workspace","login_owner_id":%q}}`, login)
		if err := os.WriteFile(file, []byte(auth), 0600); err != nil {
			t.Fatal(err)
		}
	}
	writeOwner("first-owner")
	if err := chat.bindOwner(conversationOwner(file)); err != nil {
		t.Fatal(err)
	}
	chat.rememberThread(thread)
	if err := (&realtimeTranscript{}).record(chat, realtimeNotification{Role: "user", Text: "remember the earlier conversation"}, true); err != nil {
		t.Fatal(err)
	}
	history := newSessionHistory(root)
	if err := history.save(chat); err != nil {
		t.Fatal(err)
	}
	if err := chat.reset(); err != nil {
		t.Fatal(err)
	}
	history = newSessionHistory(root)
	history.archives = history.readArchives()
	writeOwner("different-owner")
	if err := history.open(chat, thread); err == nil || len(realtimeInitialItems(chat, false)) != 1 {
		t.Fatal("another account was able to restore the saved conversation")
	}
	if err := history.publish(chat); err != nil {
		t.Fatal(err)
	}
	if data, err := readConsoleFile(filepath.Join(chat.dir, "sessions.json"), 4096); err != nil || bytes.Contains(data, []byte(thread)) {
		t.Fatal("another account could see the saved conversation")
	}
	writeOwner("first-owner")
	if err := history.open(chat, thread); err != nil || chat.threadID() != thread {
		t.Fatal("could not reopen the saved conversation for its owner")
	}
	if items := realtimeInitialItems(chat, false); len(items) != 2 || items[1].Text != "remember the earlier conversation" {
		t.Fatal("reopened conversation did not retain the spoken message")
	}
}
