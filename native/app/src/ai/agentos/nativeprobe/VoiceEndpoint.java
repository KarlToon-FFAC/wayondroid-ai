package ai.agentos.nativeprobe;

/**
 * Pure JVM (no Android) amplitude endpointing for one-shot dictation, fed one RMS per frame.
 * The noise floor is adaptive but bounded and learned only from quiet frames, so speech
 * that starts at t=0 (or a quiet headset mic) can never raise the threshold above itself.
 */
final class VoiceEndpoint {
    enum Result { CONTINUE, SILENCE, NOSPEECH, MAX }

    static final int FRAME_MS = 100;
    static final int MIN_THRESHOLD = 150;          // absolute RMS (16-bit scale) for quiet mics
    static final double MAX_FLOOR = 80;            // bound on learned floor -> threshold <= 240
    static final int START_FRAMES = 2;             // consecutive loud frames to open speech (click reject)
    static final int MIN_SPEECH_FRAMES = 3;        // total loud frames required to upload
    static final int END_SILENCE_FRAMES = 12;      // 1.2 s
    static final int NO_SPEECH_FRAMES = 80;        // 8 s
    static final int MAX_FRAMES = 300;             // 30 s

    private double floor = 40;
    private int frames, run, speechFrames, silent;
    private boolean started;

    double threshold() { return Math.max(MIN_THRESHOLD, floor * 3); }
    boolean started() { return started; }
    /** True only if enough genuine speech was heard; silence/clicks must never be uploaded. */
    boolean hasSpeech() { return started && speechFrames >= MIN_SPEECH_FRAMES; }
    int frames() { return frames; }

    Result accept(double rms) {
        frames++;
        boolean loud = rms > threshold();
        if (loud) {
            run++; speechFrames++; silent = 0;
            if (run >= START_FRAMES) started = true;
        } else {
            run = 0;
            if (!started) {
                speechFrames = 0; // isolated clicks do not accumulate
                floor = floor * 0.9 + Math.min(rms, MAX_FLOOR) * 0.1;
            } else silent++;
        }
        if (started && silent >= END_SILENCE_FRAMES) return Result.SILENCE;
        if (!started && frames >= NO_SPEECH_FRAMES) return Result.NOSPEECH;
        if (frames >= MAX_FRAMES) return Result.MAX;
        return Result.CONTINUE;
    }

    static double rms(short[] s, int n) {
        if (n <= 0) return 0;
        double sum = 0;
        for (int i = 0; i < n; i++) sum += (double) s[i] * s[i];
        return Math.sqrt(sum / n);
    }
}
