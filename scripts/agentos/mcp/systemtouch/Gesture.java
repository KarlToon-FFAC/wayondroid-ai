package ai.agentos.systemtouch;

import android.view.MotionEvent;

import java.util.function.BooleanSupplier;

/** Turns two independent paths into one touchscreen gesture. */
final class Gesture {
    interface Clock {
        long now();
        void sleep(long millis);
    }

    interface Sink {
        void send(long downTime, int action, int count, float x0, float y0, float x1, float y1) throws Exception;
    }

    static final int MIN_DURATION = 100;
    static final int MAX_DURATION = 3_000;
    static final int MAX_COORDINATE = 65_535;
    private static final int SECOND_POINTER = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
    private static final int MOVE_INTERVAL_MS = 16;

    private final int[] points;
    private final int duration;

    Gesture(int[] points, int duration) {
        if (points.length != 8 || (points[0] == points[4] && points[1] == points[5])) {
            throw new IllegalArgumentException("two distinct touch starts are required");
        }
        for (int coordinate : points) {
            if (coordinate < 0 || coordinate > MAX_COORDINATE) throw new IllegalArgumentException("invalid coordinate");
        }
        if (duration < MIN_DURATION || duration > MAX_DURATION) throw new IllegalArgumentException("invalid duration");
        this.points = points;
        this.duration = duration;
    }

    void dispatch(Clock clock, BooleanSupplier canceled, Sink sink) throws Exception {
        checkCanceled(canceled);
        long downTime = clock.now();
        int active = 0;
        float progress = 0;
        try {
            send(sink, downTime, MotionEvent.ACTION_DOWN, 1, progress);
            active = 1;
            checkCanceled(canceled);
            send(sink, downTime, MotionEvent.ACTION_POINTER_DOWN | SECOND_POINTER, 2, progress);
            active = 2;

            long start = clock.now();
            long end = start + duration;
            while (progress < 1) {
                long now = clock.now();
                if (now < end) clock.sleep(Math.min(MOVE_INTERVAL_MS, end - now));
                checkCanceled(canceled);
                progress = Math.min(1, (float) (clock.now() - start) / duration);
                send(sink, downTime, MotionEvent.ACTION_MOVE, 2, progress);
            }

            checkCanceled(canceled);
            send(sink, downTime, MotionEvent.ACTION_POINTER_UP | SECOND_POINTER, 2, progress);
            active = 1;
            checkCanceled(canceled);
            send(sink, downTime, MotionEvent.ACTION_UP, 1, progress);
        } catch (Exception failure) {
            if (active != 0) {
                try {
                    send(sink, downTime, MotionEvent.ACTION_CANCEL, active, progress);
                } catch (Exception cancelFailure) {
                    failure.addSuppressed(cancelFailure);
                }
            }
            throw failure;
        }
    }

    private void send(Sink sink, long downTime, int action, int count, float progress) throws Exception {
        sink.send(downTime, action, count,
                interpolate(0, progress), interpolate(1, progress), interpolate(4, progress), interpolate(5, progress));
    }

    private float interpolate(int start, float progress) {
        return points[start] + (points[start + 2] - points[start]) * progress;
    }

    private static void checkCanceled(BooleanSupplier canceled) throws InterruptedException {
        if (canceled.getAsBoolean()) throw new InterruptedException("gesture canceled");
    }
}
