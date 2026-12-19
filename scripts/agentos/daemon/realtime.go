package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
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
	Item     struct {
		Type   string `json:"type"`
		Server string `json:"server"`
		Tool   string `json:"tool"`
	} `json:"item"`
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
		return err
	}

	isolated := chat.dir == guestRoot+"/rtcheck" || strings.HasPrefix(chat.dir, guestRoot+"/rtcheck/")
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
		return fmt.Errorf("start Codex realtime app-server: %w", err)
	}
	defer closeServer()
	recordRTStage(ctx, "app_server_started")
	thread, err := setupRealtimeThread(ctx, rpc, savedThread, models, isolated)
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
	workHeartbeat := time.NewTicker(2 * time.Second)
	defer workHeartbeat.Stop()
	defer func() {
		if workSession != "" {
			_ = os.Remove(chat.dir + "/rt.work")
		}
		shutdownRealtime(rpc, thread.id, activeTurn, transportClosed)
	}()
	// Codex v3 requires audio output. The media sink discards it unless opted in.
	outputModality := "audio"
	params := map[string]any{
		"threadId":                  thread.id,
		"version":                   "v3",
		"outputModality":            outputModality,
		"clientManagedHandoffs":     false,
		"includeStartupContext":     !isolated,
		"realtimeStartInstructions": realtimeEnvironment,
		"initialItems":              []map[string]string{{"role": "developer", "text": realtimeEnvironment}},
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
			if activeTurn != "" {
				publishRealtimeWork(chat.dir, workSession, true)
			}
		case <-startupDeadline:
			return fmt.Errorf("Codex did not negotiate the realtime conversation")
		case packet, ok := <-rpc.packets:
			if !ok {
				return fmt.Errorf("Codex realtime app-server exited")
			}
			if packet.answerTo(realtimeSessionStartID) {
				if packet.failed() {
					return fmt.Errorf("Codex rejected the realtime conversation")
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
			if realtimeToolPulse(packet.Method, note.Item.Type) {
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
				publishRealtimeWork(chat.dir, workSession, activeTurn != "")
			}
			switch packet.Method {
			case "thread/realtime/sdp":
				if !answered {
					if !validRealtimeSDP(note.SDP) {
						return fmt.Errorf("Codex returned an invalid realtime answer")
					}
					responseSDP = note.SDP
				}
			case "thread/realtime/error":
				if !answered {
					return fmt.Errorf("Codex realtime conversation could not start")
				}
				if !reportedRealtimeError {
					reportedRealtimeError = true
					_ = chat.publish(chatRecord{Role: "error", Text: "实时语音发生错误。", Status: "failed"})
				}
			case "thread/realtime/closed":
				transportClosed = true
				if !answered {
					return fmt.Errorf("Codex closed realtime before negotiation completed")
				}
				return nil
			case "thread/realtime/transcript/delta", "thread/realtime/transcript/done":
				recordRTTranscript(ctx, note.Role, packet.Method == "thread/realtime/transcript/done", note.Delta != "" || note.Text != "")
				if isolated && packet.Method == "thread/realtime/transcript/done" && note.Role == "assistant" {
					if observe, ok := ctx.Value(fixtureTranscriptKey{}).(func(string)); ok {
						observe(note.Text)
					}
				}
				peer.captions.update(note, packet.Method == "thread/realtime/transcript/done")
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
				publishRealtimeWork(chat.dir, workSession, true)
				if !isolated {
					chat.rememberThread(thread.id)
				}
				usage = turnContextUsage{dir: chat.dir, model: thread.model}
				events = newCodexEvents(chat)
				events.accept(codexEvent{Type: "turn.started"})
			case "item/started", "item/completed":
				if events != nil && note.TurnID == activeTurn {
					events.appServerItem(packet)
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
				publishRealtimeWork(chat.dir, workSession, false)
			}
		}
	}
}

func setupRealtimeThread(ctx context.Context, rpc steeringRPC, savedThread string, models modelState, isolated bool) (steeringThread, error) {
	init := map[string]any{
		"clientInfo":   map[string]string{"name": "agentos_console", "title": "AgentOS Console", "version": "0.1.0"},
		"capabilities": map[string]bool{"experimentalApi": true},
	}
	if err := rpc.request(1, "initialize", init); err != nil {
		return steeringThread{}, err
	}
	var initialized struct{}
	if err := rpc.waitSetup(1, ctx.Done(), &initialized); err != nil {
		return steeringThread{}, err
	}
	if err := rpc.send(map[string]any{"jsonrpc": "2.0", "method": "initialized"}); err != nil {
		return steeringThread{}, err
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
		return steeringThread{}, err
	}
	var result struct {
		Model  string `json:"model"`
		Thread struct {
			ID string `json:"id"`
		} `json:"thread"`
	}
	if err := rpc.waitSetup(2, ctx.Done(), &result); err != nil {
		return steeringThread{}, err
	}
	if !threadIDPattern.MatchString(result.Thread.ID) || (savedThread != "" && result.Thread.ID != savedThread) {
		return steeringThread{}, fmt.Errorf("Codex returned an invalid realtime conversation ID")
	}
	if validModelID(result.Model) {
		model = result.Model
	}
	return steeringThread{id: result.Thread.ID, model: model}, nil
}

func shutdownRealtime(rpc steeringRPC, threadID, turnID string, transportClosed bool) {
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
			if packet.answerTo(realtimeSessionStopID) {
				awaitSession = false
			}
			if packet.answerTo(realtimeInterruptID) && packet.failed() {
				awaitTurn = false
			}
			if packet.Method != "turn/completed" && packet.Method != "thread/realtime/closed" {
				continue
			}
			var note realtimeNotification
			if json.Unmarshal(packet.Params, &note) != nil || note.ThreadID != threadID {
				continue
			}
			if packet.Method == "turn/completed" && note.Turn.ID == turnID {
				awaitTurn = false
			} else if packet.Method == "thread/realtime/closed" {
				awaitSession = false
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
