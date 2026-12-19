package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"math"
)

const (
	previewMaxEdge   = 960
	previewMaxPixels = 600_000
	captureMaxEdge   = 8192
	captureMaxPixels = 16 * 1024 * 1024
)

func previewSize(source image.Point) image.Point {
	if source.X <= 0 || source.Y <= 0 {
		return image.Point{}
	}
	long, short := max(source.X, source.Y), min(source.X, source.Y)
	aspect := float64(short) / float64(long)
	edge := min(long, previewMaxEdge)
	side := max(1, int(math.Round(float64(edge)*aspect)))
	if edge*side > previewMaxPixels {
		edge = min(edge, int(math.Sqrt(previewMaxPixels/aspect)))
		side = max(1, int(float64(edge)*aspect))
	}
	if source.X >= source.Y {
		return image.Pt(edge, side)
	}
	return image.Pt(side, edge)
}

// previewPNG returns the PNG, its source rectangle, and its output and capture sizes.
// A zero rectangle requests the entire capture.
func previewPNG(ctx context.Context, data []byte, crop image.Rectangle, native bool) ([]byte, image.Rectangle, image.Point, image.Point, error) {
	var emptyRect image.Rectangle
	var emptySize image.Point
	if err := ctx.Err(); err != nil {
		return nil, emptyRect, emptySize, emptySize, err
	}
	input := &previewReader{Reader: bytes.NewReader(data), ctx: ctx}
	config, err := png.DecodeConfig(input)
	if err != nil {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("invalid screenshot PNG: %w", err)
	}
	if config.Width <= 0 || config.Height <= 0 || config.Width > captureMaxEdge || config.Height > captureMaxEdge ||
		config.Width*config.Height > captureMaxPixels {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("screenshot dimensions %dx%d exceed capture limits", config.Width, config.Height)
	}
	captureSize := image.Pt(config.Width, config.Height)
	bounds := image.Rectangle{Max: captureSize}
	if crop == emptyRect {
		crop = bounds
	}
	if crop.Empty() || !crop.In(bounds) {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("screenshot crop %v is outside capture bounds %v", crop, bounds)
	}
	size := crop.Size()
	if !native {
		size = previewSize(size)
	}
	input.Reset(data)
	decoded, err := png.Decode(input)
	if err != nil {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("invalid screenshot PNG: %w", err)
	}
	if input.Len() != 0 {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("invalid screenshot PNG: data after IEND")
	}
	if err := ctx.Err(); err != nil {
		return nil, emptyRect, emptySize, emptySize, err
	}
	if size == captureSize && crop == bounds {
		return data, crop, size, captureSize, nil
	}
	if size == crop.Size() {
		decoded = decoded.(interface {
			SubImage(image.Rectangle) image.Image
		}).SubImage(crop)
	} else {
		decoded, err = readablePreview(ctx, decoded.(image.RGBA64Image), crop, size)
		if err != nil {
			return nil, emptyRect, emptySize, emptySize, err
		}
	}
	output, err := encodePreview(ctx, decoded)
	if err != nil {
		return nil, emptyRect, emptySize, emptySize, fmt.Errorf("encode screenshot preview: %w", err)
	}
	return output, crop, size, captureSize, nil
}

func encodePreview(ctx context.Context, source image.Image) ([]byte, error) {
	// BestCompression adds substantially more CPU time for small additional
	// byte savings on UI previews. Both levels preserve the same pixels.
	const level = png.DefaultCompression
	encoded, err := encodePreviewLevel(ctx, source, level)
	if err != nil {
		return nil, err
	}
	palette, err := exactPreviewPalette(ctx, source)
	if err != nil {
		return nil, err
	}
	if palette != nil {
		indexed, err := encodePreviewLevel(ctx, palette, level)
		if err != nil {
			return nil, err
		}
		if len(indexed) < len(encoded) {
			return indexed, nil
		}
	}
	return encoded, nil
}

func encodePreviewLevel(ctx context.Context, source image.Image, level png.CompressionLevel) ([]byte, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	output := &previewWriter{ctx: ctx}
	encoder := png.Encoder{CompressionLevel: level}
	if err := encoder.Encode(output, source); err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return output.Bytes(), nil
}

func exactPreviewPalette(ctx context.Context, source image.Image) (*image.Paletted, error) {
	var pixels []byte
	var stride int
	var requireOpaque bool
	switch img := source.(type) {
	case *image.NRGBA:
		pixels, stride = img.Pix, img.Stride
	case *image.RGBA:
		pixels, stride = img.Pix, img.Stride
		requireOpaque = true
	default:
		// PNG already supports grayscale and palette images directly. It
		// writes 16-bit images at their original precision.
		return nil, nil
	}
	bounds := source.Bounds()
	indexed := image.NewPaletted(bounds, nil)
	indices := make(map[uint32]uint8, 256)
	var colors [256]uint32
	for y := 0; y < bounds.Dy(); y++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		input := pixels[y*stride : y*stride+bounds.Dx()*4]
		row := indexed.Pix[y*indexed.Stride : y*indexed.Stride+bounds.Dx()]
		for x := range row {
			key := binary.LittleEndian.Uint32(input[x*4:])
			index, found := indices[key]
			if !found {
				if (requireOpaque && uint8(key>>24) != 255) || len(indices) == len(colors) {
					return nil, nil
				}
				index = uint8(len(indices))
				indices[key] = index
				colors[index] = key
			}
			row[x] = index
		}
	}
	indexed.Palette = make(color.Palette, len(indices))
	for i, key := range colors[:len(indices)] {
		indexed.Palette[i] = color.NRGBA{R: uint8(key), G: uint8(key >> 8), B: uint8(key >> 16), A: uint8(key >> 24)}
	}
	return indexed, nil
}

type previewReader struct {
	*bytes.Reader
	ctx context.Context
}

func (r *previewReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.Reader.Read(p)
}

type previewWriter struct {
	bytes.Buffer
	ctx context.Context
}

func (w *previewWriter) Write(p []byte) (int, error) {
	if err := w.ctx.Err(); err != nil {
		return 0, err
	}
	return w.Buffer.Write(p)
}

type previewSpan struct {
	start, end  int
	first, last int
}

// previewSpans represents source and destination edges in a shared integer
// coordinate system, so each weight is an exact length of source-pixel coverage.
func previewSpans(source, destination int) []previewSpan {
	spans := make([]previewSpan, destination)
	for i := range spans {
		left, right := i*source, (i+1)*source
		start, end := left/destination, (right-1)/destination
		spans[i] = previewSpan{start, end, min(right, (start+1)*destination) - left, right - end*destination}
	}
	return spans
}

func (span previewSpan) weight(index, step int) uint64 {
	if index == span.start {
		return uint64(span.first)
	}
	if index == span.end {
		return uint64(span.last)
	}
	return uint64(step)
}

type previewSum struct {
	r, g, b, a uint64
}

// filterPackedRow uses the same 16-bit premultiplied values as RGBA64At,
// reading one validated span directly from the underlying 8-bit pixels.
func filterPackedRow(row []previewSum, spans []previewSpan, pixels []byte, straightAlpha bool) {
	for x, cols := range spans {
		var value previewSum
		span := pixels[4*cols.start : 4*(cols.end+1)]
		for sx := cols.start; sx <= cols.end; sx++ {
			r, g, b, a := uint64(span[0]), uint64(span[1]), uint64(span[2]), uint64(span[3])
			weight := cols.weight(sx, len(row))
			if straightAlpha && a != 255 {
				alpha := a * 257
				value.r += (r * alpha / 255) * weight
				value.g += (g * alpha / 255) * weight
				value.b += (b * alpha / 255) * weight
			} else {
				factor := weight * 257
				value.r += r * factor
				value.g += g * factor
				value.b += b * factor
			}
			value.a += a * 257 * weight
			span = span[4:]
		}
		row[x] = value
	}
}

func scalePreview(ctx context.Context, source image.RGBA64Image, crop image.Rectangle, size image.Point) (*image.NRGBA, error) {
	dst := image.NewNRGBA(image.Rectangle{Max: size})
	horizontal := previewSpans(crop.Dx(), size.X)
	vertical := previewSpans(crop.Dy(), size.Y)
	row := make([]previewSum, size.X)
	sums := make([]previewSum, size.X)
	lastRow := -1
	var packed []byte
	var lastPackedRow []byte
	var stride int
	var straightAlpha bool
	if crop.In(source.Bounds()) {
		switch src := source.(type) {
		case *image.RGBA:
			packed, stride = src.Pix[src.PixOffset(crop.Min.X, crop.Min.Y):], src.Stride
		case *image.NRGBA:
			packed, stride = src.Pix[src.PixOffset(crop.Min.X, crop.Min.Y):], src.Stride
			straightAlpha = true
		}
	}
	// Each destination pixel covers crop.Dx()*crop.Dy() units in the
	// integer coordinate system used by the horizontal and vertical spans.
	fullAlpha := uint64(crop.Dx()) * uint64(crop.Dy()) * 65535
	for y, rows := range vertical {
		clear(sums)
		for sy := rows.start; sy <= rows.end; sy++ {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			if sy != lastRow {
				if packed != nil {
					input := packed[sy*stride : sy*stride+4*crop.Dx()]
					// Flat regions and repeated UI rows have identical
					// horizontal sums. Reuse them across source rows.
					if !bytes.Equal(input, lastPackedRow) {
						filterPackedRow(row, horizontal, input, straightAlpha)
						lastPackedRow = input
					}
				} else {
					for x, cols := range horizontal {
						var value previewSum
						for sx := cols.start; sx <= cols.end; sx++ {
							weight := cols.weight(sx, size.X)
							pixel := source.RGBA64At(crop.Min.X+sx, crop.Min.Y+sy)
							value.r += uint64(pixel.R) * weight
							value.g += uint64(pixel.G) * weight
							value.b += uint64(pixel.B) * weight
							value.a += uint64(pixel.A) * weight
						}
						row[x] = value
					}
				}
				lastRow = sy
			}
			weight := rows.weight(sy, size.Y)
			for x, value := range row {
				sums[x].r += value.r * weight
				sums[x].g += value.g * weight
				sums[x].b += value.b * weight
				sums[x].a += value.a * weight
			}
		}
		for x, value := range sums {
			index := y*dst.Stride + 4*x
			if value.a == 0 {
				continue
			}
			pixel := dst.Pix[index : index+4 : index+4]
			// Average in premultiplied form, then convert to straight alpha for PNG.
			pixel[0] = uint8((value.r*255 + value.a/2) / value.a)
			pixel[1] = uint8((value.g*255 + value.a/2) / value.a)
			pixel[2] = uint8((value.b*255 + value.a/2) / value.a)
			pixel[3] = uint8((value.a*255 + fullAlpha/2) / fullAlpha)
		}
	}
	return dst, nil
}
