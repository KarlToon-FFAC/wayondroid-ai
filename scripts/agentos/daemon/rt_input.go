package main

import (
	"context"
	"encoding/binary"
	"io"
	"os"
	"time"
)

// Keep the RTP clock at 8 kHz. Small scheduling slips can be recovered
// without a packet burst. Long stalls are handled in the PCM queue instead.
func nextAudioDeadline(previous, now time.Time) time.Time {
	next := previous.Add(audioFrameDuration)
	if earliest := now.Add(audioFrameDuration / 2); next.Before(earliest) {
		return earliest
	}
	return next
}

// livePCM tails the app's open 16 kHz mono recording. A regular file EOF is
// temporary. pos counts only bytes actually consumed, including any overlap
// removed while catching up. Never seek to the end to drop a pending word.
type livePCM struct {
	file                 *os.File
	pos                  int64
	partial, quietFrames int
	credit, unmatched    int
	block                [50 * inputBytesPerFrame]byte
}

func (in *livePCM) readFrame(ctx context.Context, dst []byte) (int, error) {
	n, err := in.file.ReadAt(in.block[:], in.pos)
	if err != nil && err != io.EOF {
		return 0, err
	}
	queued := int64(n)
	if n == len(in.block) {
		if info, err := in.file.Stat(); err == nil {
			queued = info.Size() - in.pos
		}
	}
	if n < inputBytesPerFrame {
		// Allow a split write to finish. Flush a final short frame on the
		// next tick, e.g. when the user releases push-to-talk.
		if n == 0 || n != in.partial {
			in.partial = n
			recordRTBacklog(ctx, 0)
			return 0, nil
		}
		n &^= 1
	}
	in.partial = 0
	used := min(n, inputBytesPerFrame)
	copy(dst, in.block[:used])
	if used == inputBytesPerFrame && !activePCMFrame(dst) {
		in.quietFrames++
		// Retain the actual end-of-speech pause and 120 ms of pre-roll.
		// Only skip verified consecutive quiet frames already on disk.
		if in.quietFrames >= 20 {
			used += quietBytesToSkip(in.block[used:n])
		}
	} else {
		in.quietFrames = 0
		if n >= 10*inputBytesPerFrame {
			// Save enough credit for a low voice (up to 12 ms per
			// period), but shorten at most 6 ms per frame on average.
			in.credit = min(192, in.credit+96)
			shift := overlapSpeech(dst, in.block[:n], in.credit)
			if shift == 0 {
				in.unmatched++
				if in.unmatched >= 4 && in.credit >= 16 {
					shift = compressUnmatched(dst, in.block[:n])
				}
			} else {
				in.unmatched = 0
			}
			used += shift * 2
			in.credit -= shift
		}
	}
	if n < 10*inputBytesPerFrame || in.quietFrames > 0 {
		in.credit, in.unmatched = 0, 0
	}
	in.pos += int64(used)
	recordRTBacklog(ctx, max(0, queued-int64(used))/32)
	return min(n, inputBytesPerFrame), nil
}

func quietBytesToSkip(pcm []byte) int {
	n := 0
	for n+inputBytesPerFrame <= len(pcm) && !activePCMFrame(pcm[n:n+inputBytesPerFrame]) {
		n += inputBytesPerFrame
	}
	return max(0, n-6*inputBytesPerFrame)
}

// Remove a repeated interval from a backed-up voiced frame without changing pitch.
// Look for a repeated waveform in the middle of the frame. Cross-fade one
// period only when both windows are similar in shape and energy.
func overlapSpeech(dst, src []byte, limit int) int {
	const start, window, maxShift = 64, 192, 192
	if limit < 32 || len(src) < inputBytesPerFrame+maxShift*2 {
		return 0
	}
	var samples [window + maxShift]int32
	for i := range samples {
		samples[i] = int32(int16(binary.LittleEndian.Uint16(src[(start+i)*2:])))
	}
	var energy int64
	for _, v := range samples[:window] {
		energy += int64(v) * int64(v)
	}
	if energy == 0 {
		return 0
	}
	best, shift := 0.80, 0
	for d := min(maxShift, limit); d >= 32; d-- {
		var dot, other int64
		for i, a := range samples[:window] {
			b := int64(samples[i+d])
			dot += int64(a) * b
			other += b * b
		}
		score := float64(2*dot) / float64(energy+other)
		if score > best {
			best, shift = score, d
		}
	}
	if shift == 0 {
		return 0
	}
	for i, a := range samples[:window] {
		v := (a*int32(window-i) + samples[i+shift]*int32(i)) / window
		binary.LittleEndian.PutUint16(dst[(start+i)*2:], uint16(v))
	}
	copy(dst[(start+window)*2:], src[(start+window+shift)*2:])
	return shift
}

// Persistent nonperiodic noise can prevent both quiet and pitch matches.
// Only in that case, consume 21 samples per 20 (5% temporary speedup).
// Interpolate across the entire frame instead of dropping a consonant.
func compressUnmatched(dst, src []byte) int {
	for i := 0; i < inputSamplesPerFrame; i++ {
		offset, fraction := (i+i/20)*2, int32(i%20)
		a := int32(int16(binary.LittleEndian.Uint16(src[offset:])))
		b := int32(int16(binary.LittleEndian.Uint16(src[offset+2:])))
		binary.LittleEndian.PutUint16(dst[2*i:], uint16((a*(20-fraction)+b*fraction)/20))
	}
	return inputSamplesPerFrame / 20
}
