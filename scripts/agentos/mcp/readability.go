package main

import (
	"context"
	"encoding/binary"
	"image"
)

// Restore a little of the contrast of thin strokes lost in area averaging.
// Use original neighbours, leave near-flat areas and transparency alone,
// and bound the correction so noise and halos don't dominate the PNG.
func readablePreview(ctx context.Context, src image.RGBA64Image, crop image.Rectangle, size image.Point) (*image.NRGBA, error) {
	dst, err := scalePreview(ctx, src, crop, size)
	if err != nil {
		return nil, err
	}
	if size.X < 3 || size.Y < 3 {
		return dst, nil
	}
	stride := dst.Stride
	prev := append([]byte(nil), dst.Pix[:stride]...)
	row := make([]byte, stride)
	for y := 1; y < size.Y-1; y++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		out := dst.Pix[y*stride : (y+1)*stride]
		copy(row, out)
		next := dst.Pix[(y+1)*stride : (y+2)*stride]
		for x := 4; x < stride-4; x += 4 {
			center := binary.LittleEndian.Uint32(row[x:])
			left := binary.LittleEndian.Uint32(row[x-4:])
			right := binary.LittleEndian.Uint32(row[x+4:])
			above := binary.LittleEndian.Uint32(prev[x:])
			below := binary.LittleEndian.Uint32(next[x:])
			if (center&left&right&above&below)>>24 != 255 ||
				(center == left && center == right && center == above && center == below) {
				continue
			}
			for i := x; i < x+3; i++ {
				v := int(row[i])
				edge := 4*v - int(row[i-4]) - int(row[i+4]) - int(prev[i]) - int(next[i])
				if edge <= -36 || edge >= 36 {
					out[i] = byte(min(255, max(0, v+max(-35, min(35, edge/4)))))
				}
			}
		}
		prev, row = row, prev
	}
	return dst, nil
}
