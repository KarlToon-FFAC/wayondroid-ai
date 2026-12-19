package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

const fixtureThread = "01234567-1234-5678-9abc-0123456789ab"
const fixtureTurn = "turn-active"

func TestSteeringPacketsSkipOversizedAndCorruptLines(t *testing.T) {
	stream := strings.NewReader(
		`{"method":"item/completed","params":{"item":{"type":"mcpToolCall","result":"` +
			strings.Repeat("x", maxEventBytes) + "\"}}}\n" +
			"{bad json}\n" +
			`{"method":"item/completed","params":{"item":{"type":"mcpToolCall","durationMs":472}}}`)
	packets := readSteeringPackets(context.Background(), stream)
	var received []steeringPacket
	for packet := range packets {
		received = append(received, packet)
	}
	if len(received) != 1 || received[0].observedAt.IsZero() ||
		!strings.Contains(string(received[0].Params), `"durationMs":472`) {
		t.Fatalf("unexpected app-server packets: %+v", received)
	}
}

type testRPCWriter chan steeringPacket

func (w testRPCWriter) Write(data []byte) (int, error) {
	var packet steeringPacket
	if err := json.Unmarshal(data, &packet); err != nil {
		return 0, err
	}
	w <- packet
	return len(data), nil
}

func (w testRPCWriter) expect(t *testing.T, method string) steeringPacket {
	t.Helper()
	select {
	case packet := <-w:
		if packet.Method != method {
			t.Fatalf("expected %s, got %s", method, packet.Method)
		}
		return packet
	case <-time.After(2 * time.Second):
		t.Fatalf("did not receive %s", method)
		return steeringPacket{}
	}
}

func rpcReply(request steeringPacket, result string) steeringPacket {
	return steeringPacket{ID: request.ID, Result: json.RawMessage(result)}
}

func rpcNote(method, content string) steeringPacket {
	return steeringPacket{Method: method, Params: json.RawMessage(content)}
}

func enqueueUpdate(t *testing.T, task *steeringTask, prompt string) {
	t.Helper()
	if accepted, err := task.enqueue(steeringInput{Type: "text", Text: prompt}); err != nil || !accepted {
		t.Fatalf("steer %q could not queue: %v", prompt, err)
	}
}

func finishSteeringTest(t *testing.T, done <-chan error, want error) {
	t.Helper()
	select {
	case err := <-done:
		if !errors.Is(err, want) {
			t.Fatalf("task completion: got %v, want %v", err, want)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("task did not finish")
	}
}

func TestNativeSteerPreservesOriginalAndConversation(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	task := newSteeringTask(chat)
	enqueueUpdate(t, task, "before thread")
	packets := make(chan steeringPacket, 12)
	requests := make(testRPCWriter, 12)
	events := newCodexEvents(chat)
	done := make(chan error, 1)
	go func() {
		done <- task.play(steeringRPC{requests, packets}, steeringInput{Type: "text", Text: "original instruction"},
			fixtureThread, "chosen-model", "high", events)
	}()
	packets <- rpcReply(requests.expect(t, "initialize"), `{}`)
	requests.expect(t, "initialized")
	resume := requests.expect(t, "thread/resume")
	for _, field := range []string{`"approvalPolicy":"never"`, `"sandbox":"read-only"`, `"model":"chosen-model"`, fixtureThread} {
		if !strings.Contains(string(resume.Params), field) {
			t.Fatalf("thread lost setting %q: %s", field, resume.Params)
		}
	}
	packets <- rpcReply(resume, `{"thread":{"id":"`+fixtureThread+`"},"model":"resolved-model"}`)
	first := requests.expect(t, "turn/start")
	if params := string(first.Params); !strings.Contains(params, "original instruction") || !strings.Contains(params, "before thread") ||
		!strings.Contains(params, `"model":"chosen-model"`) || !strings.Contains(params, `"effort":"high"`) {
		t.Fatalf("startup lost original, steer, or model: %s", params)
	}
	packets <- rpcReply(first, `{"turn":{"id":"`+fixtureTurn+`","status":"inProgress"}}`)
	packets <- rpcNote("thread/tokenUsage/updated", `{"threadId":"`+fixtureThread+`","turnId":"`+fixtureTurn+
		`","tokenUsage":{"last":{"totalTokens":120},"total":{"totalTokens":1600},"modelContextWindow":9000}}`)
	enqueueUpdate(t, task, "while running")
	steer := requests.expect(t, "turn/steer")
	if params := string(steer.Params); !strings.Contains(params, `"expectedTurnId":"`+fixtureTurn+`"`) ||
		!strings.Contains(params, "while running") || strings.Contains(params, "original instruction") {
		t.Fatalf("incorrect native steer: %s", params)
	}
	// The first update was explicitly not delivered, and the active turn then
	// ends. Continue with that update and the one that never left the queue.
	enqueueUpdate(t, task, "queued behind delivery")
	packets <- rpcNote("turn/completed", `{"threadId":"`+fixtureThread+`","turn":{"id":"`+fixtureTurn+`","status":"completed"}}`)
	packets <- steeringPacket{ID: steer.ID, Error: json.RawMessage(`{"code":-32600,"message":"no active turn to steer"}`)}
	followUp := requests.expect(t, "turn/start")
	if params := string(followUp.Params); !strings.Contains(params, "while running") ||
		!strings.Contains(params, "queued behind delivery") || strings.Contains(params, "original instruction") {
		t.Fatalf("incorrect safe continuation: %s", params)
	}
	packets <- rpcReply(followUp, `{"turn":{"id":"follow-up","status":"inProgress"}}`)
	packets <- rpcNote("model/rerouted", `{"threadId":"`+fixtureThread+`","turnId":"follow-up","toModel":"routing-target"}`)
	packets <- rpcNote("thread/tokenUsage/updated", `{"threadId":"`+fixtureThread+
		`","turnId":"follow-up","tokenUsage":{"last":{"totalTokens":140},"total":{"totalTokens":2799},"modelContextWindow":null}}`)
	packets <- rpcNote("thread/tokenUsage/updated", `{"threadId":"`+fixtureThread+
		`","turnId":"older-turn","tokenUsage":{"last":{"totalTokens":999},"modelContextWindow":5000}}`)
	packets <- rpcNote("item/completed", `{"threadId":"`+fixtureThread+`","turnId":"follow-up","item":{"id":"hidden","type":"reasoning","text":"PRIVATE"}}`)
	packets <- rpcNote("item/completed", `{"threadId":"`+fixtureThread+`","turnId":"follow-up","item":{"id":"public","type":"mcpToolCall","server":"agentos","tool":"tap","status":"completed","result":"RAW"}}`)
	packets <- rpcNote("item/completed", `{"threadId":"`+fixtureThread+`","turnId":"follow-up","item":{"id":"shot","type":"mcpToolCall","server":"agentos","tool":"screenshot","status":"completed","durationMs":472,"result":{"content":[{"type":"image","data":"RAW"}]}}}`)
	packets <- rpcNote("item/completed", `{"threadId":"`+fixtureThread+`","turnId":"follow-up","item":{"id":"final","type":"agentMessage","phase":"final_answer","text":"已完成调整。"}}`)
	packets <- rpcNote("turn/completed", `{"threadId":"`+fixtureThread+`","turn":{"id":"follow-up","status":"completed"}}`)
	finishSteeringTest(t, done, nil)
	data, err := os.ReadFile(filepath.Join(chat.dir, "chat.jsonl"))
	if err != nil || strings.Contains(string(data), "PRIVATE") || strings.Contains(string(data), "RAW") ||
		!strings.Contains(string(data), "已完成调整。") || !strings.Contains(string(data), "点击界面") ||
		!strings.Contains(string(data), "截图工具完成 · 472 毫秒") {
		t.Fatalf("bad streaming transcript: %s, %v", data, err)
	}
	checkContextUsage(t, chat.dir, contextUsage{Used: 140, Model: "routing-target"})
}

func TestAcceptedSteerDoesNotReplayAndStopInterrupts(t *testing.T) {
	chat := &transcript{dir: t.TempDir()}
	task := newSteeringTask(chat)
	requests := make(testRPCWriter, 12)
	packets := make(chan steeringPacket, 12)
	done := make(chan error, 1)
	go func() {
		done <- task.play(steeringRPC{requests, packets}, steeringInput{Type: "text", Text: "initial", receipt: "voice-initial"},
			"", "", "medium", newCodexEvents(chat))
	}()
	packets <- rpcReply(requests.expect(t, "initialize"), `{}`)
	requests.expect(t, "initialized")
	packets <- rpcReply(requests.expect(t, "thread/start"), `{"thread":{"id":"`+fixtureThread+`"}}`)
	first := requests.expect(t, "turn/start")
	if !strings.Contains(string(first.Params), `"effort":"medium"`) {
		t.Fatalf("new turn missing default effort: %s", first.Params)
	}
	if _, err := os.Stat(filepath.Join(chat.dir, "voice-receipt.json")); !os.IsNotExist(err) {
		t.Fatalf("voice receipt was published before turn/start acknowledgment: %v", err)
	}
	packets <- rpcReply(first, `{"turn":{"id":"`+fixtureTurn+`","status":"inProgress"}}`)
	waitForVoiceReceipt(t, chat.dir, "voice-initial", "delivered")
	if accepted, err := task.enqueue(steeringInput{Type: "text", Text: "do this instead", receipt: "voice-steer"}); err != nil || !accepted {
		t.Fatalf("could not enqueue correlated steer: %v", err)
	}
	steer := requests.expect(t, "turn/steer")
	if _, err := strconv.Atoi(string(steer.ID)); err != nil {
		t.Fatal(err)
	}
	packets <- rpcReply(steer, `{"turnId":"`+fixtureTurn+`"}`)
	waitForVoiceReceipt(t, chat.dir, "voice-steer", "delivered")
	task.interrupt()
	stop := requests.expect(t, "turn/interrupt")
	if !strings.Contains(string(stop.Params), `"turnId":"`+fixtureTurn+`"`) {
		t.Fatalf("wrong stop target: %s", stop.Params)
	}
	packets <- rpcReply(stop, `{}`)
	packets <- rpcNote("turn/completed", `{"threadId":"`+fixtureThread+`","turn":{"id":"`+fixtureTurn+`","status":"interrupted"}}`)
	finishSteeringTest(t, done, errSteeringStopped)
	select {
	case extra := <-requests:
		t.Fatalf("stopped turn replayed %s", extra.Method)
	default:
	}
}

func waitForVoiceReceipt(t *testing.T, dir, id, status string) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	want := `{"id":"` + id + `","status":"` + status + `"}` + "\n"
	var data []byte
	for time.Now().Before(deadline) {
		data, _ = os.ReadFile(filepath.Join(dir, "voice-receipt.json"))
		if string(data) == want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("receipt did not settle to %q: %q", want, data)
}
