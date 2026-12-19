package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
)

const steeringQueueSize = 8

var errSteeringStopped = errors.New("Codex task stopped")

type steeringTask struct {
	speed     string
	chat      *transcript
	mu        sync.Mutex
	open      bool
	updates   chan steeringInput
	receipts  []string
	stop      chan struct{}
	stopOnce  sync.Once
	nextRPCID int
}

type steeringInput struct {
	Type    string `json:"type"`
	Text    string `json:"text"`
	receipt string
}

type steeringTurn struct {
	ID     string `json:"id"`
	Status string `json:"status"`
}

type steeringThread struct {
	id    string
	model string
}

func newSteeringTask(chat *transcript) *steeringTask {
	return &steeringTask{
		chat: chat, open: true, updates: make(chan steeringInput, steeringQueueSize), stop: make(chan struct{}), nextRPCID: 3,
	}
}

func (task *steeringTask) enqueue(input steeringInput) (bool, error) {
	task.mu.Lock()
	defer task.mu.Unlock()
	if !task.open {
		return false, nil
	}
	if len(task.updates) == cap(task.updates) {
		return true, fmt.Errorf("有多条调整正在等待发送，请稍后再试。")
	}
	if err := task.chat.publish(chatRecord{Role: "user", Text: input.Text}); err != nil {
		return true, fmt.Errorf("无法保存调整，请重试。")
	}
	if input.receipt != "" {
		task.receipts = append(task.receipts, input.receipt)
	}
	task.updates <- input
	return true, nil
}

func (task *steeringTask) takeQueued(closeIfEmpty bool) []steeringInput {
	task.mu.Lock()
	defer task.mu.Unlock()
	queued := make([]steeringInput, 0, len(task.updates))
	for len(task.updates) > 0 {
		queued = append(queued, <-task.updates)
	}
	if closeIfEmpty && len(queued) == 0 {
		task.open = false
	}
	return queued
}

func (task *steeringTask) seal() {
	task.mu.Lock()
	defer task.mu.Unlock()
	task.open = false
	for _, receipt := range task.receipts {
		publishVoiceReceipt(task.chat.dir, receipt, "failed")
	}
	task.receipts = nil
}

func (task *steeringTask) reportDelivery(id, status string) {
	if id == "" {
		return
	}
	task.mu.Lock()
	defer task.mu.Unlock()
	for i, receipt := range task.receipts {
		if receipt == id {
			task.receipts = append(task.receipts[:i], task.receipts[i+1:]...)
			publishVoiceReceipt(task.chat.dir, id, status)
			return
		}
	}
}

func (task *steeringTask) interrupt() {
	task.stopOnce.Do(func() { close(task.stop) })
}

func (task *steeringTask) sequence() int {
	id := task.nextRPCID
	task.nextRPCID++
	return id
}

func (task *steeringTask) play(rpc steeringRPC, original steeringInput, savedThread, model, effort string, events *codexEvents) error {
	defer task.seal()
	if original.receipt != "" {
		task.mu.Lock()
		task.receipts = append([]string{original.receipt}, task.receipts...)
		task.mu.Unlock()
	}
	thread, err := task.startThread(rpc, savedThread, model)
	if err != nil {
		return err
	}
	original.Text = realtimeEnvironment + "\n" + taskInstructions + original.Text
	input := append([]steeringInput{original}, task.takeQueued(false)...)
	for {
		var notDelivered steeringInput
		if err := task.playTurn(rpc, thread, model, effort, input, events, &notDelivered); err != nil {
			return err
		}
		queued := task.takeQueued(notDelivered.Text == "")
		if notDelivered.Text != "" {
			queued = append([]steeringInput{notDelivered}, queued...)
		}
		if len(queued) == 0 {
			return nil
		}
		// These updates have not been sent. Start a continuation in the same
		// thread without replaying the original instruction or acknowledged steers.
		events.finish(false, nil)
		*events = *newCodexEvents(task.chat)
		input = queued
	}
}

func (task *steeringTask) startThread(rpc steeringRPC, threadID, model string) (steeringThread, error) {
	initializer := map[string]any{
		"clientInfo": map[string]string{"name": "agentos_console", "title": "AgentOS Console", "version": "0.1.0"},
	}
	if err := rpc.request(1, "initialize", initializer); err != nil {
		return steeringThread{}, err
	}
	var init struct{}
	if err := rpc.waitSetup(1, task.stop, &init); err != nil {
		return steeringThread{}, err
	}
	if err := rpc.request(0, "initialized", struct{}{}); err != nil {
		return steeringThread{}, err
	}
	params := map[string]any{
		"cwd": guestRoot, "sandbox": "read-only", "approvalPolicy": "never",
	}
	if task.speed != "" {
		params["serviceTier"] = task.speed
	} else if threadIDPattern.MatchString(threadID) {
		params["serviceTier"] = nil
	}
	method := "thread/start"
	if threadIDPattern.MatchString(threadID) {
		method = "thread/resume"
		params["threadId"] = threadID
		params["excludeTurns"] = true
	}
	if model != "" {
		params["model"] = model
	}
	if err := rpc.request(2, method, params); err != nil {
		return steeringThread{}, err
	}
	var reply struct {
		Model  string `json:"model"`
		Thread struct {
			ID string `json:"id"`
		} `json:"thread"`
	}
	if err := rpc.waitSetup(2, task.stop, &reply); err != nil {
		return steeringThread{}, err
	}
	if !threadIDPattern.MatchString(reply.Thread.ID) || (method == "thread/resume" && reply.Thread.ID != threadID) {
		return steeringThread{}, fmt.Errorf("Codex app-server returned an invalid conversation ID")
	}
	if validModelID(reply.Model) {
		model = reply.Model
	}
	return steeringThread{id: reply.Thread.ID, model: model}, nil
}

func (task *steeringTask) playTurn(rpc steeringRPC, thread steeringThread, model, effort string, input []steeringInput, events *codexEvents, notDelivered *steeringInput) error {
	select {
	case <-task.stop:
		return errSteeringStopped
	default:
	}
	threadID := thread.id
	contextUsage := turnContextUsage{dir: task.chat.dir, model: thread.model}
	startID := task.sequence()
	params := map[string]any{"threadId": threadID, "input": input}
	if model != "" {
		params["model"] = model
	}
	if task.speed != "" {
		params["serviceTier"] = task.speed
	} else {
		params["serviceTier"] = nil
	}
	if effort != "" {
		params["effort"] = effort
	}
	if err := rpc.request(startID, "turn/start", params); err != nil {
		return err
	}
	startTimer := time.NewTimer(20 * time.Second)
	defer startTimer.Stop()
	startDeadline := startTimer.C
	stopSignal := (<-chan struct{})(task.stop)
	var stopTimer, updateTimer *time.Timer
	defer func() {
		if stopTimer != nil {
			stopTimer.Stop()
		}
		if updateTimer != nil {
			updateTimer.Stop()
		}
	}()
	var stopDeadline, updateDeadline <-chan time.Time
	var turnID string
	var steerID, interruptID int
	var sentUpdate steeringInput
	var turnDone, stopping, startAccepted bool

	bindTurn := func(turn steeringTurn) {
		if turnID == "" && turn.ID != "" && len(turn.ID) <= 128 {
			turnID = turn.ID
			task.chat.rememberThread(threadID)
			events.accept(codexEvent{Type: "turn.started"})
		}
	}
	for {
		if stopping && turnID != "" && interruptID == 0 && !turnDone {
			interruptID = task.sequence()
			if err := rpc.request(interruptID, "turn/interrupt", map[string]string{
				"threadId": threadID, "turnId": turnID,
			}); err != nil {
				return errSteeringStopped
			}
		}
		if turnDone && ((startAccepted && steerID == 0) || stopping) {
			if stopping {
				return errSteeringStopped
			}
			return nil
		}
		var updates <-chan steeringInput
		if startAccepted && turnID != "" && steerID == 0 && !turnDone && !stopping && notDelivered.Text == "" {
			updates = task.updates
		}
		select {
		case <-stopSignal:
			stopping = true
			stopSignal = nil
			stopTimer = time.NewTimer(2500 * time.Millisecond)
			stopDeadline = stopTimer.C
		case <-stopDeadline:
			return errSteeringStopped
		case <-startDeadline:
			return fmt.Errorf("Codex did not confirm the active turn state")
		case <-updateDeadline:
			events.publish(chatRecord{Role: "error", Text: "无法确认本次调整是否送达，已停止自动重发。", Status: "failed"})
			task.reportDelivery(sentUpdate.receipt, "failed")
			steerID, updateDeadline = 0, nil
			sentUpdate = steeringInput{}
		case update := <-updates:
			select {
			case <-task.stop:
				continue
			default:
			}
			steerID = task.sequence()
			sentUpdate = update
			if err := rpc.request(steerID, "turn/steer", map[string]any{
				"threadId": threadID, "expectedTurnId": turnID,
				"input": []steeringInput{update},
			}); err != nil {
				return err
			}
			updateTimer = time.NewTimer(8 * time.Second)
			updateDeadline = updateTimer.C
		case packet, ok := <-rpc.packets:
			if !ok {
				return fmt.Errorf("Codex app-server stopped before the turn finished")
			}
			if packet.answerTo(startID) {
				var result struct {
					Turn steeringTurn `json:"turn"`
				}
				if packet.failed() || json.Unmarshal(packet.Result, &result) != nil {
					return fmt.Errorf("Codex app-server rejected the turn")
				}
				bindTurn(result.Turn)
				if turnID == "" || result.Turn.ID != turnID {
					return fmt.Errorf("Codex app-server returned an invalid turn ID")
				}
				startAccepted = true
				startTimer.Stop()
				startDeadline = nil
				for _, message := range input {
					task.reportDelivery(message.receipt, "delivered")
				}
				continue
			}
			if packet.answerTo(steerID) {
				updateTimer.Stop()
				steerID, updateDeadline = 0, nil
				var result struct {
					TurnID string `json:"turnId"`
				}
				if rejectedInactiveTurn(packet) && !stopping {
					*notDelivered = sentUpdate
					if !turnDone {
						startTimer.Reset(5 * time.Second)
						startDeadline = startTimer.C
					}
				} else if packet.failed() || json.Unmarshal(packet.Result, &result) != nil || result.TurnID != turnID {
					task.reportDelivery(sentUpdate.receipt, "failed")
					events.publish(chatRecord{Role: "error", Text: "当前任务未接收这条调整。", Status: "failed"})
				} else {
					task.reportDelivery(sentUpdate.receipt, "delivered")
					events.publish(chatRecord{Role: "progress", Text: "已将调整发送给当前任务。", Status: "completed"})
				}
				sentUpdate = steeringInput{}
				continue
			}
			if packet.Method != "" && len(packet.ID) != 0 {
				if err := rpc.rejectServerRequest(packet); err != nil {
					return err
				}
				continue
			}
			var note struct {
				ThreadID string       `json:"threadId"`
				TurnID   string       `json:"turnId"`
				Turn     steeringTurn `json:"turn"`
				Item     codexItem    `json:"item"`
			}
			if json.Unmarshal(packet.Params, &note) != nil || note.ThreadID != threadID {
				continue
			}
			switch packet.Method {
			case "thread/tokenUsage/updated":
				if turnID != "" && note.TurnID == turnID {
					contextUsage.update(packet.Params)
				}
			case "model/rerouted":
				if turnID != "" && note.TurnID == turnID {
					contextUsage.rerouted(packet.Params)
				}
			case "turn/started":
				bindTurn(note.Turn)
			case "turn/completed":
				bindTurn(note.Turn)
				if note.Turn.ID != turnID {
					continue
				}
				if note.Turn.Status != "completed" {
					if stopping || note.Turn.Status == "interrupted" {
						return errSteeringStopped
					}
					return fmt.Errorf("Codex turn failed")
				}
				turnDone = true
				events.accept(codexEvent{Type: "turn.completed"})
			case "item/started", "item/completed":
				if note.TurnID == turnID || turnID == "" {
					events.appServerItem(packet.Method, note.Item, packet.observedAt)
				}
			}
		}
	}
}

func rejectedInactiveTurn(packet steeringPacket) bool {
	var failure struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
	}
	if json.Unmarshal(packet.Error, &failure) != nil || failure.Code != -32600 {
		return false
	}
	message := strings.ToLower(strings.TrimSpace(failure.Message))
	return message == "no active turn to steer" || strings.HasPrefix(message, "expected active turn id ")
}
