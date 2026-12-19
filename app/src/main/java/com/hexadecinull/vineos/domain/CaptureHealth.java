package com.hexadecinull.vineos.domain;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Native PCM health. Input and output have separate status files and device IDs. */
final class CaptureHealth {
    static final CaptureHealth UNKNOWN = new CaptureHealth("unknown", 0, 0);
    final String state;
    final int device;
    final int peak;

    private CaptureHealth(String state, int device, int peak) {
        this.state = state;
        this.device = device;
        this.peak = peak;
    }

    static CaptureHealth parse(String value) {
        String[] fields = value.trim().split(" ");
        if (fields.length != 3) return UNKNOWN;
        switch (fields[0]) {
            case "live": case "zero": case "opening": case "stalled": case "error": break;
            default: return UNKNOWN;
        }
        try {
            int device = Integer.parseInt(fields[1]);
            int peak = Integer.parseInt(fields[2]);
            if (device < 0 || peak < 0 || peak > 32767 || "live".equals(fields[0]) != (peak > 0)) return UNKNOWN;
            return new CaptureHealth(fields[0], device, peak);
        } catch (NumberFormatException invalid) { return UNKNOWN; }
    }

    static CaptureHealth read(File dir, long now) {
        return readFile(new File(dir, "host-capture.status").toPath(), now);
    }

    static CaptureHealth playback(File dir, long now) {
        return readFile(new File(dir, "host-playback.status").toPath(), now);
    }

    private static CaptureHealth readFile(Path path, long now) {
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Math.abs(now - Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()) > 3000) return UNKNOWN;
            try (InputStream stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = new byte[64];
                int count = 0;
                while (count < data.length) {
                    int n = stream.read(data, count, data.length - count);
                    if (n < 0) return parse(new String(data, 0, count, StandardCharsets.US_ASCII));
                    count += n;
                }
            }
        } catch (IOException | SecurityException ignored) { }
        return UNKNOWN;
    }

    /** Allow the native stream to recover first. Don't switch away from a
     * headset just because the wearer is quiet or has muted its microphone. */
    static final class Recovery {
        private long failedSince = -1;
        private boolean retried;
        void reset() {
            failedSince = -1;
            retried = false;
        }
        boolean reconnect(long now, CaptureHealth status, boolean wrongSource) {
            boolean failed = wrongSource || "stalled".equals(status.state) || "error".equals(status.state);
            if (!failed) {
                if ("live".equals(status.state) || "zero".equals(status.state)) failedSince = -1;
                return false;
            }
            if (failedSince < 0) failedSince = now;
            if (retried || now - failedSince < 4500) return false;
            retried = true;
            return true;
        }
    }
}
