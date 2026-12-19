package ai.agentos.console;

/** Standalone JVM coverage of playback offsets and the legacy quiet-gap fallback. */
public final class RealtimePlaybackBoundaryTest {
    private static final int BYTES_PER_MILLISECOND = 48;
    private static final int FRAME = 20 * BYTES_PER_MILLISECOND;

    public static void main(String[] args) {
        resumesAtFirstUnplayedSampleAfterPartialWrite();
        leavesFirstAudioAfterQuietGapUnread();
        waitsForAnExactEndWithoutHoldingIndefinitely();
        releasesAfterTransportGoesIdle();
        System.out.println("PASS: realtime playback cursor and interruption fallback");
    }

    private static void resumesAtFirstUnplayedSampleAfterPartialWrite() {
        long trackOffset = 4 * FRAME;
        long transferred = FRAME + FRAME / 2;
        long writtenFrames = transferred / 2;
        long queuedThrough = trackOffset + transferred;
        check(RealtimePlaybackBoundary.firstUnplayedByte(queuedThrough, writtenFrames, 0) == trackOffset,
                "pending frames must remain eligible for replay");
        check(RealtimePlaybackBoundary.firstUnplayedByte(queuedThrough, writtenFrames, FRAME / 2)
                == trackOffset + FRAME, "flushing must preserve unplayed samples after a partial write");
        check(RealtimePlaybackBoundary.firstUnplayedByte(queuedThrough, writtenFrames, writtenFrames + 1)
                == queuedThrough, "a running playback head must not skip unwritten bytes");
    }

    private static void leavesFirstAudioAfterQuietGapUnread() {
        RealtimePlaybackBoundary boundary = new RealtimePlaybackBoundary(BYTES_PER_MILLISECOND);
        boundary.begin(100);
        boundary.confirm(100, false);
        check(!boundary.examine(100, FRAME, true), "old speech must be skipped");
        for (int frame = 0; frame < 8; frame++) {
            check(!boundary.examine(120, FRAME, false), "quiet period ended early");
        }
        check(boundary.examine(120, FRAME / 4, true), "first short audio after the quiet period was consumed");
    }

    private static void waitsForAnExactEndWithoutHoldingIndefinitely() {
        RealtimePlaybackBoundary boundary = new RealtimePlaybackBoundary(BYTES_PER_MILLISECOND);
        boundary.begin(100);
        boundary.confirm(200, true);
        check(!boundary.canScan(2_199), "scanned during the exact boundary window");
        check(boundary.canScan(2_200), "missing speech end blocked fallback");
        check(!boundary.examine(3_099, FRAME, true), "bounded hold expired early");
        check(boundary.examine(3_100, FRAME, true), "continuous audio held playback indefinitely");
    }

    private static void releasesAfterTransportGoesIdle() {
        RealtimePlaybackBoundary boundary = new RealtimePlaybackBoundary(BYTES_PER_MILLISECOND);
        boundary.begin(100);
        check(!boundary.idle(419), "unconfirmed old speech was released early");
        check(boundary.idle(420), "fallback should release without another PCM write");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
