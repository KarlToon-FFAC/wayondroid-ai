package ai.agentos.console;

public final class RealtimeEndReasonTest {
    public static void main(String[] args) {
        check(RealtimeAudio.MAX_INPUT > 60 * 60 * 16_000 * 2, "microphone cap is under an hour");
        check(RealtimeAudio.MAX_OUTPUT > 60 * 60 * 24_000 * 2, "playback cap is under an hour");

        check(RealtimeEndReason.message("network_failed", true).contains("网络连接中断"), "network reason missing");
        check(RealtimeEndReason.message("capture_limit", true).contains("麦克风音频上限"), "input limit reason missing");
        check(RealtimeEndReason.message("playback_limit", true).contains("云端音频上限"), "output limit reason missing");
        check(RealtimeEndReason.message("remote_closed", true).contains("ChatGPT 已结束"), "remote closure reason missing");
        check(RealtimeEndReason.message("status_lost", true).contains("内嵌语音服务"), "status loss reason missing");
        check(RealtimeEndReason.message("", false).contains("无法连接"), "legacy startup error missing");
        String unknown = RealtimeEndReason.message("unexpected private payload", true);
        check(unknown.contains("连接中断") && !unknown.contains("payload"), "unknown wire detail was displayed");

        RealtimeEndReason.StatusWatch watch = new RealtimeEndReason.StatusWatch();
        check(!watch.lost(10_000, false), "watch started before READY");
        check(!watch.lost(11_000, true), "watch expired with READY present");
        check(!watch.lost(13_999, false), "a short read gap ended the session");
        check(!watch.lost(14_000, true), "matching READY didn't reset the watch");
        check(!watch.lost(16_999, false), "watch expired before its grace period");
        check(watch.lost(17_000, false), "missing status left the call active");

        System.out.println("PASS: realtime PCM limits, safe end reasons and missing status detection");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
