package main

import (
	"bytes"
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
	if w < 1 || h < 1 || w > captureMaxEdge || h > captureMaxEdge || 4*w*h != len(data)-16 || (format != 1 && format != 2) {
		return nil
	}
	if format == 2 { // Android RGBX_8888: padding has no opacity semantics.
		for i := 19; i < len(data); i += 4 {
			data[i] = 255
		}
	}
	return &image.RGBA{Pix: data[16:], Stride: 4 * w, Rect: image.Rect(0, 0, w, h)}
}

func (g guest) capture(ctx context.Context, original bool) ([]byte, screenFrame, error) {
	size, rotation := g.observedDisplayGeometry(ctx)
	data, frame, err := g.capturePixels(ctx, fullPreview(size), original)
	if err != nil {
		return nil, screenFrame{}, err
	}
	current, angle := g.observedDisplayGeometry(ctx)
	if (current != (image.Point{}) && current != frame.full) ||
		(rotation >= 0 && angle >= 0 && angle != rotation) {
		return nil, screenFrame{}, fmt.Errorf("display changed during capture; inspect the screen again")
	}
	frame.rotation = angle
	return data, frame, nil
}

func (g guest) capturePixels(ctx context.Context, expected screenFrame, original bool) ([]byte, screenFrame, error) {
	// An unscaled small display already has an efficient native PNG encoder.
	var pngData []byte
	if !original && (g.timing == nil || !g.timing.pngOnly) && expected.view != expected.full && expected.full.X*expected.full.Y <= (rawLimit-16)/4 {
		limit := 16 + 4*expected.full.X*expected.full.Y
		data, err := g.run(ctx, limit, "screencap")
		if ctx.Err() != nil {
			return nil, screenFrame{}, ctx.Err()
		}
		if err != nil {
			// A failed capture or GPU timeout is not an encoding mismatch.
			// Never queue a second full display readback for this request.
			return nil, screenFrame{}, err
		}
		if src := rawScreen(data); src != nil {
			g.timing.captured()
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
		// Unsupported ROMs should pay for a format probe only once per
		// session. Some already return PNG even without the -p argument.
		if g.timing != nil {
			g.timing.pngOnly = true
		}
		if bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n")) {
			pngData = data
		}
	}
	if pngData == nil {
		var err error
		pngData, err = g.run(ctx, maxPNG, "screencap", "-p")
		if err != nil {
			return nil, screenFrame{}, err
		}
	}
	g.timing.captured()
	data, source, view, full, err := previewPNG(ctx, pngData, image.Rectangle{}, original)
	return data, screenFrame{source, view, full, -1}, err
}
