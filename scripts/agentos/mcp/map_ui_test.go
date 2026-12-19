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

func TestDisplayGeometry(t *testing.T) {
	g := guest{a11yDirectory: t.TempDir()}
	path := filepath.Join(g.a11yDirectory, "display.size")
	if size, rotation := g.displayGeometry(); size != (image.Point{}) || rotation != -1 {
		t.Fatalf("missing display geometry: %v, %d", size, rotation)
	}
	for _, tt := range []struct {
		data     string
		want     image.Point
		rotation int
	}{
		{"800 2048\n", image.Pt(800, 2048), -1},
		{"2048 800 1", image.Pt(2048, 800), 1},
		{"800 2048 2\n", image.Pt(800, 2048), 2},
		{"800 2048 4\n", image.Pt(800, 2048), -1},
		{"0 800 0\n", image.Point{}, -1},
		{"800 16385\n", image.Point{}, -1},
		{"800 2048 1 extra\n", image.Point{}, -1},
		{"800\u00a02048\n", image.Point{}, -1},
		{"800 2048" + strings.Repeat("\n", 40), image.Point{}, -1},
	} {
		if err := os.WriteFile(path, []byte(tt.data), 0600); err != nil {
			t.Fatal(err)
		}
		if size, rotation := g.displayGeometry(); size != tt.want || rotation != tt.rotation {
			t.Errorf("display geometry for %q = %v, %d, want %v, %d", tt.data, size, rotation, tt.want, tt.rotation)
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
	if size, rotation := g.displayGeometry(); size != (image.Point{}) || rotation != -1 {
		t.Errorf("read a display size symlink: %v, %d", size, rotation)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(path, 0600); err != nil {
		t.Fatal(err)
	}
	if size, rotation := g.displayGeometry(); size != (image.Point{}) || rotation != -1 {
		t.Errorf("read a display size FIFO: %v, %d", size, rotation)
	}
}

func TestMapUIUsesHierarchyDimensions(t *testing.T) {
	full := image.Pt(800, 2048)
	frame := screenFrame{source: image.Rect(100, 100, 200, 200), view: image.Pt(100, 100), full: full, rotation: 2}
	g := guest{frame: &frame, a11yDirectory: t.TempDir()}
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte("2048 800 1\n"), 0600); err != nil {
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
	if tree.Width != 375 || tree.Height != 960 || tree.Rotation != 0 || tree.Node.Bounds != "[-2,1][376,962]" {
		t.Errorf("unexpected mapped hierarchy: %s", got.Text)
	}
	if tree.Node.Text != `literal bounds="[0,0][800,2048]" & 中文` || tree.Node.ID != "com.example:id/label" {
		t.Errorf("mapped hierarchy changed node content: %+v", tree.Node)
	}
	want := fullPreview(full)
	want.rotation = 0
	if frame != want {
		t.Errorf("hierarchy did not reset the crop: %+v", frame)
	}
}

func TestMapUIUsesPublishedOrPreviousFullSize(t *testing.T) {
	full := image.Pt(2048, 800)
	frame := fullPreview(image.Pt(800, 2048))
	g := guest{frame: &frame, a11yDirectory: t.TempDir()}
	path := filepath.Join(g.a11yDirectory, "display.size")
	if err := os.WriteFile(path, []byte("2048 800 1\n"), 0600); err != nil {
		t.Fatal(err)
	}
	input := content{Type: "text", Text: `<hierarchy><node bounds="[0,0][2048,800]"/></hierarchy>`}
	want := fullPreview(full)
	want.rotation = 1
	for i := 0; i < 2; i++ {
		got, err := g.mapUI(input)
		if err != nil || !strings.Contains(got.Text, `bounds="[0,0][960,375]"`) || frame != want {
			t.Fatalf("mapUI = %q, %v, frame = %+v", got.Text, err, frame)
		}
		if i == 0 {
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
			input.Text = `<hierarchy rotation="1"><node bounds="[0,0][2048,800]"/></hierarchy>`
		}
	}
}

func TestMapUIOmitsBoundsWithoutMatchingGeometry(t *testing.T) {
	previous := fullPreview(image.Pt(800, 2048))
	previous.rotation = 0
	input := content{Type: "text", Text: `<hierarchy rotation="2"><node bounds="[0,0][8,20]" text="label"/></hierarchy>`}
	for _, tt := range []struct {
		name      string
		previous  screenFrame
		published string
	}{
		{name: "size unknown"},
		{name: "rotation unknown", previous: fullPreview(previous.full)},
		{name: "previous rotation changed", previous: previous},
		{name: "published rotation changed", previous: previous, published: "800 2048 0\n"},
	} {
		t.Run(tt.name, func(t *testing.T) {
			frame := tt.previous
			g := guest{frame: &frame, a11yDirectory: t.TempDir()}
			if tt.published != "" {
				if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte(tt.published), 0600); err != nil {
					t.Fatal(err)
				}
			}
			if got, err := g.mapUI(input); err != nil || strings.Contains(got.Text, "bounds=") ||
				!strings.Contains(got.Text, `text="label"`) || frame != tt.previous {
				t.Errorf("mapUI = %q, %v, frame = %+v", got.Text, err, frame)
			}
		})
	}
}

func TestMapUIPreservesFullResolutionMapping(t *testing.T) {
	full := image.Pt(800, 2048)
	frame := screenFrame{source: image.Rectangle{Max: full}, view: full, full: full, rotation: 0}
	g := guest{frame: &frame}
	input := content{Type: "text", Text: `<hierarchy rotation="2" width="800" height="2048"><node bounds="[0,0][800,2048]"/></hierarchy>`}
	got, err := g.mapUI(input)
	if err != nil || !strings.Contains(got.Text, `bounds="[0,0][800,2048]"`) ||
		frame.view != full || frame.rotation != 2 {
		t.Errorf("mapUI = %q, %v, frame = %+v", got.Text, err, frame)
	}
}

func TestMapUIOmitsRelativeActivityBounds(t *testing.T) {
	previous := fullPreview(image.Pt(800, 2048))
	previous.rotation = 0
	frame := previous
	g := guest{frame: &frame, a11yDirectory: t.TempDir()}
	if err := os.WriteFile(filepath.Join(g.a11yDirectory, "display.size"), []byte("800 2048 2\n"), 0600); err != nil {
		t.Fatal(err)
	}
	input := content{Type: "text", Text: "Fallback activity View Hierarchy\n    View Hierarchy:\n" +
		"      android.widget.TextView{2fd2e V.ED..... ........ -5,4-99,103 #7f010203 app:id/label}\n"}
	got, err := g.mapUI(input)
	if err != nil || !strings.Contains(got.Text, "app:id/label") ||
		!strings.Contains(got.Text, "Screen coordinates are unavailable") ||
		strings.Contains(got.Text, "-5,4-99,103") || frame != previous {
		t.Errorf("mapUI activity fallback = %q, %v, frame = %+v", got.Text, err, frame)
	}
}
