package ai.agentos.console;

import java.util.Random;

/** Standalone JVM test. No Android framework or audio device is required. */
public final class RealtimeEchoProcessorTest {
    private static final int INPUT_RATE = 16_000;
    private static final int OUTPUT_RATE = 24_000;
    private static final int WINDOW = 320;
    private static final int DELAY = 1_248;
    private static final long ORIGIN = 1_000_000_000L;

    public static void main(String[] args) {
        rejectsEchoAndCancelsItsResidual();
        toleratesAnOffGridDelayAndReflectedEcho();
        detectsOverlappingUserSpeechAndPreservesIt();
        detectsSpeechWithPlatformEchoCancellation();
        rejectsBackgroundNoiseAndRearmsAfterPause();
        rejectsDigitalSilenceAndResetsSpeechOnset();
        forgetsFlushedAudioAndKeepsRenderedEcho();
        System.out.println("PASS: echo rejection, adaptive subtraction, duplex barge-in, and onset rearming");
    }

    private static void rejectsEchoAndCancelsItsResidual() {
        Fixture test = new Fixture();
        for (int frame = 5; frame < 50; frame++) {
            short[] mic = test.microphone(frame, .43 + frame * .003, 0, 80);
            double before = rms(mic);
            check(!test.process(frame, mic, true, true), "echo alone interrupted the reply");
            if (frame >= 9) check(rms(mic) < before * .13, "adaptive fallback left too much aligned echo");
        }
    }

    private static void detectsOverlappingUserSpeechAndPreservesIt() {
        Fixture test = new Fixture();
        for (int frame = 5; frame < 16; frame++) {
            check(!test.process(frame, test.microphone(frame, .48, 0, 70), true, true), "training triggered onset");
        }
        int first = -1;
        int triggers = 0;
        for (int frame = 16; frame < 24; frame++) {
            short[] mic = test.microphone(frame, .48, 1_700, 70);
            if (test.process(frame, mic, true, true)) {
                if (first < 0) first = frame;
                triggers++;
            }
            short[] originalSpeech = test.microphone(frame, 0, 1_700, 0);
            short[] error = new short[WINDOW];
            for (int i = 0; i < WINDOW; i++) error[i] = (short) (mic[i] - originalSpeech[i]);
            check(rms(error) < rms(originalSpeech) * .15, "fallback distorted the near-end voice");
        }
        check(first == 17 && triggers == 1, "continuous speech did not trigger once within 40 ms");
    }

    private static void toleratesAnOffGridDelayAndReflectedEcho() {
        Fixture test = new Fixture(DELAY + 1, .10);
        for (int frame = 7; frame < 35; frame++) {
            short[] mic = test.microphone(frame, .49, 0, 55);
            double before = rms(mic);
            check(!test.process(frame, mic, true, true), "reflected echo triggered a false interruption");
            if (frame >= 10) check(rms(mic) < before * .28, "off-grid alignment failed to remove the primary echo");
        }
    }

    private static void detectsSpeechWithPlatformEchoCancellation() {
        Fixture test = new Fixture();
        short[] first = test.microphone(12, 0, 1_100, 30);
        short[] second = test.microphone(13, 0, 1_100, 30);
        short[] original = second.clone();
        check(!test.process(12, first, true, false), "one window should not trigger");
        check(test.process(13, second, true, false), "clean near-end speech did not trigger");
        check(java.util.Arrays.equals(second, original), "software subtraction ran with platform AEC");
    }

    private static void rejectsBackgroundNoiseAndRearmsAfterPause() {
        Fixture test = new Fixture();
        for (int frame = 5; frame < 20; frame++) {
            check(!test.process(frame, test.microphone(frame, .38, 0, 145), true, true), "noise triggered onset");
        }
        check(!test.process(20, test.microphone(20, .38, 2_000, 0), true, true), "one-window transient triggered");
        check(test.process(21, test.microphone(21, .38, 2_000, 0), true, true), "first onset missing");
        check(!test.process(22, test.microphone(22, .38, 0, 145), true, true), "quiet window triggered");
        check(!test.process(23, test.microphone(23, .38, 2_000, 0), true, true), "rearm triggered early");
        check(test.process(24, test.microphone(24, .38, 2_000, 0), true, true), "onset failed to rearm");
    }

    private static void rejectsDigitalSilenceAndResetsSpeechOnset() {
        Fixture test = new Fixture();
        check(!test.process(12, test.microphone(12, 0, 2_000, 0), true, true), "speech onset was too early");
        short[] silence = new short[WINDOW];
        check(!test.process(13, silence, true, true), "zero PCM interrupted playback");
        check(rms(silence) == 0, "echo removal changed a zero PCM frame");
        check(!test.process(14, test.microphone(14, 0, 2_000, 0), true, true), "zero PCM retained a prior onset");
        check(test.process(15, test.microphone(15, 0, 2_000, 0), true, true), "speech after silence did not interrupt");
    }

    private static void forgetsFlushedAudioAndKeepsRenderedEcho() {
        Fixture test = new Fixture();
        test.processor.addPlayback(test.output, 0, test.output.length, ORIGIN, false);
        test.processor.discardQueuedPlayback(OUTPUT_RATE * 3 / 5);
        for (int frame = 10; frame < 15; frame++) {
            short[] echo = test.microphone(frame, .48, 0, 30);
            double before = rms(echo);
            check(!test.processor.process(echo, echo.length, ORIGIN + frame * 20_000_000L,
                    true, true, true), "rendered echo triggered after flushing the queued tail");
            check(rms(echo) < before * .15, "flush removed the reference for already played audio");
        }

        for (int frame = 34; frame < 36; frame++) {
            short[] mic = test.microphone(frame, .48, 0, 30);
            short[] original = mic.clone();
            boolean onset = test.processor.process(mic, mic.length, ORIGIN + frame * 20_000_000L, true, true, true);
            check(onset == (frame == 35), "flushed PCM still matched a later microphone signal");
            check(java.util.Arrays.equals(mic, original), "unplayed PCM modified the microphone signal");
        }
    }

    private static double rms(short[] input) {
        long energy = 0;
        for (short sample : input) energy += (long) sample * sample;
        return Math.sqrt((double) energy / input.length);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Fixture {
        private final RealtimeEchoProcessor processor = new RealtimeEchoProcessor();
        private final byte[] output = new byte[OUTPUT_RATE * 2];
        private final short[] resampled = new short[INPUT_RATE];
        private final int delay;
        private final double reflection;
        private int pushed;

        Fixture() {
            this(DELAY, 0);
        }

        Fixture(int delay, double reflection) {
            this.delay = delay;
            this.reflection = reflection;
            Random far = new Random(1);
            int previous = 0;
            short[] reference = new short[OUTPUT_RATE];
            for (int i = 0; i < reference.length; i++) {
                previous = (previous * 2 + far.nextInt(20_001) - 10_000) / 3;
                reference[i] = (short) previous;
                output[i * 2] = (byte) previous;
                output[i * 2 + 1] = (byte) (previous >> 8);
            }
            for (int i = 0; i < reference.length; i += 3) {
                resampled[i * 2 / 3] = reference[i];
                resampled[i * 2 / 3 + 1] = (short) ((reference[i + 1] + reference[i + 2]) / 2);
            }
        }

        short[] microphone(int frame, double attenuation, int voice, int noise) {
            short[] result = new short[WINDOW];
            Random near = new Random(frame * 1009L);
            for (int i = 0; i < result.length; i++) {
                int time = frame * WINDOW + i;
                int rendered = time - delay;
                double echo = rendered < 0 ? 0 : resampled[rendered] * attenuation;
                if (rendered >= 132) echo += resampled[rendered - 132] * reflection;
                double speech = voice * (Math.sin(time * .152) + .42 * Math.sin(time * .071 + .7));
                result[i] = (short) Math.round(echo + speech + near.nextInt(noise * 2 + 1) - noise);
            }
            return result;
        }

        boolean process(int frame, short[] microphone, boolean interruptible, boolean subtract) {
            int next = Math.min(OUTPUT_RATE, (frame + 3) * OUTPUT_RATE / 50);
            if (next > pushed) {
                processor.addPlayback(output, pushed * 2, (next - pushed) * 2,
                        ORIGIN + pushed * 1_000_000_000L / OUTPUT_RATE, pushed != 0);
                pushed = next;
            }
            return processor.process(microphone, microphone.length, ORIGIN + frame * 20_000_000L,
                    true, interruptible, subtract);
        }
    }
}
