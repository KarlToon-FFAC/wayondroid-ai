package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"
)

func annotationTool() toolDefinition {
	coord := integerArgument(0, 65535)
	point := map[string]any{"type": "array", "items": coord, "minItems": 2, "maxItems": 2}
	item := map[string]any{"type": "object", "additionalProperties": false, "required": []string{"kind"}, "properties": map[string]any{
		"kind": map[string]any{"type": "string", "enum": []string{"circle", "arrow", "text", "path"}},
		"x":    coord, "y": coord, "radius": integerArgument(1, 8192),
		"text":   argumentSchema{Type: "string", MinLength: 1, MaxLength: 120},
		"points": argumentSchema{Type: "array", Items: point, MaxItems: 128},
		"color":  argumentSchema{Type: "string", MinLength: 7, MaxLength: 7},
	}}
	return toolDefinition{"annotate_screen", "Show click-through drawing instructions on the current Android guest screen, replacing previous marks. Pixel coordinates. circle needs x,y,radius; text needs x,y,text; arrow needs points [[x1,y1],[x2,y2]]; freehand path needs 2–128 points. Optional color #RRGGBB. Default 12 seconds. Send items:[] to clear. Does not touch the app.",
		inputSchema{Type: "object", Properties: map[string]argumentSchema{"items": {Type: "array", Items: item, MaxItems: 16}, "duration_ms": integerArgument(250, 120000)}, Required: []string{"items"}}}
}

var markColor = regexp.MustCompile("^#[a-fA-F0-9]{6}$")

func annotationData(id string, args parsedArguments) ([]byte, error) {
	var items []json.RawMessage
	if json.Unmarshal(args.list, &items) != nil || items == nil || len(items) > 16 {
		return nil, fmt.Errorf("invalid annotation items")
	}
	for _, item := range items {
		var fields map[string]json.RawMessage
		if json.Unmarshal(item, &fields) != nil || fields == nil {
			return nil, fmt.Errorf("expected an annotation object")
		}
		for key, value := range fields {
			switch key {
			case "kind", "x", "y", "radius", "text", "color", "points":
			default:
				return nil, fmt.Errorf("unknown annotation field %q", key)
			}
			if bytes.Equal(value, []byte("null")) {
				return nil, fmt.Errorf("annotation field %q cannot be null", key)
			}
		}
		var m struct {
			Kind         string
			X, Y, Radius *int
			Text, Color  string
			Points       [][]*int
		}
		if json.Unmarshal(item, &m) != nil {
			return nil, fmt.Errorf("invalid annotation field type")
		}
		if _, hasColor := fields["color"]; hasColor && !markColor.MatchString(m.Color) {
			return nil, fmt.Errorf("expected #RRGGBB")
		}
		switch m.Kind {
		case "circle", "text":
			if m.X == nil || m.Y == nil || *m.X < 0 || *m.Y < 0 || *m.X > 65535 || *m.Y > 65535 {
				return nil, fmt.Errorf("missing or invalid x,y")
			}
			if m.Kind == "circle" && (m.Radius == nil || *m.Radius < 1 || *m.Radius > 8192) {
				return nil, fmt.Errorf("invalid radius")
			}
			if m.Kind == "text" && (utf8.RuneCountInString(m.Text) > 120 || strings.IndexFunc(m.Text, func(r rune) bool {
				return !unicode.IsControl(r) && !unicode.IsSpace(r)
			}) < 0) {
				return nil, fmt.Errorf("invalid label")
			}
		case "arrow", "path":
			if len(m.Points) < 2 || len(m.Points) > 128 || m.Kind == "arrow" && len(m.Points) != 2 {
				return nil, fmt.Errorf("invalid points count")
			}
			for _, p := range m.Points {
				if len(p) != 2 || p[0] == nil || p[1] == nil || *p[0] < 0 || *p[1] < 0 || *p[0] > 65535 || *p[1] > 65535 {
					return nil, fmt.Errorf("invalid point")
				}
			}
		default:
			return nil, fmt.Errorf("unsupported annotation")
		}
	}
	duration := args.numbers["duration_ms"]
	if duration == 0 {
		duration = 12000
	}
	data, err := json.Marshal(map[string]any{"id": id, "duration_ms": duration, "items": args.list})
	if err != nil || len(data) > 32768 {
		return nil, fmt.Errorf("invalid or oversized annotation")
	}
	return data, nil
}

func (g guest) annotate(ctx context.Context, args parsedArguments) (content, error) {
	id, err := requestID()
	if err != nil {
		return content{}, err
	}
	if err = g.check(ctx); err != nil {
		return content{}, err
	}
	lock, err := g.actionLock()
	if err != nil {
		return content{}, err
	}
	defer lock.Close()
	if !bytes.Equal(bytes.TrimSpace(args.list), []byte("[]")) {
		args, err = g.screenActions(ctx, "annotate_screen", args)
		if err != nil {
			return content{}, err
		}
	}
	data, err := annotationData(id, args)
	if err != nil {
		return content{}, err
	}
	if err = g.checkApprovalPending(); err != nil {
		return content{}, err
	}
	if !g.accessibilityConnected() {
		return content{}, fmt.Errorf("guest accessibility unavailable")
	}
	if err := ctx.Err(); err != nil {
		return content{}, err
	}
	req := filepath.Join(g.a11yDirectory, "annotation.request")
	if err = writeConsoleRequest(req, string(data)); err != nil {
		return content{}, err
	}
	defer os.Remove(req)
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	tick := time.NewTicker(a11yPoll)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return content{}, ctx.Err()
		case <-tick.C:
		}
		matched, err := readAnnotationResponse(filepath.Join(g.a11yDirectory, "annotation.response"), id)
		if err != nil {
			return content{}, err
		}
		if matched {
			return content{Type: "text", Text: "OK"}, nil
		}
	}
}

func readAnnotationResponse(path, id string) (bool, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return false, fmt.Errorf("annotation response must be a regular file")
	}
	const limit = 256
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil {
		return false, err
	}
	responseID, result, _ := strings.Cut(string(data), "\n")
	if responseID != id {
		return false, nil
	}
	if len(data) > limit {
		return false, fmt.Errorf("annotation response exceeds %d bytes", limit)
	}
	if strings.TrimSpace(result) != "OK" {
		return false, fmt.Errorf("guest could not display annotation")
	}
	return true, nil
}
