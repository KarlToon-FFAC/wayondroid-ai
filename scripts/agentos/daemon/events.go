package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"time"
)

const maxEventBytes = 4 * 1024 * 1024

type codexEvent struct {
	Type     string    `json:"type"`
	ThreadID string    `json:"thread_id"`
	Item     codexItem `json:"item"`

	observedAt time.Time
}

type codexItem struct {
	Type       string `json:"type"`
	ID         string `json:"id"`
	CallID     string `json:"call_id"`
	Phase      string `json:"phase"`
	Text       string `json:"text"`
	Server     string `json:"server"`
	Tool       string `json:"tool"`
	Name       string `json:"name"`
	Status     string `json:"status"`
	DurationMS *int64 `json:"durationMs"`
}

type toolProgress struct {
	record              chatRecord
	screenshotStartedAt time.Time
}

type codexEvents struct {
	chat       *transcript
	prefix     string
	line       []byte
	skipLine   bool
	pending    *chatRecord
	onDiskErr  bool
	completed  bool
	failed     bool
	toolStates map[string]toolProgress
}

func newCodexEvents(chat *transcript) *codexEvents {
	return &codexEvents{
		chat: chat, prefix: fmt.Sprintf("turn-%d", time.Now().UnixNano()),
		toolStates: make(map[string]toolProgress),
	}
}

func (out *codexEvents) Write(data []byte) (int, error) {
	size := len(data)
	for len(data) > 0 {
		head, rest, complete := bytes.Cut(data, []byte{'\n'})
		if len(out.line)+len(head) > maxEventBytes {
			out.skipLine = true
			out.line = out.line[:0]
		}
		if !out.skipLine {
			out.line = append(out.line, head...)
		}
		if !complete {
			break
		}
		if !out.skipLine {
			out.consume(out.line)
		}
		out.line = out.line[:0]
		out.skipLine = false
		data = rest
	}
	return size, nil
}

func (out *codexEvents) consume(line []byte) {
	var event codexEvent
	if json.Unmarshal(line, &event) != nil {
		return
	}
	out.accept(event)
}

func (out *codexEvents) accept(event codexEvent) {
	switch event.Type {
	case "thread.started":
		out.chat.rememberThread(event.ThreadID)
	case "turn.started":
		out.publish(chatRecord{Role: "progress", Text: "正在处理…", Status: "running", ID: out.prefix})
	case "turn.completed":
		out.completed = true
		if out.pending != nil {
			record := *out.pending
			record.Role = "assistant"
			record.Status = "completed"
			out.publish(record)
			out.pending = nil
		}
		out.publish(chatRecord{Role: "progress", Text: "处理完成", Status: "completed", ID: out.prefix})
	case "turn.failed":
		out.failed = true
	case "item.started", "item.updated", "item.completed":
		out.consumeItem(event)
	}
}

func (out *codexEvents) appServerItem(method string, item codexItem, observedAt time.Time) {
	switch item.Type {
	case "agentMessage":
		item.Type = "agent_message"
	case "mcpToolCall":
		item.Type = "mcp_tool_call"
	case "dynamicToolCall":
		item.Type = "tool_call"
	default:
		return
	}
	out.accept(codexEvent{Type: strings.Replace(method, "/", ".", 1), Item: item, observedAt: observedAt})
}

func (out *codexEvents) consumeItem(event codexEvent) {
	item := event.Item
	itemHash := sha256.Sum256([]byte(item.ID))
	id := fmt.Sprintf("%s-%x", out.prefix, itemHash[:8])
	switch item.Type {
	case "agent_message":
		if event.Type == "item.started" || (event.Type == "item.updated" && item.Phase == "") {
			return
		}
		text := chatText(item.Text)
		if text == "" {
			return
		}
		role, status := "progress", "running"
		if event.Type == "item.completed" {
			status = "completed"
		}
		switch item.Phase {
		case "final", "final_answer":
			role = "assistant"
			out.pending = nil
		case "", "commentary":
		default:
			return
		}
		record := chatRecord{Role: role, Text: text, Status: status, ID: id}
		if item.Phase == "" {
			out.pending = &record
		}
		out.publish(record)
	case "mcp_tool_call", "tool_call":
		// The protocol may carry images, arguments, and textual results. Only
		// fixed public labels and statuses enter the console transcript.
		out.pending = nil
		name := item.Tool
		if name == "" {
			name = item.Name
		}
		text := "调用工具"
		screenshot := false
		if item.Server == "agentos" || (item.Server == "" && strings.HasPrefix(name, "mcp__agentos__")) {
			name = strings.TrimPrefix(name, "mcp__agentos__")
			text = guestToolLabel(name)
			screenshot = name == "screenshot"
		}
		observedAt := event.observedAt
		if observedAt.IsZero() {
			observedAt = time.Now()
		}
		progress, tracked := out.toolStates[id]
		status := "running"
		if event.Type == "item.completed" {
			status = "completed"
			switch item.Status {
			case "failed", "error", "incomplete":
				status = "failed"
			}
		}
		if screenshot && status == "completed" {
			text = "截图工具完成"
			switch {
			// Recent app-servers report the time spent in the MCP call directly.
			case item.DurationMS != nil && *item.DurationMS >= 0:
				text = fmt.Sprintf("%s · %d 毫秒", text, *item.DurationMS)
			case !progress.screenshotStartedAt.IsZero() && !observedAt.Before(progress.screenshotStartedAt):
				text = fmt.Sprintf("%s · %d 毫秒", text, observedAt.Sub(progress.screenshotStartedAt).Milliseconds())
			}
		}
		record := chatRecord{Role: "tool", Text: text, Status: status, ID: id}
		if status == "running" {
			if tracked || len(out.toolStates) < maxChatRecords {
				progress.record = record
				if screenshot && event.Type == "item.started" && item.ID != "" && progress.screenshotStartedAt.IsZero() {
					progress.screenshotStartedAt = observedAt
				}
				out.toolStates[id] = progress
			}
		} else {
			delete(out.toolStates, id)
		}
		out.publish(record)
	}
}

func guestToolLabel(name string) string {
	switch name {
	case "screenshot":
		return "获取内嵌系统截图"
	case "ui_dump":
		return "读取界面结构"
	case "tap":
		return "点击界面"
	case "double_tap":
		return "双击界面"
	case "long_press":
		return "长按界面"
	case "drag":
		return "拖动界面元素"
	case "two_finger":
		return "执行双指手势"
	case "input_text":
		return "写入文本"
	case "run_ui_script":
		return "执行屏幕自动化"
	case "annotate_screen":
		return "标注屏幕"
	case "end_voice_session":
		return "结束语音会话"
	case "swipe":
		return "滑动界面"
	case "key":
		return "发送按键"
	case "request_approval":
		return "等待用户确认"
	default:
		return "调用内嵌系统工具"
	}
}

func (out *codexEvents) publish(record chatRecord) {
	if err := out.chat.publish(record); err != nil && !out.onDiskErr {
		out.onDiskErr = true
		fmt.Fprintln(os.Stderr, "agentosd: cannot update the chat transcript")
	}
}

func (out *codexEvents) finish(stopped bool, err error) {
	if len(out.line) > 0 && !out.skipLine {
		out.consume(out.line)
	}
	status := "completed"
	switch {
	case stopped:
		status = "stopped"
		out.publish(chatRecord{Role: "progress", Text: "任务已停止", Status: status, ID: out.prefix})
	case err != nil || out.failed || !out.completed:
		status = "failed"
		out.publish(chatRecord{Role: "error", Text: "Codex 未能完成本轮，请重试。", Status: status, ID: out.prefix})
	}
	if status == "completed" {
		// An oversized tool event may have been skipped. Its exact outcome is
		// unknown, so only remove the running state.
		status = "finished"
	}
	for _, tool := range out.toolStates {
		record := tool.record
		record.Status = status
		out.publish(record)
	}
}
