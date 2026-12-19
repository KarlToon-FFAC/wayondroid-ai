package ai.agentos.console;

import ai.agentos.console.RealtimeAudio.WireWake;

/** JVM checks for the observer / WIRE handoff. No microphone or network. */
public final class RealtimeWireWakeTest {
    public static void main(String[] args) {
        WireWake first = new WireWake();
        for (String path : new String[]{null, "rt.out", "rt.pcm", "rt.start", ".agentos-private-tmp"}) {
            check(!first.enqueue(WireWake.file(path)), "unrelated file queued work");
        }
        check(first.enqueue(WireWake.file("rt.caption")), "first delta must wake WIRE");
        for (int i = 0; i < 100; i++) {
            check(!first.enqueue(WireWake.file("rt.caption")), "duplicate wake during burst");
        }
        check(!first.enqueue(WireWake.file("rt.status")), "status should join pending wake");
        check(!first.enqueue(WireWake.CONTROL), "interrupt should join pending wake");
        check(first.drain() == (WireWake.CAPTION | WireWake.STATUS | WireWake.CONTROL),
                "caption burst dropped a status or control change");

        // The worker drains before opening the file. A rename during that
        // read must create fresh work, even when the path is unchanged.
        check(first.enqueue(WireWake.file("rt.caption")), "rename during read was lost");
        WireWake next = new WireWake();
        check(next.enqueue(WireWake.file("rt.status")), "a prior session blocked readiness");
        check(next.drain() == WireWake.STATUS, "caption leaked into next session");
        check(first.drain() == WireWake.CAPTION, "status leaked into prior session");
        check(first.drain() == 0, "duplicate work remained");
        System.out.println("PASS: realtime file filtering, coalescing, rearming and session isolation");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
