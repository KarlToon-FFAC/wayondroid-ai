package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"testing"
)

func TestPreviewSize(t *testing.T) {
	for _, tc := range []struct {
		source, want image.Point
	}{
		{image.Pt(576, 1280), image.Pt(432, 960)},
		{image.Pt(3200, 1440), image.Pt(960, 432)},
		{image.Pt(2000, 2000), image.Pt(774, 774)},
		{image.Pt(300, 1000), image.Pt(288, 960)},
		{image.Pt(1, 8192), image.Pt(1, 960)},
		{image.Pt(0, 1), image.Point{}},
	} {
		if got := previewSize(tc.source); got != tc.want {
			t.Errorf("previewSize(%v) = %v, want %v", tc.source, got, tc.want)
		}
	}
}

func TestPreviewPNGDownscale(t *testing.T) {
	source := screenshotTestUI(576, 1280)
	data := encodePreviewFixture(t, source)
	crop := image.Rect(36, 50, 550, 1250)
	for _, area := range []image.Rectangle{source.Bounds(), crop} {
		encoded, gotCrop, size, capture, err := previewPNG(context.Background(), data, area, false)
		if err != nil {
			t.Fatal(err)
		}
		if gotCrop != area || size != previewSize(area.Size()) || capture != source.Bounds().Size() {
			t.Fatalf("unexpected preview geometry: %v %v %v", gotCrop, size, capture)
		}
		decoded, err := png.Decode(bytes.NewReader(encoded))
		if err != nil || decoded.Bounds().Size() != size {
			t.Fatalf("unexpected PNG for %v: %v", size, err)
		}
	}
}

func TestPreviewPNGNative(t *testing.T) {
	source := image.NewNRGBA64(image.Rect(0, 0, 8, 10))
	for y := 0; y < 10; y++ {
		for x := 0; x < 8; x++ {
			source.SetNRGBA64(x, y, color.NRGBA64{R: uint16(x * 101), G: uint16(y * 1001), B: 0x9023, A: 0x4512})
		}
	}
	data := encodePreviewFixture(t, source)
	for _, native := range []bool{false, true} {
		full, bounds, size, capture, err := previewPNG(context.Background(), data, image.Rectangle{}, native)
		if err != nil || !bytes.Equal(full, data) || bounds != source.Bounds() || size != source.Bounds().Size() || capture != size {
			t.Fatalf("full %t preview did not preserve PNG and geometry: %v %v %v %v", native, bounds, size, capture, err)
		}
		crop := image.Rect(2, 3, 7, 9)
		cropped, bounds, size, capture, err := previewPNG(context.Background(), data, crop, native)
		if err != nil || bounds != crop || size != crop.Size() || capture != source.Bounds().Size() {
			t.Fatalf("crop %t geometry: %v %v %v %v", native, bounds, size, capture, err)
		}
		img, err := png.Decode(bytes.NewReader(cropped))
		if err != nil {
			t.Fatal(err)
		}
		if img.Bounds().Size() != size {
			t.Fatalf("crop bounds = %v, want size %v", img.Bounds(), size)
		}
		for y := 0; y < size.Y; y++ {
			for x := 0; x < size.X; x++ {
				if got, want := img.At(x, y), source.At(x+crop.Min.X, y+crop.Min.Y); got != want {
					t.Fatalf("crop pixel (%d, %d) = %v, want %v", x, y, got, want)
				}
			}
		}
	}
}

func TestPreviewPNGRejectsInvalidInput(t *testing.T) {
	data := encodePreviewFixture(t, image.NewRGBA(image.Rect(0, 0, 8, 10)))
	for _, crop := range []image.Rectangle{
		image.Rect(-1, 0, 2, 2),
		image.Rect(0, 0, 9, 10),
		image.Rect(4, 5, 4, 7),
		{Min: image.Pt(4, 5), Max: image.Pt(2, 3)},
	} {
		if _, _, _, _, err := previewPNG(context.Background(), data, crop, false); err == nil {
			t.Errorf("accepted invalid crop %v", crop)
		}
	}
	for _, invalid := range [][]byte{nil, []byte("not a PNG"), data[:len(data)-12], append(bytes.Clone(data), 0)} {
		if _, _, _, _, err := previewPNG(context.Background(), invalid, image.Rectangle{}, true); err == nil {
			t.Error("accepted invalid or truncated PNG")
		}
	}
	for _, size := range []image.Point{image.Pt(captureMaxEdge+1, 1), image.Pt(8192, 4096)} {
		oversize := bytes.Clone(data)
		binary.BigEndian.PutUint32(oversize[16:20], uint32(size.X))
		binary.BigEndian.PutUint32(oversize[20:24], uint32(size.Y))
		binary.BigEndian.PutUint32(oversize[29:33], crc32.ChecksumIEEE(oversize[12:29]))
		if _, _, _, _, err := previewPNG(context.Background(), oversize, image.Rectangle{}, true); err == nil {
			t.Errorf("accepted oversize dimensions %v", size)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, _, _, _, err := previewPNG(ctx, data, image.Rectangle{}, false); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled preview error = %v", err)
	}
}

func TestScalePreviewAreaAndAlpha(t *testing.T) {
	source := image.NewNRGBA(image.Rect(0, 0, 5, 1))
	source.SetNRGBA(0, 0, color.NRGBA{G: 255, A: 255})
	source.SetNRGBA(1, 0, color.NRGBA{R: 255, A: 255})
	source.SetNRGBA(2, 0, color.NRGBA{B: 255, A: 255})
	source.SetNRGBA(3, 0, color.NRGBA{G: 255})
	source.SetNRGBA(4, 0, color.NRGBA{G: 255, A: 255})
	preview, err := scalePreview(context.Background(), source, image.Rect(1, 0, 4, 1), image.Pt(2, 1))
	if err != nil {
		t.Fatal(err)
	}
	for x, want := range []color.NRGBA{{R: 170, B: 85, A: 255}, {B: 255, A: 85}} {
		if got := preview.NRGBAAt(x, 0); got != want {
			t.Fatalf("filtered pixel %d = %v, want %v", x, got, want)
		}
	}
}

func TestScalePreviewTwoAxes(t *testing.T) {
	source := image.NewGray(image.Rect(0, 0, 3, 3))
	source.SetGray(1, 1, color.Gray{Y: 255})
	preview, err := scalePreview(context.Background(), source, source.Bounds(), image.Pt(2, 2))
	if err != nil {
		t.Fatal(err)
	}
	for y := 0; y < 2; y++ {
		for x := 0; x < 2; x++ {
			want := color.NRGBA{R: 28, G: 28, B: 28, A: 255}
			if got := preview.NRGBAAt(x, y); got != want {
				t.Fatalf("filtered pixel (%d, %d) = %v, want %v", x, y, got, want)
			}
		}
	}
}

func TestScalePreviewPackedMatchesGeneric(t *testing.T) {
	bounds := image.Rect(10, 20, 35, 43)
	rgba := image.NewRGBA(bounds)
	nrgba := image.NewNRGBA(bounds)
	alpha := []uint8{0, 1, 57, 129, 255}
	for y := bounds.Min.Y; y < bounds.Max.Y; y++ {
		for x := bounds.Min.X; x < bounds.Max.X; x++ {
			row := y / 2
			pixel := color.NRGBA{
				R: uint8(x*7 + row), G: uint8(row * 19), B: uint8(x * 31),
				A: alpha[(x+row)%len(alpha)],
			}
			rgba.Set(x, y, pixel)
			nrgba.SetNRGBA(x, y, pixel)
		}
	}
	ctx := context.Background()
	crop, size := image.Rect(11, 23, 32, 41), image.Pt(7, 8)
	for _, source := range []image.RGBA64Image{rgba, nrgba} {
		generic := struct{ image.RGBA64Image }{source}
		want, err := scalePreview(ctx, generic, crop, size)
		if err != nil {
			t.Fatal(err)
		}
		got, err := scalePreview(ctx, source, crop, size)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(got.Pix, want.Pix) {
			t.Errorf("%T packed filter changed preview pixels", source)
		}
	}
}

func TestReadablePreviewSharpening(t *testing.T) {
	for _, alpha := range []uint8{255, 254} {
		source := image.NewNRGBA(image.Rect(0, 0, 3, 3))
		draw.Draw(source, source.Bounds(), image.NewUniform(color.NRGBA{100, 100, 100, 255}), image.Point{}, draw.Src)
		source.SetNRGBA(2, 1, color.NRGBA{100, 100, 100, alpha})
		center := color.NRGBA{130, 102, 60, 255}
		source.SetNRGBA(1, 1, center)
		got, err := readablePreview(context.Background(), source, source.Bounds(), source.Bounds().Size())
		if err != nil {
			t.Fatal(err)
		}
		want := center
		if alpha == 255 {
			want = color.NRGBA{160, 102, 25, 255}
		}
		if pixel := got.NRGBAAt(1, 1); pixel != want {
			t.Errorf("center with neighbor alpha %d = %v, want %v", alpha, pixel, want)
		}
	}
}

func TestEncodePreviewExactPalette(t *testing.T) {
	source := image.NewNRGBA(image.Rect(10, 20, 138, 148))
	colors := []color.NRGBA{
		{R: 53, G: 28, B: 233, A: 0},
		{R: 245, G: 162, B: 110, A: 1},
		{R: 233, G: 98, B: 53, A: 127},
		{R: 114, G: 185, B: 227, A: 255},
	}
	for y := source.Rect.Min.Y; y < source.Rect.Max.Y; y++ {
		for x := source.Rect.Min.X; x < source.Rect.Max.X; x++ {
			source.SetNRGBA(x, y, colors[(x+y)%len(colors)])
		}
	}
	ctx := context.Background()
	result, err := encodePreview(ctx, source)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := png.Decode(bytes.NewReader(result))
	if err != nil {
		t.Fatal(err)
	}
	palette, ok := decoded.(*image.Paletted)
	if !ok {
		t.Fatalf("compact indexed encoding produced %T", decoded)
	}
	for y := 0; y < source.Rect.Dy(); y++ {
		for x := 0; x < source.Rect.Dx(); x++ {
			want := source.NRGBAAt(x+source.Rect.Min.X, y+source.Rect.Min.Y)
			got := color.NRGBAModel.Convert(palette.At(x, y)).(color.NRGBA)
			if got != want {
				t.Fatalf("decoded pixel (%d, %d) = %v, want %v", x, y, got, want)
			}
		}
	}
}

func TestEncodePreviewSkipsLargerAndInexactPalettes(t *testing.T) {
	ctx := context.Background()
	small := image.NewNRGBA(image.Rect(0, 0, 1, 1))
	small.SetNRGBA(0, 0, color.NRGBA{R: 0xae, G: 0xc4, B: 0x50, A: 0xff})
	encoded, err := encodePreview(ctx, small)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := png.Decode(bytes.NewReader(encoded))
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := decoded.(*image.Paletted); ok {
		t.Fatal("indexed encoding added bytes to a single-pixel image")
	}
	gradient := image.NewRGBA(image.Rect(0, 0, 257, 1))
	for x := 0; x < 257; x++ {
		gradient.SetRGBA(x, 0, color.RGBA{R: uint8(x), G: uint8(x >> 8), A: 255})
	}
	if palette, err := exactPreviewPalette(ctx, gradient); palette != nil || err != nil {
		t.Fatalf("accepted more than 256 exact colors: %v %v", palette, err)
	}
}

func BenchmarkPreviewEncoding(b *testing.B) {
	for _, fixture := range []string{"text", "thumbnail", "flat-text"} {
		size := image.Pt(1440, 3200)
		if fixture == "flat-text" {
			size = image.Pt(920, 2048)
		}
		img := screenshotTestUI(size.X, size.Y)
		switch fixture {
		case "thumbnail":
			addPreviewThumbnail(img)
		case "flat-text":
			draw.Draw(img, image.Rect(0, 0, size.X, 24*(size.X/144)), image.NewUniform(color.RGBA{80, 95, 180, 255}), image.Point{}, draw.Src)
		}
		ctx := context.Background()
		source, err := scalePreview(ctx, img, img.Bounds(), previewSize(img.Bounds().Size()))
		if err != nil {
			b.Fatal(err)
		}
		b.Run(fixture, func(b *testing.B) {
			for _, mode := range []struct {
				name   string
				encode func() ([]byte, error)
			}{
				{"BestSpeed", func() ([]byte, error) { return encodePreviewLevel(ctx, source, png.BestSpeed) }},
				{"DefaultCompression", func() ([]byte, error) { return encodePreviewLevel(ctx, source, png.DefaultCompression) }},
				{"BestCompression", func() ([]byte, error) { return encodePreviewLevel(ctx, source, png.BestCompression) }},
				{"selected", func() ([]byte, error) { return encodePreview(ctx, source) }},
			} {
				b.Run(mode.name, func(b *testing.B) {
					var encoded []byte
					var err error
					b.ReportAllocs()
					b.ResetTimer()
					for i := 0; i < b.N; i++ {
						encoded, err = mode.encode()
						if err != nil {
							b.Fatal(err)
						}
					}
					b.StopTimer()
					b.ReportMetric(float64(len(encoded)), "output-B")
				})
			}
		})
	}
}

func BenchmarkPreviewPNG(b *testing.B) {
	for _, size := range []image.Point{image.Pt(576, 1280), image.Pt(1440, 3200)} {
		b.Run(fmt.Sprintf("%dx%d", size.X, size.Y), func(b *testing.B) {
			for _, textured := range []bool{false, true} {
				img := screenshotTestUI(size.X, size.Y)
				if textured {
					addPreviewThumbnail(img)
				}
				data := encodePreviewFixture(b, img)
				b.Run(fmt.Sprintf("thumbnail=%t", textured), func(b *testing.B) {
					var encoded []byte
					var result image.Point
					var err error
					b.ReportAllocs()
					b.ResetTimer()
					for i := 0; i < b.N; i++ {
						encoded, _, result, _, err = previewPNG(context.Background(), data, image.Rectangle{}, false)
						if err != nil {
							b.Fatal(err)
						}
					}
					b.StopTimer()
					b.ReportMetric(float64(len(data)), "input-B")
					b.ReportMetric(float64(len(encoded)), "output-B")
					b.ReportMetric(float64(result.X*result.Y), "output-px")
				})
			}
		})
	}
}

func BenchmarkPreviewRoutes(b *testing.B) {
	for _, size := range []image.Point{image.Pt(576, 1280), image.Pt(1440, 3200)} {
		b.Run(fmt.Sprintf("%dx%d", size.X, size.Y), func(b *testing.B) {
			for _, thumbnail := range []bool{false, true} {
				b.Run(fmt.Sprintf("thumbnail=%t", thumbnail), func(b *testing.B) {
					source := screenshotTestUI(size.X, size.Y)
					if thumbnail {
						addPreviewThumbnail(source)
					}
					crop := source.Bounds()
					view := previewSize(size)
					data := encodePreviewFixture(b, source)
					ctx := context.Background()
					b.Run("raw", func(b *testing.B) {
						b.ReportAllocs()
						for i := 0; i < b.N; i++ {
							img, err := readablePreview(ctx, source, crop, view)
							if err != nil {
								b.Fatal(err)
							}
							out, err := encodePreview(ctx, img)
							if err != nil {
								b.Fatal(err)
							}
							b.ReportMetric(float64(len(out)), "output-B")
						}
					})
					b.Run("png", func(b *testing.B) {
						b.ReportAllocs()
						for i := 0; i < b.N; i++ {
							out, _, _, _, err := previewPNG(ctx, data, image.Rectangle{}, false)
							if err != nil {
								b.Fatal(err)
							}
							b.ReportMetric(float64(len(out)), "output-B")
						}
					})
					b.Run("original", func(b *testing.B) {
						b.ReportAllocs()
						for i := 0; i < b.N; i++ {
							out, _, _, _, err := previewPNG(ctx, data, image.Rectangle{}, true)
							if err != nil {
								b.Fatal(err)
							}
							b.ReportMetric(float64(len(out)), "output-B")
						}
					})
				})
			}
		})
	}
}

func addPreviewThumbnail(img *image.RGBA) {
	unit := img.Bounds().Dx() / 144
	width, height := 134*unit, 80*unit
	for y := 0; y < height; y++ {
		for x := 0; x < width; x++ {
			noise := uint32(y*width+x+1) * 0x45d9f3b
			noise ^= noise >> 16
			noise *= 0x45d9f3b
			speckle := int((noise >> 16) & 31)
			img.SetRGBA(5*unit+x, 25*unit+y, color.RGBA{
				R: uint8(32 + 160*x/width + speckle),
				G: uint8(54 + 160*y/height + speckle),
				B: uint8(140 + speckle),
				A: 255,
			})
		}
	}
}

func encodePreviewFixture(t testing.TB, source image.Image) []byte {
	t.Helper()
	var data bytes.Buffer
	encoder := png.Encoder{CompressionLevel: png.BestSpeed}
	if err := encoder.Encode(&data, source); err != nil {
		t.Fatal(err)
	}
	return data.Bytes()
}

func screenshotTestUI(width, height int) *image.RGBA {
	img := image.NewRGBA(image.Rect(0, 0, width, height))
	fill := func(box image.Rectangle, c color.RGBA) {
		draw.Draw(img, box, image.NewUniform(c), image.Point{}, draw.Src)
	}
	fill(img.Bounds(), color.RGBA{245, 247, 253, 255})
	unit := width / 144
	glyphs := [][7]uint8{
		{14, 17, 17, 31, 17, 17, 17}, // A
		{17, 25, 25, 21, 19, 19, 17}, // N
		{30, 17, 17, 17, 17, 17, 30}, // D
		{30, 17, 17, 30, 20, 18, 17}, // R
		{14, 17, 17, 17, 17, 17, 14}, // O
		{14, 4, 4, 4, 4, 4, 14},      // I
		{30, 17, 17, 17, 17, 17, 30}, // D
	}
	for y := 25 * unit; y < height-20*unit; y += 19 * unit {
		fill(image.Rect(5*unit, y, width-5*unit, y+16*unit), color.RGBA{255, 255, 255, 255})
		for _, offset := range []int{12, 59, 101} {
			for i, glyph := range glyphs {
				for dy, line := range glyph {
					for dx := 0; dx < 5; dx++ {
						if line&(1<<(4-dx)) != 0 {
							x0, y0 := (offset+6*i+dx)*unit, y+(4+dy)*unit
							fill(image.Rect(x0, y0, x0+unit, y0+unit), color.RGBA{32, 43, 67, 255})
						}
					}
				}
			}
		}
	}
	for y := 2 * unit; y < 20*unit; y++ {
		for x := 5 * unit; x < width-5*unit; x++ {
			img.SetRGBA(x, y, color.RGBA{uint8(x * 200 / width), uint8((y * 9 / unit) + 32), 174, 255})
		}
	}
	return img
}
