package ai.agentos.console;

/** Tracks a service start separately from the microphone permission of a held gesture. */
final class VoiceCaptureStarts {
    private int generation;
    private boolean held;
    private volatile boolean pttPressed;

    void pressPtt() { pttPressed = true; }

    void releasePtt() { pttPressed = false; }

    boolean hasPttPress() { return pttPressed; }

    int request(boolean hold) {
        held = hold;
        return ++generation;
    }

    boolean accepts(int token, boolean hold) {
        return token == generation && hold == held;
    }

    boolean releaseHold() {
        if (!held) return false;
        cancel();
        return true;
    }

    void cancel() {
        held = false;
        generation++;
        releasePtt();
    }
}
