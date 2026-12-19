package ai.agentos.console;

import java.nio.charset.StandardCharsets;

public final class ScreenshotTimingTest {
    private static final long NOW = 1_751_234_567_890L;

    public static void main(String[] args) {
        verify("capture 0 0 0 0", "本地截图 · 正在取屏");
        verify("encode 1589 0 0 0", "本地截图 · 正在处理");
        verify("write 1589 21 0 20481", "本地截图 · 正在交给 Codex");
        verify("failed 1589 21 0 0", "本地截图 · 失败");
        verify("done 1589 21 4 20481", "本地截图 · 取屏 1589 ms · 处理 21 ms · 交给 Codex 4 ms · 21 KB");

        ScreenshotTiming done = parse(NOW + " done 1589 21 4 20480\n");
        check(done != null, "missing valid timing");
        check(done.summary(NOW, true).equals("Local screenshot · Capture 1589 ms · Process 21 ms · To Codex 4 ms · 20 KB"),
                "wrong English timing");
        check(!done.summary(NOW + 119_999, false).isEmpty(), "recent timing hidden early");
        check(done.summary(NOW + 120_000, false).isEmpty(), "expired timing remained visible");
        check(done.summary(NOW - 1, true).isEmpty(), "future timing displayed");
        ScreenshotTiming active = parse(NOW + " capture 0 0 0 0\n");
        check(active != null && active.summary(NOW + 120_000, true).isEmpty(), "stale capture displayed");

        String[] invalid = {"", "0 done 1 2 3 4", NOW + " staged 1 2 3 4", NOW + " write 1 2 3",
                NOW + " done -1 2 3 4", NOW + " done 1 2 3 33554433", NOW + " done 1 2 3 18446744073709551615",
                NOW + " done 1 2 3 4\n" + NOW + " capture 0 0 0 0\n", NOW + " done \u0661 2 3 4"};
        for (String value : invalid) check(parse(value) == null, "invalid timing accepted: " + value);
        byte[] large = new byte[ScreenshotTiming.MAX_WIRE_BYTES + 1];
        check(ScreenshotTiming.parse(large, large.length) == null, "oversized timing accepted");
        check(ScreenshotTiming.parse(large, large.length + 1) == null, "invalid length accepted");
        System.out.println("ScreenshotTimingTest passed");
    }

    private static void verify(String fields, String expected) {
        ScreenshotTiming status = parse(NOW + " " + fields + "\n");
        check(status != null && status.summary(NOW, false).equals(expected), "wrong timing display for " + fields);
    }

    private static ScreenshotTiming parse(String record) {
        byte[] bytes = record.getBytes(StandardCharsets.UTF_8);
        return ScreenshotTiming.parse(bytes, bytes.length);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
