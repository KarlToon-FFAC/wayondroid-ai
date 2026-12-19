package main

import (
	"encoding/xml"
	"fmt"
	"image"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
)

var (
	nodeBounds = regexp.MustCompile(`^\[(-?[0-9]+),(-?[0-9]+)\]\[(-?[0-9]+),(-?[0-9]+)\]$`)
	// View.toString() renders these positions relative to each view's parent.
	activityBounds = regexp.MustCompile(`[ \t]-?[0-9]+,-?[0-9]+--?[0-9]+,-?[0-9]+([ \t}]|$)`)
)

func (g guest) displaySize() image.Point {
	if g.a11yDirectory == "" {
		return image.Point{}
	}
	dir, err := os.Lstat(g.a11yDirectory)
	if err != nil || !dir.IsDir() {
		return image.Point{}
	}
	path := filepath.Join(g.a11yDirectory, "display.size")
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return image.Point{}
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return image.Point{}
	}
	const limit = 32
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || len(data) > limit {
		return image.Point{}
	}
	width, height, ok := strings.Cut(strings.TrimRight(string(data), "\r\n"), " ")
	if !ok {
		return image.Point{}
	}
	return parseDisplaySize(width, height)
}

func parseDisplaySize(width, height string) image.Point {
	const maxDisplaySide = 16384
	x, xErr := strconv.ParseUint(width, 10, 16)
	y, yErr := strconv.ParseUint(height, 10, 16)
	if xErr != nil || yErr != nil || x == 0 || y == 0 || x > maxDisplaySide || y > maxDisplaySide {
		return image.Point{}
	}
	return image.Pt(int(x), int(y))
}

func (g guest) mapUI(c content) (content, error) {
	full := g.displaySize()
	if full == (image.Point{}) && g.frame != nil {
		full = g.frame.full
	}
	if strings.HasPrefix(c.Text, "Fallback activity View Hierarchy\n") {
		if g.frame != nil {
			*g.frame = fullPreview(full)
		}
		c.Text = activityBounds.ReplaceAllString(c.Text, `$1`)
		c.Text += "\nScreen coordinates are unavailable for this activity hierarchy."
		return c, nil
	}

	decoder := xml.NewDecoder(strings.NewReader(c.Text))
	var output strings.Builder
	encoder := xml.NewEncoder(&output)
	var frame screenFrame
	foundRoot := false
	for {
		token, err := decoder.Token()
		if err == io.EOF {
			break
		}
		if err != nil {
			return content{}, fmt.Errorf("read UI hierarchy: %w", err)
		}
		if element, ok := token.(xml.StartElement); ok {
			if !foundRoot {
				foundRoot = true
				if size := hierarchyDisplaySize(element); size != (image.Point{}) {
					full = size
				}
				frame = fullPreview(full)
				if frame == (screenFrame{}) {
					if g.frame != nil {
						*g.frame = frame
					}
					return c, nil
				}
				setUIAttribute(&element, "width", strconv.Itoa(frame.view.X))
				setUIAttribute(&element, "height", strconv.Itoa(frame.view.Y))
			} else if element.Name.Local == "node" && frame.view != frame.full {
				for i, attr := range element.Attr {
					if attr.Name == (xml.Name{Local: "bounds"}) {
						element.Attr[i].Value = scaleNodeBounds(attr.Value, frame)
					}
				}
			}
			token = element
		}
		if err := encoder.EncodeToken(token); err != nil {
			return content{}, fmt.Errorf("write UI hierarchy: %w", err)
		}
	}
	if err := encoder.Close(); err != nil {
		return content{}, fmt.Errorf("write UI hierarchy: %w", err)
	}
	if g.frame != nil {
		*g.frame = frame
	}
	c.Text = output.String()
	return c, nil
}

func hierarchyDisplaySize(element xml.StartElement) image.Point {
	var width, height string
	for _, attr := range element.Attr {
		switch attr.Name {
		case xml.Name{Local: "width"}:
			width = attr.Value
		case xml.Name{Local: "height"}:
			height = attr.Value
		}
	}
	return parseDisplaySize(width, height)
}

func setUIAttribute(element *xml.StartElement, name, value string) {
	xmlName := xml.Name{Local: name}
	for i, attr := range element.Attr {
		if attr.Name == xmlName {
			element.Attr[i].Value = value
			return
		}
	}
	element.Attr = append(element.Attr, xml.Attr{Name: xmlName, Value: value})
}

func scaleNodeBounds(value string, frame screenFrame) string {
	match := nodeBounds.FindStringSubmatch(value)
	if match == nil {
		return value
	}
	var edges [4]int64
	for i := range edges {
		var err error
		edges[i], err = strconv.ParseInt(match[i+1], 10, 32)
		if err != nil {
			return value
		}
	}
	left := scaleBoundEdge(edges[0], frame.view.X, frame.full.X, false)
	top := scaleBoundEdge(edges[1], frame.view.Y, frame.full.Y, false)
	right := scaleBoundEdge(edges[2], frame.view.X, frame.full.X, true)
	bottom := scaleBoundEdge(edges[3], frame.view.Y, frame.full.Y, true)
	return fmt.Sprintf("[%d,%d][%d,%d]", left, top, right, bottom)
}

func scaleBoundEdge(edge int64, view, full int, ceil bool) int64 {
	numerator := edge * int64(view)
	quotient, remainder := numerator/int64(full), numerator%int64(full)
	if ceil && remainder > 0 {
		return quotient + 1
	}
	if !ceil && remainder < 0 {
		return quotient - 1
	}
	return quotient
}
