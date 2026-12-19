package main

import (
	"fmt"
	"image"
)

// Each stdio server serializes observations and actions. Keep its geometry
// private to that connection, never in the transcript or in a shared cache.
type screenFrame struct {
	source     image.Rectangle
	view, full image.Point
	rotation   int
}

func fullPreview(full image.Point) screenFrame {
	if full.X <= 0 || full.Y <= 0 || full.X > 16384 || full.Y > 16384 {
		return screenFrame{}
	}
	return screenFrame{image.Rectangle{Max: full}, previewSize(full), full, -1}
}

func (f screenFrame) point(x, y int) (int, int, error) {
	if x < 0 || y < 0 || x >= f.view.X || y >= f.view.Y || f.source.Empty() {
		return 0, 0, fmt.Errorf("point outside the current screen (%dx%d)", f.view.X, f.view.Y)
	}
	// Map pixel centres. Tie the first and last pixel to the corresponding
	// edges so gestures starting on a screen edge stay on it.
	axis := func(n, view, source int) int {
		if view == 1 {
			return source / 2
		}
		return (n*(source-1) + (view-1)/2) / (view - 1)
	}
	return f.source.Min.X + axis(x, f.view.X, f.source.Dx()), f.source.Min.Y + axis(y, f.view.Y, f.source.Dy()), nil
}

func (f screenFrame) radius(n int) (int, error) {
	if n < 1 || n > 8192 || f.view.X < 1 {
		return 0, fmt.Errorf("invalid radius")
	}
	r := (n*f.source.Dx() + f.view.X/2) / f.view.X
	if r < 1 || r > 8192 {
		return 0, fmt.Errorf("radius outside supported range")
	}
	return r, nil
}

// Called with the guest action lock held. A rotation invalidates a previously
// observed layout; never guess where to click on the new one.
func (g guest) checkFrame() error {
	if g.frame == nil {
		return nil
	}
	size, rotation := g.displayGeometry()
	if size == (image.Point{}) {
		return nil
	}
	if g.frame.full == (image.Point{}) {
		*g.frame = fullPreview(size)
		g.frame.rotation = rotation
	} else if g.frame.full != size || (rotation >= 0 && g.frame.rotation >= 0 && rotation != g.frame.rotation) {
		return fmt.Errorf("display changed; inspect the current screen again before acting")
	}
	return nil
}

func (g guest) screenActions(name string, args parsedArguments) (parsedArguments, error) {
	if err := g.checkFrame(); err != nil {
		return parsedArguments{}, err
	}
	if g.frame == nil || g.frame.full == (image.Point{}) {
		return args, nil
	}
	return g.frame.mapActions(name, args)
}
