package ai.agentos.console;

/** Tracks raw microphone availability independently of captions and cloud readiness. */
final class VoiceInputSignal {
    private static final long MISSING_AFTER_MS = 4_000;
    private long deadline = Long.MAX_VALUE;

    void start(long now) { deadline = now + MISSING_AFTER_MS; }

    void stop() { deadline = Long.MAX_VALUE; }

    void receivedSignal(long now) {
        if (deadline != Long.MAX_VALUE) start(now);
    }

    long deadline() { return deadline; }

    boolean missing(long now) { return now >= deadline; }
}
