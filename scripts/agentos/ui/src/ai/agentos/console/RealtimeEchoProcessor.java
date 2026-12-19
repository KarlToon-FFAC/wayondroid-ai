package ai.agentos.console;

import java.util.Arrays;

/** Aligns the 24 kHz played signal to 16 kHz microphone audio for local barge-in. */
final class RealtimeEchoProcessor {
    private static final int RATE = 16_000;
    private static final int DOWNSAMPLE = 4;
    private static final int REFERENCE_SIZE = 1 << 15;
    private static final int REFERENCE_MASK = REFERENCE_SIZE - 1;
    private static final int MIN_DELAY = -RATE * 20 / 1000;
    private static final int MAX_DELAY = RATE * 320 / 1000;
    private static final int ONSET_SAMPLES = RATE * 32 / 1000;
    private static final long NO_SAMPLE = Long.MIN_VALUE;

    private final long[] referenceTimes = new long[REFERENCE_SIZE];
    private final short[] reference = new short[REFERENCE_SIZE];
    private final long[] averagedTimes = new long[REFERENCE_SIZE];
    private final short[] averagedReference = new short[REFERENCE_SIZE];
    private final short[] coarseMicrophone = new short[320];
    private long nextReferenceTime = NO_SAMPLE;
    private long segmentStart;
    private long segmentFrames;
    private int resamplePhase;
    private int resampleMiddle;
    private int onsetSamples;
    private boolean onsetReported;
    private double noiseRms = 65;
    private double echoResidualRms;
    private boolean haveEchoGain;
    private int learnedDelay;
    private double learnedGain;

    RealtimeEchoProcessor() {
        Arrays.fill(referenceTimes, NO_SAMPLE);
        Arrays.fill(averagedTimes, NO_SAMPLE);
    }

    /** firstTimeNs estimates when the first newly queued frame reaches the playback head. */
    synchronized void addPlayback(byte[] pcm, int offset, int bytes, long firstTimeNs, boolean contiguous) {
        long firstTime = sampleTime(firstTimeNs);
        if (nextReferenceTime == NO_SAMPLE || !contiguous) {
            nextReferenceTime = nextReferenceTime == NO_SAMPLE ? firstTime : Math.max(firstTime, nextReferenceTime);
            segmentStart = nextReferenceTime;
            segmentFrames = 0;
            resamplePhase = 0;
        }
        segmentFrames += bytes / 2;
        for (int i = offset; i + 1 < offset + bytes; i += 2) {
            short sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            // Samples at positions 0 and 1.5 of each three input frames.
            if (resamplePhase == 0) {
                saveReference(sample);
                resamplePhase = 1;
            } else if (resamplePhase == 1) {
                resampleMiddle = sample;
                resamplePhase = 2;
            } else {
                saveReference((short) ((resampleMiddle + sample) / 2));
                resamplePhase = 0;
            }
        }
    }

    /** Remove references for queued output that was never played. */
    synchronized void discardQueuedPlayback(long frames) {
        resetOnset();
        if (nextReferenceTime == NO_SAMPLE) return;
        long retainedFrames = Math.max(0, segmentFrames - frames);
        long cutoff = segmentStart + (retainedFrames * 2 + 1) / 3;
        for (long time = Math.max(cutoff, nextReferenceTime - REFERENCE_SIZE);
             time < nextReferenceTime; time++) {
            int slot = (int) time & REFERENCE_MASK;
            if (referenceTimes[slot] == time) referenceTimes[slot] = NO_SAMPLE;
        }
        for (long start = Math.max(cutoff - DOWNSAMPLE + 1, nextReferenceTime - REFERENCE_SIZE);
             start <= nextReferenceTime - DOWNSAMPLE; start++) {
            int slot = (int) start & REFERENCE_MASK;
            if (averagedTimes[slot] == start) averagedTimes[slot] = NO_SAMPLE;
        }
        nextReferenceTime = NO_SAMPLE;
    }

    synchronized boolean process(short[] microphone, int count, long firstTimeNs,
                                 boolean replyAudible, boolean detectOnset, boolean subtractEcho) {
        if (count < 32) return false;
        double rms = rms(microphone, count);
        if (!replyAudible) {
            if (rms < Math.max(240, noiseRms * 2.2)) noiseRms += (rms - noiseRms) * .05;
            resetOnset();
            return false;
        }
        if (rms == 0) {
            resetOnset();
            return false;
        }
        long firstTime = sampleTime(firstTimeNs);
        Match match = findMatch(microphone, count, firstTime);
        double correlatedRms = match == null ? 0 : rms * Math.sqrt(match.confidence);
        double residual = Math.sqrt(Math.max(0, rms * rms - correlatedRms * correlatedRms));
        double floor = Math.max(240, noiseRms * 3.1 + 60);
        double echoAllowance = Math.max(correlatedRms * .36 + noiseRms, echoResidualRms * 1.8 + noiseRms);
        boolean nearSpeech = residual > Math.max(floor, echoAllowance);

        if (match != null && match.confidence > .72 && !nearSpeech) {
            echoResidualRms += (residual - echoResidualRms) * .12;
            if (!haveEchoGain || Math.abs(learnedDelay - match.delay) > 8) {
                learnedDelay = match.delay;
                learnedGain = match.gain;
                haveEchoGain = true;
            } else {
                learnedGain += (match.gain - learnedGain) * .22;
            }
        }
        if (subtractEcho && haveEchoGain) {
            // Keep the last reliable gain fixed through overlapping speech.
            // A weakly matched or relocated reference should not cancel speech.
            if (match != null && match.confidence >= .25 && Math.abs(learnedDelay - match.delay) <= 8) {
                subtract(microphone, count, firstTime, match.delay, learnedGain);
            }
        }
        if (!detectOnset || !nearSpeech) {
            resetOnset();
            return false;
        }
        onsetSamples = Math.min(ONSET_SAMPLES, onsetSamples + count);
        if (onsetSamples < ONSET_SAMPLES || onsetReported) return false;
        onsetReported = true;
        return true;
    }

    private void resetOnset() {
        onsetSamples = 0;
        onsetReported = false;
    }

    private void saveReference(short value) {
        long time = nextReferenceTime++;
        int slot = (int) time & REFERENCE_MASK;
        reference[slot] = value;
        referenceTimes[slot] = time;
        int sum = 0;
        for (int i = 0; i < DOWNSAMPLE; i++) {
            long index = time - i;
            int recent = (int) index & REFERENCE_MASK;
            if (referenceTimes[recent] != index) return;
            sum += reference[recent];
        }
        long start = time - DOWNSAMPLE + 1;
        int average = (int) start & REFERENCE_MASK;
        averagedTimes[average] = start;
        averagedReference[average] = (short) (sum / DOWNSAMPLE);
    }

    private Match findMatch(short[] microphone, int count, long firstTime) {
        int groups = Math.min(count / DOWNSAMPLE, coarseMicrophone.length);
        for (int group = 0; group < groups; group++) {
            int start = group * DOWNSAMPLE;
            int sum = microphone[start] + microphone[start + 1] + microphone[start + 2] + microphone[start + 3];
            coarseMicrophone[group] = (short) (sum / DOWNSAMPLE);
        }
        int bestDelay = MIN_DELAY;
        double best = .13;
        for (int delay = MIN_DELAY; delay <= MAX_DELAY; delay += DOWNSAMPLE) {
            double confidence = confidence(coarseMicrophone, groups, firstTime - delay,
                    DOWNSAMPLE, averagedReference, averagedTimes);
            if (confidence > best) {
                best = confidence;
                bestDelay = delay;
            }
        }
        if (best <= .13) return null;
        Match result = null;
        for (int delay = Math.max(MIN_DELAY, bestDelay - DOWNSAMPLE + 1);
             delay <= Math.min(MAX_DELAY, bestDelay + DOWNSAMPLE - 1); delay++) {
            Match candidate = measure(microphone, count, firstTime - delay, delay);
            if (candidate != null && (result == null || candidate.confidence > result.confidence)) {
                result = candidate;
            }
        }
        return result != null && result.confidence >= .18 ? result : null;
    }

    private static double confidence(short[] input, int count, long firstTime,
                                     int stride, short[] signal, long[] signalTimes) {
        long xx = 0, yy = 0, xy = 0;
        int matched = 0;
        for (int i = 0; i < count; i++) {
            long time = firstTime + (long) i * stride;
            int slot = (int) time & REFERENCE_MASK;
            if (signalTimes[slot] != time) continue;
            int x = input[i];
            int y = signal[slot];
            xx += (long) x * x;
            yy += (long) y * y;
            xy += (long) x * y;
            matched++;
        }
        if (matched < count * 3 / 4 || xx == 0 || yy < matched * 6_400L) return 0;
        return (double) xy * xy / ((double) xx * yy);
    }

    private Match measure(short[] input, int count, long firstTime, int delay) {
        long xx = 0, yy = 0, xy = 0;
        int matched = 0;
        for (int i = 0; i < count; i++) {
            long time = firstTime + i;
            int slot = (int) time & REFERENCE_MASK;
            if (referenceTimes[slot] != time) continue;
            int x = input[i];
            int y = reference[slot];
            xx += (long) x * x;
            yy += (long) y * y;
            xy += (long) x * y;
            matched++;
        }
        if (matched < count * 3 / 4 || xx == 0 || yy < matched * 6_400L) return null;
        double gain = Math.max(-2, Math.min(2, (double) xy / yy));
        return new Match(delay, gain, Math.min(1, (double) xy * xy / ((double) xx * yy)));
    }

    private void subtract(short[] input, int count, long firstTime, int delay, double gain) {
        for (int i = 0; i < count; i++) {
            long time = firstTime + i - delay;
            int slot = (int) time & REFERENCE_MASK;
            if (referenceTimes[slot] == time) {
                int residual = input[i] - (int) Math.round(gain * reference[slot]);
                input[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, residual));
            }
        }
    }

    private static long sampleTime(long ns) {
        return Math.floorDiv(ns, 1_000_000_000L) * RATE + Math.floorMod(ns, 1_000_000_000L) * RATE / 1_000_000_000L;
    }

    private static double rms(short[] input, int count) {
        long sum = 0;
        for (int i = 0; i < count; i++) sum += (long) input[i] * input[i];
        return Math.sqrt((double) sum / count);
    }

    private static final class Match {
        final int delay;
        final double gain;
        final double confidence;

        Match(int delay, double gain, double confidence) {
            this.delay = delay;
            this.gain = gain;
            this.confidence = confidence;
        }
    }
}
