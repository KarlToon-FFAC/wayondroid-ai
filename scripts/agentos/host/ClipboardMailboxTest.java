package com.hexadecinull.vineos.domain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class ClipboardMailboxTest {
    public static void main(String[] args) throws IOException {
        Path host = Paths.get(args[0]).toRealPath();
        String instance = UUID.randomUUID().toString();
        Path dir = Files.createDirectories(host.resolve("instances").resolve(instance)
                .resolve("rootless/data/data/ai.agentos.console/files"));
        Path request = dir.resolve("clipboard.v1.request");
        Path reply;
        try (ClipboardMailbox box = new ClipboardMailbox(host.toFile(), instance)) {
            assert !box.available();
            Files.createFile(dir.resolve("clipboard.v1.ready"));
            Files.createFile(dir.resolve("a11y.enabled"));
            assert box.available();
            String text = "第一行\n🎵\nhttps://example.org/";
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            box.send(text);
            assert Arrays.equals(Files.readAllBytes(request), data);
            assert box.receive() == null;
            reply = dir.resolve("clipboard.v1." + box.id + ".reply");
            Files.write(reply, data);
            assert text.equals(box.receive());
            Files.write(reply, new byte[400 * 1024 + 1]);
            try {
                box.receive();
                throw new AssertionError("Oversize reply");
            } catch (IOException expected) { }
            Files.delete(reply);
            Files.createSymbolicLink(reply, request);
            try {
                box.receive();
                throw new AssertionError("Link followed");
            } catch (IOException expected) { }
        }
        assert !Files.exists(request) && !Files.isSymbolicLink(reply);
        try {
            new ClipboardMailbox(host.toFile(), "../other");
            throw new AssertionError("Invalid instance");
        } catch (IllegalArgumentException expected) { }
        System.out.println("Clipboard mailbox tests passed");
    }
}
