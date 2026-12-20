package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

var threadID = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

const savedThread = "thread-id"
const maxReplyBytes = 64 * 1024
const probeModel = "gpt-6.1-terra"

type threadReply struct {
	Model  string  `json:"model"`
	Tier   *string `json:"serviceTier"`
	Thread struct {
		ID string `json:"id"`
	} `json:"thread"`
	CWD      string `json:"cwd"`
	Approval string `json:"approvalPolicy"`
	Provider string `json:"modelProvider"`
	Sandbox  struct {
		Type    string `json:"type"`
		Network bool   `json:"networkAccess"`
	} `json:"sandbox"`
}

func (d *daemon) loadThread() (string, string) {
	file, err := os.Open(filepath.Join(d.root, savedThread))
	if errors.Is(err, os.ErrNotExist) {
		return "", ""
	}
	if err != nil {
		return "", "saved_thread_invalid"
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, 37))
	if err != nil || !threadID.Match(raw) {
		return "", "saved_thread_invalid"
	}
	return string(raw), ""
}

func (d *daemon) requestThread(ctx context.Context, saved string, ephemeral bool) (string, string) {
	method := "thread/start"
	params := map[string]any{"cwd": d.work, "sandbox": "read-only",
		"approvalPolicy": "never", "modelProvider": "openai", "model": probeModel, "serviceTier": nil}
	if saved != "" {
		method = "thread/resume"
		params["threadId"] = saved
		params["excludeTurns"] = true
	} else if ephemeral {
		params["ephemeral"] = true
	}
	var reply threadReply
	if code := d.server.call(ctx, method, params, &reply, nil); code != "" {
		if saved != "" {
			return "", "thread_resume_" + code
		}
		return "", "thread_start_" + code
	}
	if !threadID.MatchString(reply.Thread.ID) || (saved != "" && reply.Thread.ID != saved) {
		return "", "thread_identity_invalid"
	}
	if reply.Model != probeModel || (reply.Tier != nil && *reply.Tier != "" && *reply.Tier != "default" && *reply.Tier != "standard") {
		d.closeServer()
		return "", "terra_standard_not_confirmed"
	}
	if reply.CWD != d.work || reply.Provider != "openai" || reply.Approval != "never" ||
		reply.Sandbox.Type != "readOnly" || reply.Sandbox.Network {
		d.closeServer()
		return "", "thread_permissions_invalid"
	}
	return reply.Thread.ID, ""
}

func (d *daemon) resume(ctx context.Context) event {
	saved, code := d.loadThread()
	if code != "" {
		return failure("resume", code)
	}
	if saved == "" {
		return failure("resume", "saved_thread_missing")
	}
	id, code := d.requestThread(ctx, saved, false)
	if code != "" {
		return failure("resume", code)
	}
	d.thread = id
	return success("resume", "thread_resumed")
}

func turnInput(text string) []map[string]any {
	return []map[string]any{{"type": "text", "text": text, "text_elements": []struct{}{}}}
}

type turnInfo struct {
	ID     string `json:"id"`
	Status string `json:"status"`
}

type chatStream struct {
	op           string
	emit         func(event)
	thread, id   string
	status       string
	streamed     map[string]bool
	sentBytes    int
	sawAgentText bool
}

func (d *daemon) chat(ctx context.Context, text string, controls <-chan command) event {
	return d.turn(ctx, "chat", text, controls)
}

// guide runs on the dedicated --guide daemon only. Its thread is ephemeral,
// kept in memory for this process, and never read from or written to disk.
func (d *daemon) guideTurn(ctx context.Context, text string, controls <-chan command) event {
	if !d.guide {
		return failure("guide", "unsupported_operation")
	}
	return d.turn(ctx, "guide", text, controls)
}

func (d *daemon) turn(ctx context.Context, op, text string, controls <-chan command) event {
	guide := op == "guide"
	if code, authenticated := d.account(ctx); !authenticated {
		return failure(op, code)
	}
	catalog := d.models(ctx)
	if catalog.State != "ok" || !strings.Contains("\n"+catalog.Text+"\n", "\n"+probeModel+"\n") {
		return failure(op, "terra_unavailable")
	}
	if code := d.ensureThread(ctx); code != "" {
		return failure(op, code)
	}
	stream := chatStream{op: op, emit: d.emit, thread: d.thread, streamed: make(map[string]bool)}
	var started struct {
		Turn turnInfo `json:"turn"`
	}
	code := d.server.call(ctx, "turn/start",
		map[string]any{"threadId": d.thread, "input": turnInput(text), "model": probeModel, "serviceTier": nil}, &started, stream.observe)
	if code != "" {
		d.closeServer()
		return failure(op, "turn_start_"+code)
	}
	if started.Turn.ID == "" || (stream.id != "" && stream.id != started.Turn.ID) {
		d.closeServer()
		return failure(op, "turn_identity_invalid")
	}
	stream.id = started.Turn.ID
	d.emit(event{Op: op, State: "info", Code: "turn_started"})
	deadline, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
	for stream.status == "" {
		select {
		case <-deadline.Done():
			d.closeServer()
			return failure(op, "turn_timeout_or_stopped")
		case p, ok := <-d.server.packets:
			if !ok {
				return failure(op, d.server.exitCode())
			}
			stream.observe(p)
		case control := <-controls:
			d.emit(d.controlTurn(deadline, control, &stream))
		}
	}
	if !guide && (stream.status == "completed" || stream.status == "interrupted") &&
		atomicWrite(d.root, savedThread, []byte(d.thread)) != nil {
		return failure(op, "thread_id_write_failed")
	}
	switch stream.status {
	case "completed":
		if !stream.sawAgentText {
			return failure(op, "turn_has_no_text")
		}
		return event{Op: op, State: "done", Code: "turn_completed"}
	case "interrupted":
		return event{Op: op, State: "done", Code: "turn_interrupted"}
	default:
		return failure(op, "turn_failed")
	}
}

func (d *daemon) controlTurn(ctx context.Context, request command, stream *chatStream) event {
	switch request.Op {
	case "steer":
		var result struct {
			TurnID string `json:"turnId"`
		}
		code := d.server.call(ctx, "turn/steer", map[string]any{
			"threadId": stream.thread, "expectedTurnId": stream.id, "input": turnInput(request.Text),
		}, &result, stream.observe)
		if code != "" {
			return failure(request.Op, "turn_steer_"+code)
		}
		if result.TurnID != stream.id {
			return failure(request.Op, "turn_steer_identity_invalid")
		}
		return success(request.Op, "turn_steered")
	case "interrupt":
		code := d.server.call(ctx, "turn/interrupt", map[string]string{
			"threadId": stream.thread, "turnId": stream.id,
		}, nil, stream.observe)
		if code != "" {
			return failure(request.Op, "turn_interrupt_"+code)
		}
		return success(request.Op, "turn_interrupt_accepted")
	default:
		return failure("runtime", "unsupported_operation")
	}
}

type turnNotice struct {
	ThreadID string   `json:"threadId"`
	TurnID   string   `json:"turnId"`
	Turn     turnInfo `json:"turn"`
	ItemID   string   `json:"itemId"`
	Delta    string   `json:"delta"`
	Item     struct {
		Type string `json:"type"`
		ID   string `json:"id"`
		Text string `json:"text"`
	} `json:"item"`
	Usage struct {
		Last struct {
			Total int64 `json:"totalTokens"`
		} `json:"last"`
		Total struct {
			Total int64 `json:"totalTokens"`
		} `json:"total"`
		Context int64 `json:"modelContextWindow"`
	} `json:"tokenUsage"`
}

func (s *chatStream) observe(p packet) {
	if p.Method == "" {
		return
	}
	var notice turnNotice
	if json.Unmarshal(p.Params, &notice) != nil || notice.ThreadID != s.thread {
		return
	}
	if p.Method == "turn/started" && s.id == "" {
		s.id = notice.Turn.ID
	}
	id := notice.TurnID
	if id == "" {
		id = notice.Turn.ID
	}
	if id == "" || id != s.id || s.status != "" {
		return
	}
	switch p.Method {
	case "item/agentMessage/delta":
		if !s.sawAgentText && notice.Delta != "" {
			s.emit(event{Op: s.opName(), State: "info", Code: "first_text_delta"})
		}
		s.streamed[notice.ItemID] = true
		s.append(notice.Delta)
	case "item/completed":
		if notice.Item.Type == "agentMessage" && !s.streamed[notice.Item.ID] {
			s.append(notice.Item.Text)
		}
		delete(s.streamed, notice.Item.ID)
	case "thread/tokenUsage/updated":
		if notice.Usage.Total.Total > 0 {
			s.emit(event{Op: s.opName(), State: "info", Code: "token_usage", Text: fmt.Sprintf(
				"本轮 %d · 累计 %d · 上下文上限 %d",
				notice.Usage.Last.Total, notice.Usage.Total.Total, notice.Usage.Context)})
		}
	case "turn/completed":
		s.status = notice.Turn.Status
	}
}

func (s *chatStream) append(text string) {
	if text == "" {
		return
	}
	s.sawAgentText = true
	s.sentBytes += len(text)
	if s.sentBytes <= maxReplyBytes {
		s.emit(event{Op: s.opName(), State: "delta", Code: "agent_message", Text: text})
	}
}

func (s *chatStream) opName() string {
	if s.op == "" {
		return "chat"
	}
	return s.op
}

// ensureThread is shared by text turns and calls. The guide daemon gets an
// ephemeral in-memory thread; the normal daemon restores the saved chat thread
// or creates one, exactly as ordinary chat does. Both pass the Terra check.
func (d *daemon) ensureThread(ctx context.Context) string {
	if d.thread != "" {
		return ""
	}
	if d.guide {
		id, code := d.requestThread(ctx, "", true)
		if code != "" {
			return code
		}
		d.thread = id
		return ""
	}
	saved, code := d.loadThread()
	if code != "" {
		return code
	}
	id, code := d.requestThread(ctx, saved, false)
	if code != "" {
		return code
	}
	d.thread = id
	return ""
}
