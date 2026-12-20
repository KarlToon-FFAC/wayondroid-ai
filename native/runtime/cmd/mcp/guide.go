package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	maxBridgeRequest = 65536
	maxImageBytes    = 6 << 20
	bridgeTimeout    = 35 * time.Second
	maxItems         = 16
	maxCoordinate    = 100000
)

var guideTools = []string{"screenshot", "ui_dump", "annotate_screen", "request_approval", "end_voice_session"}

func isGuideTool(name string) bool {
	for _, t := range guideTools {
		if t == name {
			return true
		}
	}
	return false
}

func guideToolDefs() []object {
	num := object{"type": "number", "minimum": 0, "maximum": maxCoordinate}
	empty := object{"type": "object", "properties": object{}, "additionalProperties": false}
	def := func(name, desc string, schema object, ro bool) object {
		return object{"name": name, "description": desc, "inputSchema": schema,
			"annotations": object{"readOnlyHint": ro, "openWorldHint": false}}
	}
	return []object{
		def("screenshot", "Capture the current screen. Returns the image and its width and height in pixels.",
			object{"type": "object", "properties": object{"original": object{"type": "boolean"}}, "additionalProperties": false}, true),
		def("ui_dump", "Compact text of the visible UI using the same pixel coordinates as screenshot.", empty, true),
		def("annotate_screen", "Draw up to 16 circle, line or text marks using latest screenshot pixel coordinates. An empty items list clears marks.",
			object{"type": "object", "required": []string{"items"}, "additionalProperties": false, "properties": object{
				"items": object{"type": "array", "maxItems": maxItems, "items": object{"type": "object", "required": []string{"type", "x", "y"}, "additionalProperties": false,
					"properties": object{
						"type": object{"type": "string", "enum": []string{"circle", "line", "text"}},
						"x":    num, "y": num, "radius": num, "x2": num, "y2": num,
						"text": object{"type": "string", "maxLength": maxText}}}}}}, false),
		def("request_approval", "Show the user an informational yes/no question. The answer never grants any permission.",
			object{"type": "object", "required": []string{"summary"}, "additionalProperties": false,
				"properties": object{"summary": object{"type": "string", "minLength": 1, "maxLength": maxSummary}}}, false),
		def("end_voice_session", "End the current guide voice session.", empty, false),
	}
}

const (
	maxText    = 200
	maxSummary = 500
)

// validateGuideArgs strictly checks arguments and returns canonical JSON.
func validateGuideArgs(name string, raw json.RawMessage) (json.RawMessage, bool) {
	if t := bytes.TrimSpace(raw); len(t) == 0 || string(t) == "null" {
		raw = json.RawMessage("{}")
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return nil, false
	}
	only := func(allowed ...string) bool {
		for k := range fields {
			ok := false
			for _, a := range allowed {
				ok = ok || a == k
			}
			if !ok {
				return false
			}
		}
		return true
	}
	var out any
	switch name {
	case "ui_dump", "end_voice_session":
		if len(fields) != 0 {
			return nil, false
		}
		out = object{}
	case "screenshot":
		if !only("original") {
			return nil, false
		}
		m := object{}
		if v, ok := fields["original"]; ok {
			var b bool
			if json.Unmarshal(v, &b) != nil {
				return nil, false
			}
			m["original"] = b
		}
		out = m
	case "request_approval":
		var s string
		if !only("summary") || json.Unmarshal(fields["summary"], &s) != nil {
			return nil, false
		}
		s = strings.TrimSpace(s)
		if s == "" || utf8.RuneCountInString(s) > maxSummary || strings.ContainsRune(s, 0) {
			return nil, false
		}
		out = object{"summary": s}
	case "annotate_screen":
		items, ok := validateItems(fields, only)
		if !ok {
			return nil, false
		}
		out = object{"items": items}
	default:
		return nil, false
	}
	enc, err := json.Marshal(out)
	if err != nil || len(enc) > maxBridgeRequest-200 {
		return nil, false
	}
	return enc, true
}

func validateItems(fields map[string]json.RawMessage, only func(...string) bool) ([]object, bool) {
	var list []map[string]json.RawMessage
	if !only("items") || json.Unmarshal(fields["items"], &list) != nil || list == nil || len(list) > maxItems {
		return nil, false
	}
	items := make([]object, 0, len(list))
	for _, it := range list {
		num := func(key string) (float64, bool) {
			v, ok := it[key]
			if !ok {
				return 0, false
			}
			var f float64
			if json.Unmarshal(v, &f) != nil || math.IsNaN(f) || math.IsInf(f, 0) || f < 0 || f > maxCoordinate {
				return 0, false
			}
			return f, true
		}
		var kind string
		if json.Unmarshal(it["type"], &kind) != nil {
			return nil, false
		}
		x, okx := num("x")
		y, oky := num("y")
		if !okx || !oky {
			return nil, false
		}
		m := object{"type": kind, "x": x, "y": y}
		allowed := map[string]bool{"type": true, "x": true, "y": true}
		switch kind {
		case "circle":
			allowed["radius"] = true
			if _, has := it["radius"]; has {
				r, ok := num("radius")
				if !ok || r == 0 {
					return nil, false
				}
				m["radius"] = r
			}
		case "line":
			allowed["x2"], allowed["y2"] = true, true
			x2, ok1 := num("x2")
			y2, ok2 := num("y2")
			if !ok1 || !ok2 {
				return nil, false
			}
			m["x2"], m["y2"] = x2, y2
		case "text":
			allowed["text"] = true
			var s string
			if json.Unmarshal(it["text"], &s) != nil || strings.TrimSpace(s) == "" ||
				utf8.RuneCountInString(s) > maxText || strings.ContainsRune(s, 0) {
				return nil, false
			}
			m["text"] = s
		default:
			return nil, false
		}
		for k := range it {
			if !allowed[k] {
				return nil, false
			}
		}
		items = append(items, m)
	}
	return items, true
}

type bridgeResult struct {
	OK    bool
	Code  string
	Text  string
	Image string
}

var tokenPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)
var codePattern = regexp.MustCompile(`^[a-z0-9_]{1,64}$`)

// endpointPath is guide.endpoint beside the workspace working directory.
func endpointPath() (string, error) {
	cwd, err := os.Getwd()
	if err != nil {
		return "", err
	}
	return filepath.Join(filepath.Dir(cwd), "guide.endpoint"), nil
}

func readEndpoint(path string) (int, string, string) {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 512 {
		return 0, "", "bridge_unavailable"
	}
	if runtime.GOOS != "windows" && info.Mode().Perm()&0077 != 0 {
		return 0, "", "bridge_endpoint_insecure"
	}
	f, err := os.Open(path)
	if err != nil {
		return 0, "", "bridge_unavailable"
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, 513))
	if err != nil || len(raw) > 512 {
		return 0, "", "bridge_unavailable"
	}
	var ep struct {
		Port  *int   `json:"port"`
		Token string `json:"token"`
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if dec.Decode(&ep) != nil || ep.Port == nil || *ep.Port < 1 || *ep.Port > 65535 || !tokenPattern.MatchString(ep.Token) {
		return 0, "", "bridge_endpoint_invalid"
	}
	return *ep.Port, ep.Token, ""
}

func defaultBridge(name string, args json.RawMessage) bridgeResult {
	path, err := endpointPath()
	if err != nil {
		return bridgeResult{Code: "bridge_unavailable"}
	}
	port, token, code := readEndpoint(path)
	if code != "" {
		return bridgeResult{Code: code}
	}
	return callBridge("127.0.0.1:"+strconv.Itoa(port), token, name, args, bridgeTimeout)
}

func callBridge(addr, token, name string, args json.RawMessage, timeout time.Duration) bridgeResult {
	req, err := json.Marshal(object{"token": token, "name": name, "arguments": args})
	if err != nil || len(req) > maxBridgeRequest {
		return bridgeResult{Code: "request_too_large"}
	}
	deadline := time.Now().Add(timeout)
	conn, err := net.DialTimeout("tcp4", addr, 3*time.Second)
	if err != nil {
		return bridgeResult{Code: "bridge_unavailable"}
	}
	defer conn.Close()
	_ = conn.SetDeadline(deadline)
	if _, err := conn.Write(append(req, '\n')); err != nil {
		return bridgeResult{Code: "bridge_io_failed"}
	}
	// Binary limit 6MiB -> base64 ~8MiB; allow envelope slack.
	const maxLine = 9 << 20
	line, err := bufio.NewReaderSize(io.LimitReader(conn, maxLine+1), 64*1024).ReadBytes('\n')
	if err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			return bridgeResult{Code: "bridge_timeout"}
		}
		if !errors.Is(err, io.EOF) || len(line) == 0 {
			return bridgeResult{Code: "bridge_io_failed"}
		}
	}
	if len(line) > maxLine {
		return bridgeResult{Code: "bridge_response_too_large"}
	}
	return parseBridgeResponse(line)
}

func parseBridgeResponse(line []byte) bridgeResult {
	var resp struct {
		OK    *bool   `json:"ok"`
		Text  *string `json:"text"`
		Image string  `json:"image"`
		Error string  `json:"error"`
	}
	if json.Unmarshal(bytes.TrimSpace(line), &resp) != nil || resp.OK == nil {
		return bridgeResult{Code: "bridge_invalid_response"}
	}
	if !*resp.OK {
		if codePattern.MatchString(resp.Error) {
			return bridgeResult{Code: resp.Error}
		}
		return bridgeResult{Code: "bridge_invalid_response"}
	}
	if resp.Text == nil || len(*resp.Text) > 1<<20 {
		return bridgeResult{Code: "bridge_invalid_response"}
	}
	if resp.Image != "" {
		png, err := base64.StdEncoding.DecodeString(resp.Image)
		if err != nil || len(png) == 0 || len(png) > maxImageBytes ||
			!bytes.HasPrefix(png, []byte("\x89PNG\r\n\x1a\n")) {
			return bridgeResult{Code: "bridge_invalid_image"}
		}
	}
	return bridgeResult{OK: true, Text: *resp.Text, Image: resp.Image}
}
