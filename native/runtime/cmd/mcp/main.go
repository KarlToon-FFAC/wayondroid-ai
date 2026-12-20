// Native P0-A is a standalone, capability-denying MCP endpoint. It never
// imports the guest package, opens a device, invokes a shell or reads files.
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

func serve(in io.Reader, out io.Writer) error {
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
			r["result"] = object{"tools": []object{{"name": "native_status", "description": "Report supported Native capabilities. No screen or device access.", "inputSchema": object{"type": "object", "properties": object{}, "additionalProperties": false}, "annotations": object{"readOnlyHint": true, "openWorldHint": false}}}}
		case req.Method == "tools/call":
			var p struct {
				Name      string
				Arguments map[string]json.RawMessage
			}
			if json.Unmarshal(req.Params, &p) != nil || p.Name == "" {
				fail(-32602, "Invalid call")
				break
			}
			if p.Name != "native_status" {
				fail(-32601, "Unsupported by Native P0-A")
				break
			}
			if len(p.Arguments) != 0 {
				fail(-32602, "No arguments supported")
				break
			}
			report, _ := json.Marshal(object{"backend": "native", "mode": "standby", "unsupported": reserved})
			r["result"] = object{"content": []object{{"type": "text", "text": "Native P0-A ready"}, {"type": "text", "text": string(report)}}, "isError": false}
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
func main() {
	if serve(os.Stdin, os.Stdout) != nil {
		os.Exit(1)
	}
}
