package main

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

const scriptMaxDuration = 120 * time.Second

func scriptTool() toolDefinition {
	step := map[string]any{"type": "object", "additionalProperties": false, "required": []string{"action"}, "properties": map[string]any{
		"action": map[string]any{"type": "string", "enum": []string{"tap", "swipe", "wait"}},
		"x":      integerArgument(0, 65535), "y": integerArgument(0, 65535), "x1": integerArgument(0, 65535), "y1": integerArgument(0, 65535), "x2": integerArgument(0, 65535), "y2": integerArgument(0, 65535), "duration_ms": integerArgument(1, 5000)}}
	return toolDefinition{"run_ui_script", "Execute a user-requested background sequence on the current guest app only. steps: tap(x,y), swipe(x1,y1,x2,y2,duration_ms), wait(duration_ms). repeat defaults to 1, interval_ms is the delay between rounds. Max 300 steps total, 120s. Waits for completion, cancellable. Do not use on permission dialogs or for unrelated actions.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"steps": {Type: "array", MaxItems: 64, Items: step}, "repeat": integerArgument(1, 300), "interval_ms": integerArgument(0, 5000)}, Required: []string{"steps"}}}
}

type scriptStep struct {
	command string
	delay   time.Duration
}

func parseScript(args parsedArguments) ([]scriptStep, error) {
	var steps []map[string]json.RawMessage
	repeat := max(1, args.numbers["repeat"])
	if json.Unmarshal(args.list, &steps) != nil || len(steps) == 0 || len(steps) > 64 || len(steps)*repeat > 300 {
		return nil, fmt.Errorf("expected 1–64 steps and at most 300 total")
	}
	plan := make([]scriptStep, 0, len(steps)*repeat)
	var roundDuration time.Duration
	for _, step := range steps {
		var name string
		if json.Unmarshal(step["action"], &name) != nil {
			return nil, fmt.Errorf("missing action")
		}
		delete(step, "action")
		raw, _ := json.Marshal(step)
		if name == "wait" {
			var ms int
			if len(step) != 1 || json.Unmarshal(step["duration_ms"], &ms) != nil || ms < 1 || ms > 5000 {
				return nil, fmt.Errorf("invalid wait duration")
			}
			delay := time.Duration(ms) * time.Millisecond
			roundDuration += delay
			plan = append(plan, scriptStep{delay: delay})
			continue
		}
		if name != "tap" && name != "swipe" {
			return nil, fmt.Errorf("unsupported action")
		}
		parsed, err := findTool(name).parseArguments(raw)
		if err != nil {
			return nil, err
		}
		n := parsed.numbers
		command := fmt.Sprintf("tap %d %d", n["x"], n["y"])
		if name == "swipe" {
			ms := n["duration_ms"]
			if ms == 0 {
				ms = 300
			}
			roundDuration += time.Duration(ms) * time.Millisecond
			command = fmt.Sprintf("swipe %d %d %d %d %d", n["x1"], n["y1"], n["x2"], n["y2"], ms)
		}
		plan = append(plan, scriptStep{command: command})
	}
	interval := time.Duration(args.numbers["interval_ms"]) * time.Millisecond
	if roundDuration*time.Duration(repeat)+interval*time.Duration(repeat-1) > scriptMaxDuration {
		return nil, fmt.Errorf("planned waits and swipes exceed 120 seconds")
	}
	base := plan
	for round := 1; round < repeat; round++ {
		if interval > 0 {
			plan = append(plan, scriptStep{delay: interval})
		}
		plan = append(plan, base...)
	}
	return plan, nil
}

func (g guest) runScript(ctx context.Context, args parsedArguments) (content, error) {
	if err := g.check(ctx); err != nil {
		return content{}, err
	}
	lock, err := g.actionLock()
	if err != nil {
		return content{}, err
	}
	defer lock.Close()
	args, err = g.screenActions("run_ui_script", args)
	if err != nil {
		return content{}, err
	}
	plan, err := parseScript(args)
	if err != nil {
		return content{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, scriptMaxDuration)
	defer cancel()
	id, err := requestID()
	if err != nil {
		return content{}, err
	}
	count := 0
	for _, step := range plan {
		if err = ctx.Err(); err != nil {
			return content{}, err
		}
		if step.delay > 0 {
			select {
			case <-ctx.Done():
				return content{}, ctx.Err()
			case <-time.After(step.delay):
			}
			continue
		}
		if err = g.checkApprovalPending(); err != nil {
			return content{}, err
		}
		if err = g.checkFrame(); err != nil {
			return content{}, err
		}
		command := strings.Join([]string{"script", id, step.command}, " ")
		if _, handled, e := g.accessibility(ctx, command); e != nil || !handled {
			return content{}, fmt.Errorf("script stopped after %d gestures: %v (service connected: %t)", count, e, handled)
		}
		count++
	}
	return content{Type: "text", Text: fmt.Sprintf("Completed %d guest gestures.", count)}, nil
}
