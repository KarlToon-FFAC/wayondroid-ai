package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

var pngHeader = []byte("\x89PNG\r\n\x1a\n")

const goodToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

func guideSession(t *testing.T, bridge func(string, json.RawMessage) bridgeResult, calls ...[2]any) []object {
	t.Helper()
	var in, out bytes.Buffer
	enc := json.NewEncoder(&in)
	enc.Encode(object{"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": object{"protocolVersion": "2025-06-18"}})
	enc.Encode(object{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	for i, c := range calls {
		enc.Encode(object{"jsonrpc": "2.0", "id": i + 2, "method": "tools/call", "params": object{"name": c[0], "arguments": c[1]}})
	}
	if err := (&server{guide: true, bridge: bridge}).serve(&in, &out); err != nil {
		t.Fatal(err)
	}
	var all []object
	dec := json.NewDecoder(&out)
	for dec.More() {
		var r object
		if err := dec.Decode(&r); err != nil {
			t.Fatal(err)
		}
		all = append(all, r)
	}
	return all
}

func TestGuideExposesExactlySixTools(t *testing.T) {
	rs := guideSession(t, nil)
	var names []string
	for _, tool := range rs[1]["result"].(object)["tools"].([]any) {
		names = append(names, tool.(object)["name"].(string))
	}
	if strings.Join(names, ",") != "native_status,screenshot,ui_dump,annotate_screen,request_approval,end_voice_session" {
		t.Fatalf("tools: %v", names)
	}
}

func TestNormalModeHidesGuideTools(t *testing.T) {
	srv := &server{bridge: func(string, json.RawMessage) bridgeResult { t.Fatal("bridge used"); return bridgeResult{} }}
	if len(srv.tools()) != 1 {
		t.Fatal("normal mode exposes guide tools")
	}
	var in, out bytes.Buffer
	enc := json.NewEncoder(&in)
	enc.Encode(object{"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": object{"protocolVersion": "2025-06-18"}})
	enc.Encode(object{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": object{"name": "screenshot", "arguments": object{}}})
	srv.serve(&in, &out)
	if !strings.Contains(out.String(), "-32601") {
		t.Fatal("screenshot callable outside guide mode")
	}
}

func TestGuideArgumentValidation(t *testing.T) {
	long := strings.Repeat("a", maxText+1)
	items17 := make([]object, 17)
	for i := range items17 {
		items17[i] = object{"type": "circle", "x": 1, "y": 1}
	}
	bad := [][2]any{
		{"shell", object{}}, {"tap", object{"x": 1, "y": 1}},
		{"screenshot", object{"original": "yes"}}, {"screenshot", object{"extra": 1}},
		{"ui_dump", object{"a": 1}}, {"end_voice_session", object{"a": 1}},
		{"request_approval", object{}}, {"request_approval", object{"summary": "  "}},
		{"request_approval", object{"summary": strings.Repeat("x", maxSummary+1)}},
		{"annotate_screen", object{}}, {"annotate_screen", object{"items": items17}},
		{"annotate_screen", object{"items": []object{{"type": "circle", "x": -1, "y": 1}}}},
		{"annotate_screen", object{"items": []object{{"type": "line", "x": 1, "y": 1}}}},
		{"annotate_screen", object{"items": []object{{"type": "text", "x": 1, "y": 1, "text": long}}}},
		{"annotate_screen", object{"items": []object{{"type": "text", "x": 1, "y": 1}}}},
		{"annotate_screen", object{"items": []object{{"type": "tap", "x": 1, "y": 1}}}},
		{"annotate_screen", object{"items": []object{{"type": "circle", "x": 1, "y": 1, "text": "x"}}}},
		{"annotate_screen", object{"items": []object{{"type": "circle", "x": 1, "y": 1, "radius": 0}}}},
	}
	rs := guideSession(t, func(string, json.RawMessage) bridgeResult {
		t.Error("invalid call reached bridge")
		return bridgeResult{}
	}, bad...)
	for i, r := range rs[2:] {
		if r["error"] == nil {
			t.Errorf("case %d %v accepted", i, bad[i][0])
		}
	}
}

func TestGuideForwardsValidCalls(t *testing.T) {
	var seen []string
	img := base64.StdEncoding.EncodeToString(append(append([]byte{}, pngHeader...), 1, 2, 3))
	rs := guideSession(t, func(name string, args json.RawMessage) bridgeResult {
		seen = append(seen, name+string(args))
		if name == "screenshot" {
			return bridgeResult{OK: true, Text: "width=10 height=20", Image: img}
		}
		if name == "ui_dump" {
			return bridgeResult{Code: "screen_unavailable"}
		}
		return bridgeResult{OK: true, Text: "ok"}
	},
		[2]any{"screenshot", object{"original": true}},
		[2]any{"ui_dump", nil},
		[2]any{"annotate_screen", object{"items": []object{}}},
		[2]any{"annotate_screen", object{"items": []object{{"type": "circle", "x": 5, "y": 6, "radius": 7}, {"type": "line", "x": 1, "y": 2, "x2": 3, "y2": 4}, {"type": "text", "x": 1, "y": 1, "text": "这里"}}}},
		[2]any{"request_approval", object{"summary": " go? "}},
		[2]any{"end_voice_session", object{}},
	)
	want := []string{`screenshot{"original":true}`, `ui_dump{}`, `annotate_screen{"items":[]}`}
	for i, w := range want {
		if seen[i] != w {
			t.Errorf("seen[%d]=%s want %s", i, seen[i], w)
		}
	}
	if seen[4] != `request_approval{"summary":"go?"}` || len(seen) != 6 {
		t.Errorf("seen: %v", seen)
	}
	content := rs[2]["result"].(object)["content"].([]any)
	if len(content) != 2 || content[1].(object)["type"] != "image" || content[1].(object)["mimeType"] != "image/png" {
		t.Fatalf("screenshot content: %v", content)
	}
	r := rs[3]["result"].(object)
	if r["isError"] != true || !strings.Contains(r["content"].([]any)[0].(object)["text"].(string), "screen_unavailable") {
		t.Fatalf("error mapping: %v", r)
	}
}

func fakeBridge(t *testing.T, handler func(net.Conn)) string {
	t.Helper()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); handler(c) }()
		}
	}()
	return l.Addr().String()
}

func readLine(c net.Conn) []byte {
	buf := make([]byte, 0, 256)
	b := make([]byte, 1)
	for {
		if n, err := c.Read(b); n == 0 || err != nil || b[0] == '\n' {
			return buf
		}
		buf = append(buf, b[0])
	}
}

func TestBridgeProtocol(t *testing.T) {
	img := base64.StdEncoding.EncodeToString(append(append([]byte{}, pngHeader...), 9))
	var got object
	addr := fakeBridge(t, func(c net.Conn) {
		json.Unmarshal(readLine(c), &got)
		switch got["name"] {
		case "screenshot":
			c.Write([]byte(`{"ok":true,"text":"w=1 h=2","image":"` + img + `"}` + "\n"))
		case "ui_dump":
			c.Write([]byte(`{"ok":false,"error":"denied_by_user"}` + "\n"))
		case "request_approval":
			c.Write([]byte(`{"ok":false,"error":"Bad Code With PRIVATE text"}` + "\n"))
		case "annotate_screen":
			c.Write([]byte(`{"ok":true,"text":"x","image":"bm90IHBuZw=="}` + "\n"))
		default:
			time.Sleep(2 * time.Second)
		}
	})
	res := callBridge(addr, goodToken, "screenshot", json.RawMessage(`{"original":false}`), 3*time.Second)
	if !res.OK || res.Text != "w=1 h=2" || res.Image != img || got["token"] != goodToken || got["name"] != "screenshot" {
		t.Fatalf("screenshot: %+v %v", res, got)
	}
	if r := callBridge(addr, goodToken, "ui_dump", json.RawMessage(`{}`), 3*time.Second); r.OK || r.Code != "denied_by_user" {
		t.Fatalf("fixed code: %+v", r)
	}
	if r := callBridge(addr, goodToken, "request_approval", json.RawMessage(`{"summary":"s"}`), 3*time.Second); r.Code != "bridge_invalid_response" || strings.Contains(r.Code, "PRIVATE") {
		t.Fatalf("free-form error passed through: %+v", r)
	}
	if r := callBridge(addr, goodToken, "annotate_screen", json.RawMessage(`{"items":[]}`), 3*time.Second); r.Code != "bridge_invalid_image" {
		t.Fatalf("non-png accepted: %+v", r)
	}
	if r := callBridge(addr, goodToken, "end_voice_session", json.RawMessage(`{}`), 300*time.Millisecond); r.Code != "bridge_timeout" {
		t.Fatalf("timeout: %+v", r)
	}
	if r := callBridge("127.0.0.1:1", goodToken, "ui_dump", json.RawMessage(`{}`), time.Second); r.Code != "bridge_unavailable" {
		t.Fatalf("refused: %+v", r)
	}
	huge, _ := json.Marshal(strings.Repeat("a", maxBridgeRequest))
	if r := callBridge(addr, goodToken, "request_approval", huge, time.Second); r.Code != "request_too_large" {
		t.Fatalf("oversize: %+v", r)
	}
}

func TestParseBridgeResponseLimits(t *testing.T) {
	big := base64.StdEncoding.EncodeToString(append(append([]byte{}, pngHeader...), make([]byte, maxImageBytes)...))
	for name, line := range map[string]string{
		"too-big-image": `{"ok":true,"text":"t","image":"` + big + `"}`,
		"no-text":       `{"ok":true}`,
		"no-ok":         `{"text":"t"}`,
		"garbage":       `nope`,
	} {
		if r := parseBridgeResponse([]byte(line)); r.OK {
			t.Errorf("%s accepted", name)
		}
	}
	if r := parseBridgeResponse([]byte(`{"ok":true,"text":""}`)); !r.OK {
		t.Error("empty text rejected")
	}
}

func TestReadEndpoint(t *testing.T) {
	dir := t.TempDir()
	write := func(content string, mode os.FileMode) string {
		p := filepath.Join(dir, "guide.endpoint")
		os.Remove(p)
		if err := os.WriteFile(p, []byte(content), mode); err != nil {
			t.Fatal(err)
		}
		os.Chmod(p, mode)
		return p
	}
	port, token, code := readEndpoint(write(`{"port":4242,"token":"`+goodToken+`"}`, 0600))
	if code != "" || port != 4242 || token != goodToken {
		t.Fatalf("valid: %d %s %q", port, token, code)
	}
	for name, content := range map[string]string{
		"port0":     `{"port":0,"token":"` + goodToken + `"}`,
		"port-big":  `{"port":70000,"token":"` + goodToken + `"}`,
		"no-port":   `{"token":"` + goodToken + `"}`,
		"short":     `{"port":1,"token":"abc"}`,
		"uppercase": `{"port":1,"token":"` + strings.ToUpper(goodToken) + `"}`,
		"extra":     `{"port":1,"token":"` + goodToken + `","x":1}`,
		"junk":      `x`,
	} {
		if _, _, c := readEndpoint(write(content, 0600)); c == "" {
			t.Errorf("%s accepted", name)
		}
	}
	if _, _, c := readEndpoint(filepath.Join(dir, "missing")); c != "bridge_unavailable" {
		t.Error("missing endpoint")
	}
	if os.PathSeparator == '/' {
		if _, _, c := readEndpoint(write(`{"port":1,"token":"`+goodToken+`"}`, 0644)); c != "bridge_endpoint_insecure" {
			t.Error("world-readable endpoint accepted")
		}
	}
}
