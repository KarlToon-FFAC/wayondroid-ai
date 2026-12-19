package ai.agentos.console;

public final class VoiceInputSignalTest {
    public static void main(String[] args) {
        VoiceInputSignal input = new VoiceInputSignal();
        check(!input.missing(10_000), "a muted mic was reported missing");
        input.start(10_000);
        check(!input.missing(13_999), "no-signal warning was shown before the grace period");
        check(input.missing(14_000), "callback loss was not reported");
        check(input.missing(20_000), "continued silence cleared the warning");
        input.receivedSignal(20_000);
        check(!input.missing(20_000), "real PCM did not clear the warning immediately");
        input.receivedSignal(23_800);
        check(!input.missing(27_799), "latest PCM did not extend the grace period");
        check(input.missing(27_800), "a signal loss after initial speech was missed");
        input.stop();
        input.receivedSignal(28_000);
        check(input.deadline() == Long.MAX_VALUE, "a late mic callback rearmed a stopped listener");
        input.start(30_000);
        check(!input.missing(30_000) && input.missing(34_000), "the next listen inherited the old warning");
        System.out.println("PASS: missing microphone signal, recovery, mute and listen restart");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
