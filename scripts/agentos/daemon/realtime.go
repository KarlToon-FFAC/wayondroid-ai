package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	realtimeSessionStartID = 3
	realtimeInterruptID    = 4
	realtimeSessionStopID  = 5
	maxRealtimeSDP         = 128 * 1024
)

type fixtureTranscriptKey struct{}

type realtimeNotification struct {
	ThreadID string       `json:"threadId"`
	TurnID   string       `json:"turnId"`
	Turn     steeringTurn `json:"turn"`
	SDP      string       `json:"sdp"`
	Role     string       `json:"role"`
	Delta    string       `json:"delta"`
	Text     string       `json:"text"`
	Item     codexItem    `json:"item"`
}

func publishRealtimeWork(dir, sessionID string, running bool) {
	if sessionID == "" {
		return
	}
	state := "PULSE"
	if running {
		state = "RUNNING"
	}
	_ = writePrivateFile(dir, "rt.work", []byte(sessionID+" "+state+"\n"))
}

func realtimeToolPulse(method, itemType string) bool {
	switch method {
	case "thread/realtime/itemAdded":
		return itemType == "handoff_request" || itemType == "function_call"
	case "item/started", "item/completed":
		return itemType == "mcpToolCall" || itemType == "dynamicToolCall"
	default:
		return false
	}
}

// Direct realtime tool calls can run without a Codex turn/started event.
// Track their lifetimes separately. Expire orphaned calls rather than leave
// the border on for the rest of a long voice session.
type realtimeWork map[string]time.Time

func (work realtimeWork) observe(method string, item codexItem, now time.Time) bool {
	switch {
	case method == "thread/realtime/itemAdded" && item.Type == "handoff_request":
		work["handoff"] = now.Add(8 * time.Second)
	case method == "thread/realtime/itemAdded" && item.Type == "function_call":
		work["call:"+item.CallID] = now.Add(60 * time.Second)
	case method == "thread/realtime/itemAdded" && item.Type == "function_call_output":
		delete(work, "call:"+item.CallID)
	case method == "item/started" && realtimeToolPulse(method, item.Type):
		work["item:"+item.ID] = now.Add(60 * time.Second)
	case method == "item/completed" && realtimeToolPulse(method, item.Type):
		delete(work, "item:"+item.ID)
	default:
		return false
	}
	return true
}

func (work realtimeWork) running(now time.Time) bool {
	for id, until := range work {
		if !now.Before(until) {
			delete(work, id)
		}
	}
	return len(work) != 0
}

func recordRTTranscript(ctx context.Context, role string, done, hasText bool) {
	if !done && !hasText {
		return
	}
	switch role {
	case "user":
		if hasText {
			recordRTStage(ctx, "first_user_transcript")
		}
		if done {
			recordRTPoint(ctx, rtUserDone)
		} else {
			recordRTPoint(ctx, rtUserDelta)
		}
	case "assistant":
		if hasText {
			recordRTStage(ctx, "first_assistant_transcript")
		}
		if done {
			recordRTPoint(ctx, rtAssistantDone)
		} else {
			recordRTPoint(ctx, rtAssistantDelta)
		}
	}
}

func runRealtimeCodex(ctx context.Context, awaitPeer func() (realtimePeer, error), chat *transcript, models modelState) (sessionErr error) {
	if err := ctx.Err(); err != nil {
		return err
	}
	if chat == nil {
		return fmt.Errorf("invalid realtime conversation setup")
	}
	if err := checkTaskAuth(guestRoot + "/codex-home/auth.json"); err != nil {
		return rtAuth
	}
	isolated := chat.dir == guestRoot+"/rtcheck" || strings.HasPrefix(chat.dir, guestRoot+"/rtcheck/")
	owner := conversationOwner(guestRoot + "/codex-home/auth.json")
	if !isolated {
		if chat.bindOwner(owner) != nil {
			return rtAccountChanged
		}
	}
	savedThread := chat.threadID()
	if isolated {
		savedThread = ""
		chat = &transcript{dir: chat.dir}
		if err := writePrivateFile(chat.dir, "chat.jsonl", nil); err != nil {
			return fmt.Errorf("initialize isolated realtime transcript: %w", err)
		}
		traceRealtime(chat.dir, "session/start")
	}
	rpc, closeServer, err := startSteeringRPC()
	if err != nil {
		return rtSetupFailed
	}
	defer closeServer()
	recordRTStage(ctx, "app_server_started")
	thread, rolloutPath, err := setupRealtimeThread(ctx, rpc, savedThread, models, isolated)
	if err != nil {
		return err
	}
	recordRTStage(ctx, "thread_ready")
	peer, err := awaitPeer()
	if err != nil {
		return err
	}
	if peer.answer == nil || !validRealtimeSDP(peer.offer) {
		return fmt.Errorf("invalid realtime conversation setup")
	}
	var activeTurn string
	var transportClosed bool
	workSession := realtimeID(chat.dir)
	work := make(realtimeWork)
	currentCall := func() bool {
		return workSession == "" || realtimeID(chat.dir) == workSession
	}
	spoken := peer.transcript
	if spoken == nil {
		spoken = &realtimeTranscript{}
	}
	boundThread := savedThread != ""
	bindMaterializedThread := func() {
		if !isolated && !boundThread && currentCall() && realtimeRolloutExists(guestRoot, rolloutPath, thread.id) {
			chat.rememberThread(thread.id)
			boundThread = chat.threadID() == thread.id
		}
	}
	recordTranscript := func(note realtimeNotification, done bool) {
		if isolated || !currentCall() {
			return
		}
		if err := spoken.record(chat, note, done); err != nil {
			fmt.Fprintln(os.Stderr, "agentosd: cannot save the realtime transcript")
		}
		if done {
			bindMaterializedThread()
		}
	}
	workHeartbeat := time.NewTicker(2 * time.Second)
	defer workHeartbeat.Stop()
	defer func() {
		if workSession != "" && currentCall() {
			_ = os.Remove(chat.dir + "/rt.work")
		}
		shutdownRealtime(rpc, thread.id, activeTurn, transportClosed, recordTranscript)
		// thread/start advertises the planned path even when there is no
		// rollout yet. A pure voice exchange can materialize it during stop.
		bindMaterializedThread()
	}()
	// Codex v3 requires audio output. The media sink discards it unless opted in.
	outputModality := "audio"
	initialItems := realtimeInitialItems(chat, isolated)
	recordRTContext(ctx, savedThread != "", len(initialItems)-1)
	params := map[string]any{
		"threadId":                  thread.id,
		"version":                   "v3",
		"outputModality":            outputModality,
		"clientManagedHandoffs":     false,
		"includeStartupContext":     false,
		"realtimeStartInstructions": realtimeEnvironment,
		"initialItems":              initialItems,
		"transport":                 map[string]string{"type": "webrtc", "sdp": peer.offer},
	}
	if err := rpc.request(realtimeSessionStartID, "thread/realtime/start", params); err != nil {
		return fmt.Errorf("request realtime conversation: %w", err)
	}
	recordRTStage(ctx, "remote_start_sent")

	startup := time.NewTimer(35 * time.Second)
	defer startup.Stop()
	startupDeadline := startup.C
	var accepted, answered bool
	var reportedRealtimeError bool
	var responseSDP string
	var events *codexEvents
	var usage turnContextUsage
	defer func() {
		if events != nil {
			events.finish(ctx.Err() != nil || sessionErr == nil, sessionErr)
		}
	}()
	for {
		if responseSDP != "" && !answered {
			if err := ctx.Err(); err != nil {
				return err
			}
			if err := peer.answer(responseSDP); err != nil {
				return fmt.Errorf("deliver realtime answer: %w", err)
			}
			answered, responseSDP = true, ""
			recordRTStage(ctx, "remote_answer_applied")
		}
		if accepted && answered && startupDeadline != nil {
			startup.Stop()
			startupDeadline = nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-workHeartbeat.C:
			bindMaterializedThread()
			if (activeTurn != "" || work.running(time.Now())) && currentCall() {
				publishRealtimeWork(chat.dir, workSession, true)
			}
		case <-startupDeadline:
			return rtStartupTimeout
		case packet, ok := <-rpc.packets:
			if !ok {
				transportClosed = true
				return rtAppServerExited
			}
			if packet.answerTo(realtimeSessionStartID) {
				if packet.failed() {
					return rtRemoteError
				}
				if !accepted {
					accepted = true
					recordRTStage(ctx, "remote_ack")
					close(peer.accepted)
				}
				continue
			}
			if packet.Method != "" && len(packet.ID) != 0 {
				if err := rpc.rejectServerRequest(packet); err != nil {
					return err
				}
				continue
			}
			var note realtimeNotification
			if json.Unmarshal(packet.Params, &note) != nil || note.ThreadID != thread.id {
				continue
			}
			if isolated {
				traceRealtimePacket(chat.dir, packet.Method, note)
			}
			if work.observe(packet.Method, note.Item, time.Now()) {
				switch packet.Method {
				case "thread/realtime/itemAdded":
					switch note.Item.Type {
					case "handoff_request":
						recordRTPoint(ctx, rtHandoffRequest)
					case "function_call":
						recordRTPoint(ctx, rtFunctionCall)
					}
				case "item/started":
					if activeTurn != "" && note.TurnID == activeTurn {
						recordRTPoint(ctx, rtToolStarted)
					}
				}
				publishRealtimeWork(chat.dir, workSession, activeTurn != "" || work.running(time.Now()))
			}
			switch packet.Method {
			case "thread/realtime/started":
				recordRTStage(ctx, "remote_session_started")
			case "thread/realtime/sdp":
				if !answered {
					if !validRealtimeSDP(note.SDP) {
						return fmt.Errorf("Codex returned an invalid realtime answer")
					}
					responseSDP = note.SDP
				}
			case "thread/realtime/error":
				recordRTStage(ctx, "remote_error")
				if !answered {
					return rtRemoteError
				}
				if !reportedRealtimeError {
					reportedRealtimeError = true
					_ = chat.publish(chatRecord{Role: "error", Text: "实时语音发生错误。", Status: "failed"})
				}
			case "thread/realtime/closed":
				transportClosed = true
				return rtRemoteClosed
			case "thread/realtime/transcript/delta", "thread/realtime/transcript/done":
				done := packet.Method == "thread/realtime/transcript/done"
				recordRTTranscript(ctx, note.Role, done, note.Delta != "" || note.Text != "")
				recordTranscript(note, done)
				if isolated && done && note.Role == "assistant" {
					if observe, ok := ctx.Value(fixtureTranscriptKey{}).(func(string)); ok {
						observe(note.Text)
					}
				}
				peer.captions.update(note, done)
			case "turn/started":
				if note.Turn.ID == "" || note.Turn.ID == activeTurn {
					continue
				}
				recordRTStage(ctx, "first_turn_started")
				recordRTPoint(ctx, rtTurnStarted)
				if events != nil {
					events.finish(true, nil)
				}
				activeTurn = note.Turn.ID
				clear(work)
				bindMaterializedThread()
				publishRealtimeWork(chat.dir, workSession, true)
				usage = turnContextUsage{dir: chat.dir, model: thread.model}
				events = newCodexEvents(chat)
				events.accept(codexEvent{Type: "turn.started"})
			case "item/started", "item/completed":
				if events != nil && note.TurnID == activeTurn {
					events.appServerItem(packet.Method, note.Item, packet.observedAt)
				}
			case "thread/tokenUsage/updated":
				if activeTurn != "" && note.TurnID == activeTurn {
					usage.update(packet.Params)
				}
			case "model/rerouted":
				if activeTurn != "" && note.TurnID == activeTurn {
					usage.rerouted(packet.Params)
				}
			case "turn/completed":
				if events == nil || note.Turn.ID != activeTurn {
					continue
				}
				if note.Turn.Status == "completed" {
					events.accept(codexEvent{Type: "turn.completed"})
				}
				events.finish(note.Turn.Status == "interrupted", nil)
				events, activeTurn = nil, ""
				clear(work)
				publishRealtimeWork(chat.dir, workSession, false)
			}
		}
	}
}

func setupRealtimeThread(ctx context.Context, rpc steeringRPC, savedThread string, models modelState, isolated bool) (steeringThread, string, error) {
	init := map[string]any{
		"clientInfo":   map[string]string{"name": "agentos_console", "title": "AgentOS Console", "version": "0.1.0"},
		"capabilities": map[string]bool{"experimentalApi": true},
	}
	if err := rpc.request(1, "initialize", init); err != nil {
		return steeringThread{}, "", err
	}
	var initialized struct{}
	if err := rpc.waitSetup(1, ctx.Done(), &initialized); err != nil {
		return steeringThread{}, "", err
	}
	if err := rpc.send(map[string]any{"jsonrpc": "2.0", "method": "initialized"}); err != nil {
		return steeringThread{}, "", err
	}
	recordRTStage(ctx, "app_server_initialized")
	params := map[string]any{
		"cwd": guestRoot, "sandbox": "read-only", "approvalPolicy": "never",
		"developerInstructions": strings.TrimSpace(strings.TrimSuffix(taskInstructions, "User request:\n")),
	}
	model := models.forTask(savedThread)
	if model != "" {
		params["model"] = model
	}
	if effort := models.effortForTask(); effort != "" {
		params["config"] = map[string]any{"model_reasoning_effort": effort}
	}
	if models.SelectedSpeed != "" {
		params["serviceTier"] = models.SelectedSpeed
	} else if savedThread != "" {
		params["serviceTier"] = nil
	}
	method := "thread/start"
	if savedThread != "" {
		method = "thread/resume"
		params["threadId"] = savedThread
		params["excludeTurns"] = true
	} else if isolated {
		params["ephemeral"] = true
	}
	if err := rpc.request(2, method, params); err != nil {
		return steeringThread{}, "", err
	}
	var result struct {
		Model  string `json:"model"`
		Thread struct {
			ID   string `json:"id"`
			Path string `json:"path"`
		} `json:"thread"`
	}
	if err := rpc.waitSetup(2, ctx.Done(), &result); err != nil {
		return steeringThread{}, "", err
	}
	if !threadIDPattern.MatchString(result.Thread.ID) || (savedThread != "" && result.Thread.ID != savedThread) {
		return steeringThread{}, "", fmt.Errorf("Codex returned an invalid realtime conversation ID")
	}
	if validModelID(result.Model) {
		model = result.Model
	}
	return steeringThread{id: result.Thread.ID, model: model}, result.Thread.Path, nil
}

func realtimeRolloutExists(root, path, threadID string) bool {
	base, err := filepath.Rel(filepath.Join(root, "codex-home", "sessions"), path)
	if err != nil || strings.HasPrefix(base, "..") || !strings.HasSuffix(base, "-"+threadID+".jsonl") {
		return false
	}
	file, err := openHistoryFile(path)
	if err != nil {
		return false
	}
	defer file.Close()
	meta, err := readRolloutMeta(bufio.NewReaderSize(file, sessionRecordBytes), path, root)
	return err == nil && meta.ID == threadID
}

func shutdownRealtime(rpc steeringRPC, threadID, turnID string, transportClosed bool, transcript func(realtimeNotification, bool)) {
	awaitTurn := turnID != "" && rpc.request(realtimeInterruptID, "turn/interrupt", map[string]string{
		"threadId": threadID, "turnId": turnID,
	}) == nil
	awaitSession := !transportClosed && rpc.request(realtimeSessionStopID, "thread/realtime/stop", map[string]string{
		"threadId": threadID,
	}) == nil
	deadline := time.NewTimer(1800 * time.Millisecond)
	defer deadline.Stop()
	for awaitTurn || awaitSession {
		select {
		case <-deadline.C:
			return
		case packet, ok := <-rpc.packets:
			if !ok {
				return
			}
			if packet.Method != "" && len(packet.ID) != 0 {
				if rpc.rejectServerRequest(packet) != nil {
					return
				}
				continue
			}
			if packet.answerTo(realtimeSessionStopID) && packet.failed() {
				awaitSession = false
			}
			if packet.answerTo(realtimeInterruptID) && packet.failed() {
				awaitTurn = false
			}
			var note realtimeNotification
			if json.Unmarshal(packet.Params, &note) != nil || note.ThreadID != threadID {
				continue
			}
			if packet.Method == "turn/completed" && note.Turn.ID == turnID {
				awaitTurn = false
			} else if packet.Method == "thread/realtime/closed" {
				awaitSession = false
			} else if packet.Method == "thread/realtime/transcript/delta" || packet.Method == "thread/realtime/transcript/done" {
				transcript(note, packet.Method == "thread/realtime/transcript/done")
			}
		}
	}
}

func validRealtimeSDP(value string) bool {
	return len(value) <= maxRealtimeSDP && strings.HasPrefix(value, "v=0") &&
		strings.Contains(value, "\nm=audio ") && !strings.ContainsRune(value, '\x00')
}

func traceRealtimePacket(dir, method string, note realtimeNotification) {
	switch method {
	case "thread/realtime/sdp", "thread/realtime/started", "thread/realtime/error", "thread/realtime/closed",
		"thread/realtime/transcript/done", "turn/started", "turn/completed":
		traceRealtime(dir, method)
	case "item/started", "item/completed":
		if note.Item.Type == "mcpToolCall" && note.Item.Server == "agentos" {
			switch note.Item.Tool {
			case "ui_dump", "screenshot", "tap", "swipe", "key", "request_approval":
				traceRealtime(dir, method+" mcp agentos/"+note.Item.Tool)
			}
		}
	}
}

func traceRealtime(dir, line string) {
	const name = "realtime-events.log"
	var data []byte
	if line != "session/start" {
		old, err := readConsoleFile(dir+"/"+name, 32*1024)
		if err != nil || len(old)+len(line)+1 > 32*1024 {
			return
		}
		data = old
	}
	_ = writePrivateFile(dir, name, append(data, (line+"\n")...))
}
