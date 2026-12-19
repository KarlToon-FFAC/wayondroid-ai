package ai.agentos.console;

/** Locates a playback restart when the daemon cannot supply a speech-end offset. */
final class RealtimePlaybackBoundary {
    private static final long CONFIRMED_QUIET_MS = 160;
    private static final long UNCONFIRMED_QUIET_MS = 320;
    private static final long WAIT_FOR_END_MS = 2_000;
    private static final long MAX_HOLD_MS = 3_000;

    private final int bytesPerMs;
    private long startedAt;
    private long lastAudioAt;
    private long quietBytes;
    private long quietMs;
    private long waitUntil;

    RealtimePlaybackBoundary(int bytesPerMs) { this.bytesPerMs = bytesPerMs; }

    void begin(long now) {
        startedAt = lastAudioAt = now;
        quietBytes = 0;
        quietMs = UNCONFIRMED_QUIET_MS;
        waitUntil = now;
    }

    void confirm(long now, boolean expectEnd) {
        quietMs = CONFIRMED_QUIET_MS;
        if (expectEnd) waitUntil = now + WAIT_FOR_END_MS;
    }

    boolean canScan(long now) { return now >= waitUntil; }

    boolean examine(long now, int bytes, boolean audible) {
        // Evaluate the preceding gap before consuming the next audible block.
        if (expired(now) || quietBytes >= quietMs * bytesPerMs) return true;
        if (audible) {
            lastAudioAt = now;
            quietBytes = 0;
        } else {
            quietBytes += bytes;
        }
        return false;
    }

    boolean idle(long now) { return expired(now) || now - lastAudioAt >= quietMs; }

    private boolean expired(long now) { return now - startedAt >= MAX_HOLD_MS; }

    static long firstUnplayedByte(long queuedThrough, long writtenFrames, long playedFrames) {
        return queuedThrough - Math.max(0, writtenFrames - playedFrames) * 2;
    }
}
