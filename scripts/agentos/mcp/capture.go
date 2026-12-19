package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"image"
)

// Android 13 screencap writes a 16-byte little-endian header and tightly
// packed rows on stdout. Keep raw pixels local and encode just once, after
// filtering. Use the system PNG path for unknown formats and layouts.
const rawLimit = 32*1024*1024 + 16

func rawScreen(data []byte) *image.RGBA {
	if len(data) < 16 || len(data) > rawLimit {
		return nil
	}
	u32 := binary.LittleEndian.Uint32
	w, h, format := int(u32(data)), int(u32(data[4:])), u32(data[8:])
	if w < 1 || h < 1 || w > captureMaxEdge || h > captureMaxEdge || 4*w*h != len(data)-16 || format != 1 {
		return nil
	}
	return &image.RGBA{Pix: data[16:], Stride: 4 * w, Rect: image.Rect(0, 0, w, h)}
}

func (g guest) capture(ctx context.Context, original bool) ([]byte, screenFrame, error) {
	size, rotation := g.displayGeometry()
	data, frame, err := g.capturePixels(ctx, fullPreview(size), original)
	if err != nil {
		return nil, screenFrame{}, err
	}
	current, angle := g.displayGeometry()
	if (current != (image.Point{}) && current != frame.full) ||
		(rotation >= 0 && angle >= 0 && angle != rotation) {
		return nil, screenFrame{}, fmt.Errorf("display changed during capture; inspect the screen again")
	}
	frame.rotation = angle
	return data, frame, nil
}

func (g guest) capturePixels(ctx context.Context, expected screenFrame, original bool) ([]byte, screenFrame, error) {
	// An unscaled small display already has an efficient native PNG encoder.
	if !original && expected.view != expected.full && expected.full.X*expected.full.Y <= (rawLimit-16)/4 {
		data, err := g.run(ctx, rawLimit, "screencap")
		if ctx.Err() != nil {
			return nil, screenFrame{}, ctx.Err()
		}
		if src := rawScreen(data); err == nil && src != nil {
			frame := fullPreview(src.Rect.Size())
			var img image.Image = src
			if frame.view != frame.full {
				img, err = readablePreview(ctx, src, src.Rect, frame.view)
				if err != nil {
					return nil, screenFrame{}, err
				}
			}
			out, err := encodePreview(ctx, img)
			return out, frame, err
		}
	}
	data, err := g.run(ctx, maxPNG, "screencap", "-p")
	if err != nil {
		return nil, screenFrame{}, err
	}
	data, source, view, full, err := previewPNG(ctx, data, image.Rectangle{}, original)
	return data, screenFrame{source, view, full, -1}, err
}
