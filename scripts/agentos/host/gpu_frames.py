"""Measure unique presentations on the foreground Wayondroid GPU layer.

    python gpu_frames.py -t 1 --seconds 5
    python gpu_frames.py --self-test

Keep the embedded display visible and scroll manually during the sample.
Only reads SurfaceFlinger. Never clears stats or generates input. Frame gaps
include deliberate idle time and cannot by themselves identify a GPU stall.
"""
import argparse
import json
import math
import re
import subprocess
import sys
import time

SECOND = 1_000_000_000
PENDING = (1 << 63) - 1


def select_layer(output, requested=None):
    names = {s.strip() for s in output.splitlines()
             if re.fullmatch(r"wayondroid-gpu(?:#\d+)?", s.strip())}
    if requested is not None:
        if requested not in names:
            raise ValueError("Requested GPU layer is not visible")
        return requested
    if not names:
        raise ValueError("No wayondroid-gpu layer. Keep the GPU display in the foreground.")
    if len(names) != 1:
        raise ValueError("Select one with --layer from " + ", ".join(sorted(names)))
    return names.pop()


def presentations(output):
    # The first line is the display period, not the app's frame time.
    lines = output.strip().splitlines()
    if len(lines) < 2 or not lines[0].strip().isdigit():
        raise ValueError("No SurfaceFlinger latency history for this layer")
    stamps = set()
    for line in lines[1:]:
        cols = line.split()
        if not cols:
            continue
        if len(cols) != 3:
            raise ValueError("Unexpected SurfaceFlinger latency row")
        actual = int(cols[1])
        if 0 < actual < PENDING:
            stamps.add(actual)
    return stamps


def summarize(stamps, elapsed_ns):
    times = sorted(set(stamps))
    gaps = sorted(b - a for a, b in zip(times, times[1:]))

    def percentile(p):
        if gaps:
            return round(gaps[math.ceil(len(gaps) * p) - 1] / 1_000_000, 2)
        return None

    # Half-open rolling window. Two presents exactly 1 s apart cannot
    # both count towards the same second.
    left = peak = 0
    for right, stamp in enumerate(times):
        while stamp - times[left] >= SECOND:
            left += 1
        peak = max(peak, right - left + 1)
    return {
        "elapsed_s": round(elapsed_ns / SECOND, 3),
        "presented_frames": len(times),
        "fps": round(len(times) * SECOND / elapsed_ns, 2),
        "peak_frames_in_1s": peak if elapsed_ns >= SECOND else None,
        "p50_ms": percentile(0.5),
        "p95_ms": percentile(0.95),
        "max_gap_ms": percentile(1),
        "gaps_over_25ms": sum(g > 25_000_000 for g in gaps),
        "gaps_over_50ms": sum(g > 50_000_000 for g in gaps),
        "gaps_over_100ms": sum(g > 100_000_000 for g in gaps),
    }


def measure(dump, seconds, requested=None):
    layer = select_layer(dump("--list"), requested)

    def sample():
        before = time.monotonic_ns()
        raw = dump("--latency", layer)
        # Estimate the snapshot instant without mixing host and device clocks.
        return (before + time.monotonic_ns()) // 2, presentations(raw)

    print(f"Sampling {layer} for {seconds:g} s. Keep it in motion.", file=sys.stderr, flush=True)
    start, history = sample()
    deadline = start + round(seconds * SECOND)
    last = max(history, default=0)
    seen = set()
    while True:
        # SurfaceFlinger exposes a short ring. Poll before it can roll over.
        time.sleep(max(0, min(0.25, (deadline - time.monotonic_ns()) / SECOND)))
        now, current = sample()
        if last and last not in current:
            raise ValueError("Frame history lost or reset. Retry with a faster ADB connection.")
        seen.update(t for t in current if t > last)
        last = max(current, default=last)
        if now >= deadline:
            break
    select_layer(dump("--list"), layer)
    return {"layer": layer, **summarize(seen, now - start)}


def self_test():
    import unittest
    from unittest.mock import patch

    class Frames(unittest.TestCase):
        def test_layer(self):
            names = "SurfaceView\nwayondroid-gpu#123\n"
            self.assertEqual(select_layer(names), "wayondroid-gpu#123")
            self.assertRaises(ValueError, select_layer, names + "wayondroid-gpu#2")
            self.assertRaises(ValueError, select_layer, names, "wayondroid-gpu#2")

        def test_pending_invalid_and_duplicate(self):
            raw = f"16666666\r\n1 3 2\n2 3 1\n1 0 1\n1 -1 1\n1 {PENDING} 1\n"
            self.assertEqual(presentations(raw), {3})
            self.assertRaises(ValueError, presentations, "16666666\n")

        def test_peak_and_gaps(self):
            frames = [i * SECOND // 60 for i in range(120)]
            stats = summarize(frames + frames, 3 * SECOND)
            self.assertEqual(stats["peak_frames_in_1s"], 60)
            self.assertEqual(stats["fps"], 40)
            self.assertEqual(stats["p95_ms"], 16.67)
            stats = summarize([0, 50_000_000, 151_000_000], SECOND)
            self.assertEqual(stats["gaps_over_50ms"], 1)
            self.assertEqual(stats["max_gap_ms"], 101)
            self.assertIsNone(summarize([], SECOND)["p50_ms"])

        def test_baseline_overlap_and_overflow(self):
            layer = "wayondroid-gpu#42"
            first = "16666666\n1 2 3\n"
            second = first + "4 5 6\n"
            for history, expected in [(second, 1), (first, 0), ("16666666\n4 5 6\n", None)]:
                replies = iter([layer, first, history, history, layer])
                with patch.object(time, "sleep"), patch.object(
                        time, "monotonic_ns", side_effect=[0, 0, 0, 1, 1, 1, SECOND, SECOND]):
                    if expected is None:
                        self.assertRaises(ValueError, measure, lambda *args: next(replies), 1)
                    else:
                        result = measure(lambda *args: next(replies), 1)
                        self.assertEqual(result["presented_frames"], expected)

    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Frames)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("-t", "--transport-id", type=int)
    parser.add_argument("--seconds", type=float, default=5)
    parser.add_argument("--layer", help="Exact wayondroid-gpu#NN layer if several exist")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if not args.transport_id or args.transport_id < 0 or not 1 <= args.seconds <= 3600:
        parser.error("Supply -t TRANSPORT_ID and a duration from 1 to 3600 seconds")

    def dump(*options):
        cmd = [args.adb, "-t", str(args.transport_id), "shell", "dumpsys", "SurfaceFlinger"]
        return subprocess.check_output(cmd + list(options), timeout=8).decode(errors="replace")

    try:
        print(json.dumps(measure(dump, args.seconds, args.layer)))
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"GPU measurement failed: {error}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
