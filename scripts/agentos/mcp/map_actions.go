package main

import (
	"encoding/json"
	"fmt"
	"maps"
	"strconv"
	"strings"
)

func gestureCoordinatePairs(action string) [][2]string {
	switch action {
	case "tap", "double_tap", "long_press":
		return [][2]string{{"x", "y"}}
	case "two_finger":
		return [][2]string{{"x1", "y1"}, {"x2", "y2"}, {"x3", "y3"}, {"x4", "y4"}}
	case "swipe", "drag":
		return [][2]string{{"x1", "y1"}, {"x2", "y2"}}
	default:
		return nil
	}
}

func (f screenFrame) mapActions(name string, args parsedArguments) (parsedArguments, error) {
	switch name {
	case "tap", "swipe", "drag", "long_press", "double_tap", "two_finger":
		args.numbers = maps.Clone(args.numbers)
		for _, pair := range gestureCoordinatePairs(name) {
			x, y, err := f.point(args.numbers[pair[0]], args.numbers[pair[1]])
			if err != nil {
				return parsedArguments{}, err
			}
			args.numbers[pair[0]], args.numbers[pair[1]] = x, y
		}
	case "run_ui_script":
		return f.mapScript(args)
	case "annotate_screen":
		return f.mapAnnotations(args)
	}
	return args, nil
}

func (f screenFrame) mapScript(args parsedArguments) (parsedArguments, error) {
	// Validate before rewriting so malformed inputs remain invalid.
	if _, err := parseScript(args); err != nil {
		return parsedArguments{}, err
	}
	var steps []map[string]json.RawMessage
	if err := json.Unmarshal(args.list, &steps); err != nil {
		return parsedArguments{}, err
	}
	for i, step := range steps {
		var action string
		json.Unmarshal(step["action"], &action) // Validated by parseScript.
		for _, pair := range gestureCoordinatePairs(action) {
			if err := f.mapJSONPoint(step, pair[0], pair[1]); err != nil {
				return parsedArguments{}, fmt.Errorf("script step %d: %w", i+1, err)
			}
		}
	}
	var err error
	args.list, err = json.Marshal(steps)
	return args, err
}

func (f screenFrame) mapAnnotations(args parsedArguments) (parsedArguments, error) {
	// Match the request ID length when checking the original payload size.
	if _, err := annotationData(strings.Repeat("0", 32), args); err != nil {
		return parsedArguments{}, err
	}
	var items []map[string]json.RawMessage
	if err := json.Unmarshal(args.list, &items); err != nil {
		return parsedArguments{}, err
	}
	for i, item := range items {
		if err := f.mapAnnotation(item); err != nil {
			return parsedArguments{}, fmt.Errorf("annotation item %d: %w", i+1, err)
		}
	}
	var err error
	args.list, err = json.Marshal(items)
	return args, err
}

func (f screenFrame) mapAnnotation(item map[string]json.RawMessage) error {
	var kind string
	json.Unmarshal(item["kind"], &kind) // Validated by annotationData.
	switch kind {
	case "circle", "text":
		if err := f.mapJSONPoint(item, "x", "y"); err != nil {
			return err
		}
		if kind == "circle" {
			var radius int
			json.Unmarshal(item["radius"], &radius)
			radius, err := f.radius(radius)
			if err != nil {
				return err
			}
			item["radius"] = json.RawMessage(strconv.Itoa(radius))
		}
	case "arrow", "path":
		var points [][2]int
		json.Unmarshal(item["points"], &points)
		for i, point := range points {
			x, y, err := f.point(point[0], point[1])
			if err != nil {
				return fmt.Errorf("point %d: %w", i+1, err)
			}
			points[i] = [2]int{x, y}
		}
		var err error
		item["points"], err = json.Marshal(points)
		return err
	}
	return nil
}

// mapJSONPoint rewrites coordinates already validated by parseScript or annotationData.
func (f screenFrame) mapJSONPoint(fields map[string]json.RawMessage, xKey, yKey string) error {
	var x, y int
	json.Unmarshal(fields[xKey], &x)
	json.Unmarshal(fields[yKey], &y)
	x, y, err := f.point(x, y)
	if err != nil {
		return err
	}
	fields[xKey] = json.RawMessage(strconv.Itoa(x))
	fields[yKey] = json.RawMessage(strconv.Itoa(y))
	return nil
}
