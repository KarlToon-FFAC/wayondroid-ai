package com.hexadecinull.vineos.domain;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;

public final class CaptureHealthTest {
    public static void main(String[] args) throws Exception {
        File dir = Paths.get(args[0]).toFile();
        Path marker = dir.toPath().resolve("host-capture.status");
        long now = System.currentTimeMillis();
        assert CaptureHealth.read(dir, now) == CaptureHealth.UNKNOWN;
        Files.write(marker, "live 17 856".getBytes(StandardCharsets.US_ASCII));
        CaptureHealth live = CaptureHealth.read(dir, now);
        assert live.peak == 856 && live.device == 17;
        Path output = dir.toPath().resolve("host-playback.status");
        assert CaptureHealth.playback(dir, now) == CaptureHealth.UNKNOWN;
        Files.write(output, "live 28 30500".getBytes(StandardCharsets.US_ASCII));
        CaptureHealth playing = CaptureHealth.playback(dir, now);
        assert playing.peak == 30500 && playing.device == 28;
        assert CaptureHealth.read(dir, now).device == 17;
        Files.setLastModifiedTime(marker, FileTime.fromMillis(now - 6000));
        assert CaptureHealth.read(dir, now) == CaptureHealth.UNKNOWN;
        assert CaptureHealth.playback(dir, now).peak == 30500;
        Files.setLastModifiedTime(output, FileTime.fromMillis(now - 6000));
        assert CaptureHealth.playback(dir, now) == CaptureHealth.UNKNOWN;
        Files.write(output, "live 0 128".getBytes(StandardCharsets.US_ASCII));
        assert CaptureHealth.playback(dir, now).peak == 128;
        Files.write(output, "live 17 0".getBytes(StandardCharsets.US_ASCII));
        assert CaptureHealth.playback(dir, now) == CaptureHealth.UNKNOWN;
        Files.delete(output);
        assert CaptureHealth.parse("live 17 0") == CaptureHealth.UNKNOWN;
        assert CaptureHealth.parse("live 17 999999") == CaptureHealth.UNKNOWN;
        assert CaptureHealth.parse("error 17 -1") == CaptureHealth.UNKNOWN;
        assert CaptureHealth.parse("text 17 52") == CaptureHealth.UNKNOWN;
        assert CaptureHealth.parse("zero 17 0").peak == 0;

        CaptureHealth.Recovery recovery = new CaptureHealth.Recovery();
        CaptureHealth stalled = CaptureHealth.parse("stalled 17 0");
        assert !recovery.reconnect(0, stalled, false);
        assert !recovery.reconnect(4400, stalled, false);
        assert !recovery.reconnect(4500, live, false);
        assert !recovery.reconnect(5000, stalled, false);
        assert recovery.reconnect(9500, stalled, false);
        assert !recovery.reconnect(20000, stalled, false);
        recovery.reset();
        for (int i = 0; i < 30; i++) {
            assert !recovery.reconnect(1000L * i, CaptureHealth.parse("zero 17 0"), false);
        }
        assert !recovery.reconnect(31000, live, true);
        assert recovery.reconnect(36000, live, true);
        System.out.println("Capture/playback status parsing and input retry tests passed");
    }
}
