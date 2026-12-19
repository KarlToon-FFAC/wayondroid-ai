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
	size, _ := g.displayGeometry()
	return size
}

func (g guest) displayGeometry() (image.Point, int) {
	if g.a11yDirectory == "" {
		return image.Point{}, -1
	}
	dir, err := os.Lstat(g.a11yDirectory)
	if err != nil || !dir.IsDir() {
		return image.Point{}, -1
	}
	path := filepath.Join(g.a11yDirectory, "display.size")
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return image.Point{}, -1
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return image.Point{}, -1
	}
	const limit = 32
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || len(data) > limit {
		return image.Point{}, -1
	}
	width, rest, _ := strings.Cut(strings.TrimRight(string(data), "\r\n"), " ")
	height, rotation, _ := strings.Cut(rest, " ")
	size := parseDisplaySize(width, height)
	if size == (image.Point{}) || strings.Contains(rotation, " ") {
		return image.Point{}, -1
	}
	return size, parseDisplayRotation(rotation)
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

func parseDisplayRotation(value string) int {
	if len(value) == 1 && value[0] >= '0' && value[0] <= '3' {
		return int(value[0] - '0')
	}
	return -1
}

func (g guest) mapUI(c content) (content, error) {
	if strings.HasPrefix(c.Text, "Fallback activity View Hierarchy\n") {
		c.Text = activityBounds.ReplaceAllString(c.Text, `$1`)
		c.Text += "\nScreen coordinates are unavailable for this activity hierarchy."
		return c, nil
	}

	decoder := xml.NewDecoder(strings.NewReader(c.Text))
	var output strings.Builder
	encoder := xml.NewEncoder(&output)
	var frame screenFrame
	foundRoot := false
	removedBounds := false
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
				frame = g.hierarchyFrame(element)
				if frame.full != (image.Point{}) {
					setUIAttribute(&element, "width", strconv.Itoa(frame.view.X))
					setUIAttribute(&element, "height", strconv.Itoa(frame.view.Y))
				}
			} else if element.Name.Local == "node" {
				attributes := element.Attr[:0]
				for _, attr := range element.Attr {
					if attr.Name == (xml.Name{Local: "bounds"}) {
						if frame.full == (image.Point{}) {
							removedBounds = true
							continue
						}
						if frame.view != frame.full {
							attr.Value = scaleNodeBounds(attr.Value, frame)
						}
					}
					attributes = append(attributes, attr)
				}
				element.Attr = attributes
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
	if frame.full == (image.Point{}) && !removedBounds {
		return c, nil
	}
	if g.frame != nil && frame.full != (image.Point{}) {
		*g.frame = frame
	}
	c.Text = output.String()
	return c, nil
}

func (g guest) hierarchyFrame(element xml.StartElement) screenFrame {
	var width, height string
	rotation := -1
	for _, attr := range element.Attr {
		switch attr.Name {
		case xml.Name{Local: "width"}:
			width = attr.Value
		case xml.Name{Local: "height"}:
			height = attr.Value
		case xml.Name{Local: "rotation"}:
			rotation = parseDisplayRotation(attr.Value)
		}
	}
	full := parseDisplaySize(width, height)
	publishedSize, publishedRotation := g.displayGeometry()
	if full == (image.Point{}) {
		if publishedSize != (image.Point{}) {
			if rotation >= 0 && publishedRotation >= 0 && rotation != publishedRotation {
				// The dimensions and hierarchy describe different orientations.
				return screenFrame{}
			}
			full = publishedSize
		} else if g.frame != nil && rotation >= 0 && g.frame.rotation == rotation {
			full = g.frame.full
		}
	}
	frame := fullPreview(full)
	if frame.full == (image.Point{}) {
		return frame
	}
	if rotation < 0 && publishedSize == full {
		rotation = publishedRotation
	}
	frame.rotation = rotation
	if g.frame != nil && g.frame.full == full && g.frame.view == full {
		frame.view = full
	}
	return frame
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
