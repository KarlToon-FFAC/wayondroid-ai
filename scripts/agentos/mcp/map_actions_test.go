package main

import (
	"encoding/json"
	"image"
	"maps"
	"reflect"
	"strings"
	"testing"
	"time"
)

var croppedActionFrame = screenFrame{
	source: image.Rect(100, 200, 300, 600),
	view:   image.Pt(100, 200),
	full:   image.Pt(420, 800),
}

func TestMapScreenshotGestures(t *testing.T) {
	for _, tc := range []struct {
		name, raw string
		want      map[string]int
	}{
		{"tap", `{"x":0,"y":199}`, map[string]int{"x": 100, "y": 599}},
		{"swipe", `{"x1":5,"y1":10,"x2":99,"y2":0,"duration_ms":350}`, map[string]int{"x1": 110, "y1": 220, "x2": 299, "y2": 200, "duration_ms": 350}},
		{"key", `{"keycode":4}`, map[string]int{"keycode": 4}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			original := toolArguments(t, tc.name, tc.raw)
			before := maps.Clone(original.numbers)
			mapped, err := croppedActionFrame.mapActions(tc.name, original)
			if err != nil || !maps.Equal(mapped.numbers, tc.want) {
				t.Fatalf("mapped arguments %v, want %v, err %v", mapped.numbers, tc.want, err)
			}
			if !maps.Equal(original.numbers, before) {
				t.Fatalf("mapping changed original arguments from %v to %v", before, original.numbers)
			}
		})
	}
}

func TestMapScreenshotScript(t *testing.T) {
	args := toolArguments(t, "run_ui_script", `{"steps":[{"action":"tap","x":0,"y":10},{"action":"wait","duration_ms":3},{"action":"swipe","x1":1,"y1":2,"x2":3,"y2":4}],"repeat":2,"interval_ms":7}`)
	mapped, err := croppedActionFrame.mapActions("run_ui_script", args)
	if err != nil {
		t.Fatal(err)
	}
	plan, err := parseScript(mapped)
	want := []scriptStep{
		{action: "tap", values: []int{100, 220}}, {delay: 3 * time.Millisecond}, {action: "swipe", values: []int{102, 204, 106, 208, 300}},
		{delay: 7 * time.Millisecond},
		{action: "tap", values: []int{100, 220}}, {delay: 3 * time.Millisecond}, {action: "swipe", values: []int{102, 204, 106, 208, 300}},
	}
	if err != nil || !reflect.DeepEqual(plan, want) {
		t.Fatalf("mapped script %v, want %v, err %v", plan, want, err)
	}
}

func TestMapScreenshotAnnotations(t *testing.T) {
	id := strings.Repeat("a", 32)
	args := toolArguments(t, "annotate_screen", `{"items":[{"kind":"circle","x":0,"y":199,"radius":12,"color":"#ffaabb"},{"kind":"text","x":5,"y":6,"text":"看这里"},{"kind":"arrow","points":[[1,2],[3,4]]},{"kind":"path","points":[[0,2],[1,3],[2,4]]}],"duration_ms":350}`)
	mapped, err := croppedActionFrame.mapActions("annotate_screen", args)
	if err != nil {
		t.Fatal(err)
	}
	payload, err := annotationData(id, mapped)
	want := `{"duration_ms":350,"id":"` + id + `","items":[{"color":"#ffaabb","kind":"circle","radius":24,"x":100,"y":599},{"kind":"text","text":"看这里","x":110,"y":212},{"kind":"arrow","points":[[102,204],[106,208]]},{"kind":"path","points":[[100,204],[102,206],[104,208]]}]}`
	if err != nil || string(payload) != want {
		t.Fatalf("mapped annotation %s, want %s, err %v", payload, want, err)
	}
	clear := toolArguments(t, "annotate_screen", `{"items":[]}`)
	mapped, err = croppedActionFrame.mapActions("annotate_screen", clear)
	if err != nil || string(mapped.list) != "[]" {
		t.Fatalf("mapped clear request %s, err %v", mapped.list, err)
	}
}

func TestMapScreenshotActionsRejectInvalidArguments(t *testing.T) {
	for _, tc := range []struct{ name, raw string }{
		{"tap", `{"x":100,"y":0}`},
		{"swipe", `{"x1":0,"y1":0,"x2":0,"y2":200}`},
		{"run_ui_script", `{"steps":[{"action":"tap","x":0,"y":200}]}`},
		{"run_ui_script", `{"steps":[{"action":"tap","x":null,"y":0}]}`},
		{"run_ui_script", `{"steps":[{"action":"wait","duration_ms":5000}],"repeat":25}`},
		{"annotate_screen", `{"items":[{"kind":"circle","x":0,"y":0,"radius":8193}]}`},
		{"annotate_screen", `{"items":[{"kind":"circle","x":0,"y":0,"radius":5000}]}`},
		{"annotate_screen", `{"items":[{"kind":"arrow","points":[[1,2],[null,4]]}]}`},
		{"annotate_screen", `{"items":[{"kind":"path","points":[[1,2],[100,4]]}]}`},
		{"annotate_screen", `{"items":[{"kind":"text","x":0,"y":0,"text":" "}]}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			args := toolArguments(t, tc.name, tc.raw)
			before := string(args.list)
			if _, err := croppedActionFrame.mapActions(tc.name, args); err == nil {
				t.Errorf("accepted invalid arguments %s", tc.raw)
			}
			if string(args.list) != before || (len(args.list) != 0 && !json.Valid(args.list)) {
				t.Fatalf("invalid mapping changed original list from %s to %s", before, args.list)
			}
		})
	}
}
