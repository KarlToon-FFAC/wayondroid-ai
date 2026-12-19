package main

import (
	"encoding/xml"
	"image"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

func TestDisplaySize(t *testing.T) {
	g := guest{a11yDirectory: t.TempDir()}
	path := filepath.Join(g.a11yDirectory, "display.size")
	if got := g.displaySize(); got != (image.Point{}) {
		t.Fatalf("missing display size: %v", got)
	}
	for _, tt := range []struct {
		data string
		want image.Point
	}{
		{"800 2048\n", image.Pt(800, 2048)},
		{"2048 800", image.Pt(2048, 800)},
		{"0 800\n", image.Point{}},
		{"800 16385\n", image.Point{}},
		{"800 2048 1\n", image.Point{}},
		{"800\u00a02048\n", image.Point{}},
		{"800 2048" + strings.Repeat("\n", 40), image.Point{}},
	} {
		if err := os.WriteFile(path, []byte(tt.data), 0600); err != nil {
			t.Fatal(err)
		}
		if got := g.displaySize(); got != tt.want {
			t.Errorf("display size for %q = %v, want %v", tt.data, got, tt.want)
		}
	}
	other := filepath.Join(t.TempDir(), "other")
	if err := os.WriteFile(other, []byte("800 2048"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(other, path); err != nil {
		t.Fatal(err)
	}
	if got := g.displaySize(); got != (image.Point{}) {
		t.Errorf("read a display size symlink: %v", got)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(path, 0600); err != nil {
		t.Fatal(err)
	}
	if got := g.displaySize(); got != (image.Point{}) {
		t.Errorf("read a display size FIFO: %v", got)
	}
}

func TestMapUIUsesHierarchyDimensions(t *testing.T) {
	full := image.Pt(800, 2048)
	frame := screenFrame{image.Rect(100, 100, 200, 200), image.Pt(100, 100), full}
	g := guest{frame: &frame, a11yDirectory: t.TempDir()}
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte("2048 800\n"), 0600); err != nil {
		t.Fatal(err)
	}
	const input = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<hierarchy rotation="0" width="800" height="2048"><node bounds="[-3,3][801,2051]"
text='literal bounds="[0,0][800,2048]" &amp; 中文' resource-id="com.example:id/label"/></hierarchy>`
	got, err := g.mapUI(content{Type: "text", Text: input})
	if err != nil {
		t.Fatal(err)
	}
	var tree struct {
		Width    int `xml:"width,attr"`
		Height   int `xml:"height,attr"`
		Rotation int `xml:"rotation,attr"`
		Node     struct {
			Bounds string `xml:"bounds,attr"`
			Text   string `xml:"text,attr"`
			ID     string `xml:"resource-id,attr"`
		} `xml:"node"`
	}
	if err := xml.Unmarshal([]byte(got.Text), &tree); err != nil {
		t.Fatal(err)
	}
	if tree.Width != 400 || tree.Height != 1024 || tree.Rotation != 0 || tree.Node.Bounds != "[-2,1][401,1026]" {
		t.Errorf("unexpected mapped hierarchy: %s", got.Text)
	}
	if tree.Node.Text != `literal bounds="[0,0][800,2048]" & 中文` || tree.Node.ID != "com.example:id/label" {
		t.Errorf("mapped hierarchy changed node content: %+v", tree.Node)
	}
	if frame != fullPreview(full) {
		t.Errorf("hierarchy did not reset the crop: %+v", frame)
	}
}

func TestMapUIUsesPublishedOrPreviousFullSize(t *testing.T) {
	full := image.Pt(2048, 800)
	frame := fullPreview(image.Pt(800, 2048))
	g := guest{frame: &frame, a11yDirectory: t.TempDir()}
	path := filepath.Join(g.a11yDirectory, "display.size")
	if err := os.WriteFile(path, []byte("2048 800\n"), 0600); err != nil {
		t.Fatal(err)
	}
	input := content{Type: "text", Text: `<hierarchy><node bounds="[0,0][2048,800]"/></hierarchy>`}
	for i := 0; i < 2; i++ {
		got, err := g.mapUI(input)
		if err != nil || !strings.Contains(got.Text, `bounds="[0,0][1024,400]"`) || frame != fullPreview(full) {
			t.Fatalf("mapUI = %q, %v, frame = %+v", got.Text, err, frame)
		}
		if i == 0 {
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
		}
	}
}

func TestMapUIWithoutDisplaySize(t *testing.T) {
	frame := screenFrame{source: image.Rect(10, 10, 50, 50), view: image.Pt(40, 40)}
	g := guest{frame: &frame}
	input := content{Type: "text", Text: `<hierarchy><node bounds="[0,0][8,20]"/></hierarchy>`}
	if got, err := g.mapUI(input); err != nil || got != input || frame != (screenFrame{}) {
		t.Errorf("mapUI = %q, %v, frame = %+v", got.Text, err, frame)
	}
}

func TestMapUIOmitsRelativeActivityBounds(t *testing.T) {
	g := guest{}
	input := content{Type: "text", Text: "Fallback activity View Hierarchy\n    View Hierarchy:\n" +
		"      android.widget.TextView{2fd2e V.ED..... ........ -5,4-99,103 #7f010203 app:id/label}\n"}
	got, err := g.mapUI(input)
	if err != nil || !strings.Contains(got.Text, "app:id/label") ||
		!strings.Contains(got.Text, "Screen coordinates are unavailable") ||
		strings.Contains(got.Text, "-5,4-99,103") {
		t.Errorf("mapUI activity fallback = %q, %v", got.Text, err)
	}
}
