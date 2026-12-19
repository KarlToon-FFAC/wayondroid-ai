package ai.agentos.console;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ScreenshotTiming {
    static final int MAX_WIRE_BYTES = 128;
    private static final long KEEP_MS = 120_000;
    private static final long MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final Pattern WIRE = Pattern.compile("([0-9]+) (capture|encode|write|done|failed)"
            + " ([0-9]+) ([0-9]+) ([0-9]+) ([0-9]+)\\n?");

    private final long started;
    private final String phase;
    private final long captureMs;
    private final long encodeMs;
    private final long writeMs;
    private final long bytes;

    private ScreenshotTiming(long started, String phase, long captureMs, long encodeMs, long writeMs, long bytes) {
        this.started = started;
        this.phase = phase;
        this.captureMs = captureMs;
        this.encodeMs = encodeMs;
        this.writeMs = writeMs;
        this.bytes = bytes;
    }

    static ScreenshotTiming parse(byte[] data, int length) {
        if (length <= 0 || length > data.length || length > MAX_WIRE_BYTES) return null;
        Matcher match = WIRE.matcher(new String(data, 0, length, StandardCharsets.US_ASCII));
        if (!match.matches()) return null;
        try {
            long started = Long.parseLong(match.group(1));
            long captureMs = Long.parseLong(match.group(3));
            long encodeMs = Long.parseLong(match.group(4));
            long writeMs = Long.parseLong(match.group(5));
            long bytes = Long.parseLong(match.group(6));
            if (started == 0 || bytes > MAX_IMAGE_BYTES) return null;
            return new ScreenshotTiming(started, match.group(2), captureMs, encodeMs, writeMs, bytes);
        } catch (NumberFormatException invalidNumber) {
            return null;
        }
    }

    String summary(long now, boolean english) {
        if (now < started || now - started >= KEEP_MS) return "";
        String prefix = english ? "Local screenshot · " : "本地截图 · ";
        switch (phase) {
            case "capture": return prefix + (english ? "Capturing" : "正在取屏");
            case "encode": return prefix + (english ? "Processing" : "正在处理");
            case "write": return prefix + (english ? "Handing off to Codex" : "正在交给 Codex");
            case "failed": return prefix + (english ? "Failed" : "失败");
            case "done":
                String size = (bytes + 1023) / 1024 + " KB";
                if (english) {
                    return prefix + "Capture " + captureMs + " ms · Process " + encodeMs + " ms · To Codex "
                            + writeMs + " ms · " + size;
                }
                return prefix + "取屏 " + captureMs + " ms · 处理 " + encodeMs + " ms · 交给 Codex "
                        + writeMs + " ms · " + size;
            default: return "";
        }
    }
}
