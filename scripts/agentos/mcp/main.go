package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/signal"
	"syscall"
	"unicode"
	"unicode/utf8"
)

const protocolVersion = "2025-11-25"

type request struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
}

type response struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type content struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	Data     []byte `json:"data,omitempty"` // encoding/json emits standard Base64 directly.
	MIMEType string `json:"mimeType,omitempty"`
}

type toolResult struct {
	Content []content `json:"content"`
	IsError bool      `json:"isError,omitempty"`
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	guest := newGuest()
	if err := guest.check(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "agentos-mcp:", err)
		os.Exit(1)
	}
	if lock, err := guest.actionLock(); err == nil {
		if guest.restoreKeyboard() != nil {
			fmt.Fprintln(os.Stderr, "agentos-mcp: guest keyboard recovery pending")
		}
		lock.Close()
	}
	if err := serve(ctx, os.Stdin, os.Stdout, guest); err != nil {
		fmt.Fprintln(os.Stderr, "agentos-mcp:", err)
		os.Exit(1)
	}
}

func serve(ctx context.Context, in io.Reader, out io.Writer, guest guest) error {
	guest.frame = &screenFrame{}
	guest.timing = &captureTiming{dir: guest.a11yDirectory}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	pending := newPendingRequests()
	inbox := make(chan *queuedRequest, 16)
	readResult := make(chan error, 1)
	go func() {
		scanner := bufio.NewScanner(in)
		// Text input can contain Unicode or JSON escapes; keep it bounded while
		// allowing the full input_text tool payload through.
		scanner.Buffer(make([]byte, 4096), 256*1024)
		for scanner.Scan() {
			message, notification := pending.queue(ctx, bytes.Clone(scanner.Bytes()))
			if notification {
				continue
			}
			select {
			case inbox <- message:
			case <-ctx.Done():
				pending.finish(message)
				return
			}
		}
		readResult <- scanner.Err()
		close(inbox)
	}()
	encoder := json.NewEncoder(out)
	encoder.SetEscapeHTML(false)
	initialized := false
	for {
		select {
		case <-ctx.Done():
			return nil
		case message, open := <-inbox:
			if !open {
				return <-readResult
			}
			res := handle(message.ctx, message.data, guest, &initialized)
			pending.finish(message)
			if res != nil {
				if err := encoder.Encode(res); err != nil {
					guest.timing.finish(false)
					return err
				}
				guest.timing.finish(true)
			}
		}
	}
}

func handle(ctx context.Context, message []byte, guest guest, initialized *bool) *response {
	var req request
	res := &response{JSONRPC: "2.0", ID: json.RawMessage("null")}
	if !json.Valid(message) {
		res.Error = &rpcError{-32700, "Parse error"}
		return res
	}
	if json.Unmarshal(message, &req) != nil || req.JSONRPC != "2.0" || req.Method == "" {
		res.Error = &rpcError{-32600, "Invalid request"}
		return res
	}
	if len(req.ID) == 0 {
		return nil
	}
	if req.ID[0] == '"' || req.ID[0] == '-' || (req.ID[0] >= '0' && req.ID[0] <= '9') {
		res.ID = req.ID
	} else {
		res.Error = &rpcError{-32600, "Invalid request ID"}
		return res
	}

	switch req.Method {
	case "initialize":
		var params struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		if json.Unmarshal(req.Params, &params) != nil || params.ProtocolVersion == "" || *initialized {
			res.Error = &rpcError{-32602, "Invalid initialize parameters"}
			break
		}
		version := protocolVersion
		switch params.ProtocolVersion {
		case "2024-11-05", "2025-03-26", "2025-06-18", protocolVersion:
			version = params.ProtocolVersion
		}
		*initialized = true
		res.Result = map[string]any{
			"protocolVersion": version,
			"capabilities":    map[string]any{"tools": struct{}{}},
			"serverInfo":      map[string]string{"name": "agentos-mcp", "version": "0.1.0"},
		}
	case "ping":
		res.Result = struct{}{}
	case "tools/list", "tools/call":
		if !*initialized {
			res.Error = &rpcError{-32002, "Server is not initialized"}
			break
		}
		if req.Method == "tools/list" {
			res.Result = map[string]any{"tools": tools}
			break
		}
		var params struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if json.Unmarshal(req.Params, &params) != nil {
			res.Error = &rpcError{-32602, "Invalid tool call parameters"}
			break
		}
		tool := findTool(params.Name)
		if tool == nil {
			res.Error = &rpcError{-32602, "Unknown tool"}
			break
		}
		args, err := tool.parseArguments(params.Arguments)
		if err != nil {
			res.Error = &rpcError{-32602, err.Error()}
			break
		}
		var data content
		if tool.Name == "end_voice_session" {
			data, err = guest.endVoice(ctx)
		} else if tool.Name == "run_ui_script" {
			data, err = guest.runScript(ctx, args)
		} else if tool.Name == "annotate_screen" {
			data, err = guest.annotate(ctx, args)
		} else if tool.Name == "request_approval" {
			data, err = guest.requestApproval(ctx, args.operation)
		} else if tool.Name == "input_text" {
			data, err = guest.callWithText(ctx, params.Name, args.numbers, args.text)
		} else {
			data, err = guest.call(ctx, params.Name, args.numbers)
		}
		if err != nil {
			res.Result = toolResult{Content: []content{{Type: "text", Text: err.Error()}}, IsError: true}
		} else {
			res.Result = toolResult{Content: []content{data}}
		}
	default:
		res.Error = &rpcError{-32601, "Method not found"}
	}
	return res
}

type argumentSchema struct {
	Default   any    `json:"default,omitempty"`
	Items     any    `json:"items,omitempty"`
	MaxItems  int    `json:"maxItems,omitempty"`
	Type      string `json:"type"`
	Minimum   *int   `json:"minimum,omitempty"`
	Maximum   *int   `json:"maximum,omitempty"`
	MinLength int    `json:"minLength,omitempty"`
	MaxLength int    `json:"maxLength,omitempty"`
}

type inputSchema struct {
	Type                 string                    `json:"type"`
	Properties           map[string]argumentSchema `json:"properties"`
	Required             []string                  `json:"required,omitempty"`
	AdditionalProperties bool                      `json:"additionalProperties"`
}

type toolDefinition struct {
	Name        string      `json:"name"`
	Description string      `json:"description"`
	InputSchema inputSchema `json:"inputSchema"`
}

func integerArgument(minimum, maximum int) argumentSchema {
	return argumentSchema{Type: "integer", Minimum: &minimum, Maximum: &maximum}
}

func coordinates(names ...string) map[string]argumentSchema {
	properties := make(map[string]argumentSchema, len(names))
	for _, name := range names {
		properties[name] = integerArgument(0, 65535)
	}
	return properties
}

func swipeArguments() map[string]argumentSchema {
	properties := coordinates("x1", "y1", "x2", "y2")
	properties["duration_ms"] = integerArgument(1, 5000)
	return properties
}

func gestureArguments(minimum, maximum int, fields ...string) map[string]argumentSchema {
	properties := coordinates(fields...)
	properties["duration_ms"] = integerArgument(minimum, maximum)
	return properties
}

var tools = []toolDefinition{
	{"end_voice_session", "End the current AgentOS voice conversation and release the microphone only when the user intends to end the call. Do not use for questions, quotations, negation, muting, interrupting a reply or stopping an unrelated task. This must be the final action of the call.", inputSchema{Type: "object", Properties: map[string]argumentSchema{}}},
	scriptTool(), annotationTool(),
	{"ui_dump", "Inspect the current Android accessibility tree for labels, control IDs and screen bounds. Returns a labeled view hierarchy fallback if accessibility is unavailable.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{}}},
	{"screenshot", "Observe the Android screen as a PNG for video frames, images, canvas, layout or visual evidence. Omit original by default. Use original:true only when tiny text, icons or fine detail cannot be resolved otherwise. Use coordinates directly from the most recent image or UI bounds. Never rescale them.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"original": {Type: "boolean", Default: false}}}},
	{"tap", "Tap a point in Android screen coordinates identified from the screen or accessibility bounds.",
		inputSchema{Type: "object", Properties: coordinates("x", "y"), Required: []string{"x", "y"}}},
	{"swipe", "Swipe between two Android screen coordinates identified from the screen or accessibility bounds. Duration defaults to 300 ms.",
		inputSchema{Type: "object", Properties: swipeArguments(), Required: []string{"x1", "y1", "x2", "y2"}}},
	{"long_press", "Hold a point on the guest touchscreen. Default duration 900 ms.",
		inputSchema{Type: "object", Properties: gestureArguments(400, 5000, "x", "y"), Required: []string{"x", "y"}}},
	{"double_tap", "Double tap a point in the same guest app. Verify the result on screen.",
		inputSchema{Type: "object", Properties: coordinates("x", "y"), Required: []string{"x", "y"}}},
	{"drag", "Hold and drag an object between two points. Total time includes the initial long press. Default 1500 ms.",
		inputSchema{Type: "object", Properties: gestureArguments(800, 5000, "x1", "y1", "x2", "y2"), Required: []string{"x1", "y1", "x2", "y2"}}},
	{"two_finger", "Move two fingers simultaneously for pinch zoom, rotate or two-finger scrolling. Finger A moves from (x1,y1) to (x2,y2), B from (x3,y3) to (x4,y4). Use the latest screen coordinates. Default duration 450 ms.",
		inputSchema{Type: "object", Properties: gestureArguments(100, 3000, "x1", "y1", "x2", "y2", "x3", "y3", "x4", "y4"), Required: []string{"x1", "y1", "x2", "y2", "x3", "y3", "x4", "y4"}}},
	{"key", "Send an Android keycode to the guest. Examples are 4 for Back and 66 for Enter.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"keycode": integerArgument(1, maxGuestKeycode)}, Required: []string{"keycode"}}},
	{"input_text", "Replace all text in the currently focused ordinary guest text editor through Android's input method service. Tap the field first even if it is missing from ui_dump. Supports Unicode and multiline text. Does not press Send. Inspect the screen before retrying an unconfirmed write. Excludes passwords and sensitive editors.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"text": {Type: "string", MinLength: 1, MaxLength: 16000}}, Required: []string{"text"}}},
	{"request_approval", "Ask the user to approve one specific guest operation when confirmation is needed. This only asks and never performs the operation.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"operation": {Type: "string", MinLength: 1, MaxLength: 200}}, Required: []string{"operation"}}},
}

func findTool(name string) *toolDefinition {
	for i := range tools {
		if tools[i].Name == name {
			return &tools[i]
		}
	}
	return nil
}

type parsedArguments struct {
	list      json.RawMessage
	numbers   map[string]int
	operation string
	text      string
}

func (tool *toolDefinition) parseArguments(raw json.RawMessage) (parsedArguments, error) {
	values := make(map[string]json.RawMessage)
	if len(raw) > 0 && (json.Unmarshal(raw, &values) != nil || values == nil) {
		return parsedArguments{}, fmt.Errorf("arguments must be an object")
	}
	for _, required := range tool.InputSchema.Required {
		if _, exists := values[required]; !exists {
			return parsedArguments{}, fmt.Errorf("missing argument %q", required)
		}
	}
	arguments := parsedArguments{numbers: make(map[string]int, len(values))}
	for name, rawValue := range values {
		rule, exists := tool.InputSchema.Properties[name]
		if !exists {
			return parsedArguments{}, fmt.Errorf("unknown argument %q", name)
		}
		if rule.Type == "boolean" {
			if string(rawValue) != "true" && string(rawValue) != "false" {
				return parsedArguments{}, fmt.Errorf("%s must be a boolean", name)
			}
			if string(rawValue) == "true" {
				arguments.numbers[name] = 1
			}
			continue
		}
		if rule.Type == "array" {
			var list []json.RawMessage
			if json.Unmarshal(rawValue, &list) != nil || list == nil || len(list) > rule.MaxItems {
				return parsedArguments{}, fmt.Errorf("invalid %s array", name)
			}
			arguments.list = rawValue
			continue
		}
		if rule.Type == "string" {
			var value string
			if json.Unmarshal(rawValue, &value) != nil {
				return parsedArguments{}, fmt.Errorf("%s must be a string", name)
			}
			length := utf8.RuneCountInString(value)
			if length < rule.MinLength || length > rule.MaxLength {
				return parsedArguments{}, fmt.Errorf("%s must contain between %d and %d characters", name, rule.MinLength, rule.MaxLength)
			}
			switch name {
			case "operation":
				if !validApprovalOperation(value) {
					return parsedArguments{}, fmt.Errorf("%s must be a single line of at most %d characters", name, rule.MaxLength)
				}
				arguments.operation = value
			case "text":
				if !validDirectText(value) {
					return parsedArguments{}, fmt.Errorf("text contains unsupported control characters or exceeds the UTF-8 size limit")
				}
				arguments.text = value
			default:
				return parsedArguments{}, fmt.Errorf("unsupported string argument %q", name)
			}
			continue
		}
		var value int
		if bytes.Equal(rawValue, []byte("null")) || json.Unmarshal(rawValue, &value) != nil || value < *rule.Minimum || value > *rule.Maximum {
			return parsedArguments{}, fmt.Errorf("%s must be an integer between %d and %d", name, *rule.Minimum, *rule.Maximum)
		}
		arguments.numbers[name] = value
	}
	return arguments, nil
}

func validDirectText(value string) bool {
	if !utf8.ValidString(value) || len(value) > 64*1024 {
		return false
	}
	for _, char := range value {
		if char == 0 || (unicode.IsControl(char) && char != '\n' && char != '\r' && char != '\t') {
			return false
		}
	}
	return true
}
