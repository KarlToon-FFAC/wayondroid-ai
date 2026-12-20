// Native MCP endpoint. Normal launches expose only the capability-denying
// native_status probe. A dedicated `--guide` launch additionally exposes five
// fixed guide tools that forward validated requests to the app's private
// loopback bridge. There is no shell, input injection or file access here.
package main

import (
	"bufio"
	"encoding/json"
	"io"
	"os"
)

type object = map[string]any
type request struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
}

var reserved = []string{"screenshot", "ui_dump", "tap", "swipe", "long_press", "double_tap", "drag", "two_finger", "key", "input_text", "request_approval", "run_ui_script", "annotate_screen", "end_voice_session"}

// guideReserved is what remains unsupported in guide mode.
var guideReserved = []string{"tap", "swipe", "long_press", "double_tap", "drag", "two_finger", "key", "input_text", "run_ui_script"}

type server struct {
	guide  bool
	bridge func(name string, args json.RawMessage) bridgeResult
}

func serve(in io.Reader, out io.Writer) error {
	return (&server{}).serve(in, out)
}

func (srv *server) tools() []object {
	list := []object{statusTool()}
	if srv.guide {
		list = append(list, guideToolDefs()...)
	}
	return list
}

func statusTool() object {
	return object{"name": "native_status", "description": "Report supported Native capabilities. No screen or device access.", "inputSchema": object{"type": "object", "properties": object{}, "additionalProperties": false}, "annotations": object{"readOnlyHint": true, "openWorldHint": false}}
}

func (srv *server) serve(in io.Reader, out io.Writer) error {
	s := bufio.NewScanner(in)
	s.Buffer(make([]byte, 4096), 1<<20)
	enc := json.NewEncoder(out)
	ready := false
	for s.Scan() {
		var req request
		bad := json.Unmarshal(s.Bytes(), &req) != nil || req.JSONRPC != "2.0" || req.Method == ""
		if !bad && len(req.ID) == 0 {
			continue
		}
		r := object{"jsonrpc": "2.0", "id": req.ID}
		fail := func(n int, msg string) { r["error"] = object{"code": n, "message": msg} }
		switch {
		case bad:
			r["id"] = nil
			fail(-32600, "Invalid request")
		case req.Method == "ping":
			r["result"] = object{}
		case req.Method == "initialize" && !ready:
			var p struct{ ProtocolVersion string }
			if json.Unmarshal(req.Params, &p) != nil || p.ProtocolVersion == "" {
				fail(-32602, "Invalid initialize")
				break
			}
			switch p.ProtocolVersion {
			case "2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25":
			default:
				p.ProtocolVersion = "2025-11-25"
			}
			r["result"] = object{"protocolVersion": p.ProtocolVersion, "capabilities": object{"tools": object{}}, "serverInfo": object{"name": "agentos-native", "version": "0.1.0"}}
			ready = true
		case !ready:
			fail(-32002, "Server not initialized")
		case req.Method == "tools/list":
			r["result"] = object{"tools": srv.tools()}
		case req.Method == "tools/call":
			var p struct {
				Name      string
				Arguments json.RawMessage
			}
			if json.Unmarshal(req.Params, &p) != nil || p.Name == "" {
				fail(-32602, "Invalid call")
				break
			}
			srv.call(r, fail, p.Name, p.Arguments)
		case req.Method == "resources/list":
			r["result"] = object{"resources": []any{}}
		case req.Method == "resources/templates/list":
			r["result"] = object{"resourceTemplates": []any{}}
		default:
			fail(-32601, "Unsupported method")
		}
		if err := enc.Encode(r); err != nil {
			return err
		}
	}
	return s.Err()
}

func (srv *server) call(r object, fail func(int, string), name string, args json.RawMessage) {
	if name == "native_status" {
		var m map[string]json.RawMessage
		if len(args) != 0 && (json.Unmarshal(args, &m) != nil || len(m) != 0) {
			fail(-32602, "No arguments supported")
			return
		}
		mode, unsupported := "standby", reserved
		if srv.guide {
			mode, unsupported = "guide", guideReserved
		}
		report, _ := json.Marshal(object{"backend": "native", "mode": mode, "unsupported": unsupported})
		r["result"] = object{"content": []object{{"type": "text", "text": "Native P0-A ready"}, {"type": "text", "text": string(report)}}, "isError": false}
		return
	}
	if !srv.guide || !isGuideTool(name) {
		fail(-32601, "Unsupported by Native P0-A")
		return
	}
	raw, ok := validateGuideArgs(name, args)
	if !ok {
		fail(-32602, "Invalid arguments")
		return
	}
	bridge := srv.bridge
	if bridge == nil {
		bridge = defaultBridge
	}
	res := bridge(name, raw)
	if !res.OK {
		r["result"] = object{"content": []object{{"type": "text", "text": "Guide tool unavailable: " + res.Code}}, "isError": true}
		return
	}
	content := []object{{"type": "text", "text": res.Text}}
	if res.Image != "" {
		content = append(content, object{"type": "image", "data": res.Image, "mimeType": "image/png"})
	}
	r["result"] = object{"content": content, "isError": false}
}

func main() {
	srv := &server{}
	switch {
	case len(os.Args) == 1:
	case len(os.Args) == 2 && os.Args[1] == "--guide":
		srv.guide = true
	default:
		os.Exit(2)
	}
	if srv.serve(os.Stdin, os.Stdout) != nil {
		os.Exit(1)
	}
}
