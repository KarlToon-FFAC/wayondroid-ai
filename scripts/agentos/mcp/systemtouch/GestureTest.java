package ai.agentos.systemtouch;

import android.view.MotionEvent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class GestureTest {
    private static final int SECOND_POINTER = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
    private static final int[] PATHS = {65, 0, 105, 200, 135, 100, 75, 50};

    public static void main(String[] args) throws Exception {
        preservesBothPathsAndPointerTransitions();
        cancelsBeforeAnyTouch();
        cancelsBothPointersDuringDrag();
        cancelsFirstPointerIfSecondDownFails();
        System.out.println("PASS: two-finger touchscreen order, interpolation and cancellation");
    }

    private static void preservesBothPathsAndPointerTransitions() throws Exception {
        FakeClock clock = new FakeClock();
        List<Event> events = new ArrayList<>();
        new Gesture(PATHS, 100).dispatch(clock, () -> false,
                (time, action, count, x0, y0, x1, y1) -> events.add(new Event(time, action, count, x0, y0, x1, y1)));
        Event down = events.get(0);
        check(down.action == MotionEvent.ACTION_DOWN && down.count == 1 && down.x0 == 65 && down.y0 == 0,
                "invalid first touch");
        Event secondDown = events.get(1);
        check(secondDown.action == (MotionEvent.ACTION_POINTER_DOWN | SECOND_POINTER) && secondDown.count == 2
                && secondDown.x1 == 135 && secondDown.y1 == 100, "invalid second touch");
        Event move = events.get(2);
        check(move.action == MotionEvent.ACTION_MOVE && move.count == 2
                && move.x0 > 65 && move.y0 > 0 && move.x1 < 135 && move.y1 < 100,
                "interpolated touch paths did not move independently");
        Event lastMove = events.get(events.size() - 3);
        check(lastMove.x0 == 105 && lastMove.y0 == 200 && lastMove.x1 == 75 && lastMove.y1 == 50,
                "move missed target endpoints");
        Event secondUp = events.get(events.size() - 2);
        check(secondUp.action == (MotionEvent.ACTION_POINTER_UP | SECOND_POINTER) && secondUp.count == 2,
                "invalid second release");
        Event up = events.get(events.size() - 1);
        check(up.action == MotionEvent.ACTION_UP && up.count == 1 && up.x0 == 105 && up.y0 == 200,
                "invalid final release");
        for (Event event : events) check(event.downTime == 1234, "touch stream has inconsistent down times");
        check(clock.now() == 1334, "gesture missed requested duration");
    }

    private static void cancelsBeforeAnyTouch() throws Exception {
        try {
            new Gesture(PATHS, 100).dispatch(new FakeClock(), () -> true,
                    (time, action, count, x0, y0, x1, y1) -> { throw new AssertionError("injected after cancellation"); });
            throw new AssertionError("expected an interruption");
        } catch (InterruptedException expected) { }
    }

    private static void cancelsBothPointersDuringDrag() throws Exception {
        FakeClock clock = new FakeClock();
        List<Event> events = new ArrayList<>();
        try {
            new Gesture(PATHS, 100).dispatch(clock, () -> clock.now() >= 1260,
                    (time, action, count, x0, y0, x1, y1) -> events.add(new Event(time, action, count, x0, y0, x1, y1)));
            throw new AssertionError("expected an interruption");
        } catch (InterruptedException expected) { }
        Event last = events.get(events.size() - 1);
        check(events.size() == 4 && last.action == MotionEvent.ACTION_CANCEL && last.count == 2,
                "canceled drag did not release both touches");
    }

    private static void cancelsFirstPointerIfSecondDownFails() throws Exception {
        List<Event> events = new ArrayList<>();
        try {
            new Gesture(PATHS, 100).dispatch(new FakeClock(), () -> false,
                    (time, action, count, x0, y0, x1, y1) -> {
                        if (action == (MotionEvent.ACTION_POINTER_DOWN | SECOND_POINTER)) throw new IOException("rejected");
                        events.add(new Event(time, action, count, x0, y0, x1, y1));
                    });
            throw new AssertionError("expected rejection");
        } catch (IOException expected) { }
        check(events.size() == 2 && events.get(1).action == MotionEvent.ACTION_CANCEL && events.get(1).count == 1,
                "rejected second touch left the first touch active");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FakeClock implements Gesture.Clock {
        private long time = 1234;
        @Override public long now() { return time; }
        @Override public void sleep(long millis) { time += millis; }
    }

    private static final class Event {
        final long downTime;
        final int action, count;
        final float x0, y0, x1, y1;

        Event(long downTime, int action, int count, float x0, float y0, float x1, float y1) {
            this.downTime = downTime;
            this.action = action;
            this.count = count;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
        }
    }
}
