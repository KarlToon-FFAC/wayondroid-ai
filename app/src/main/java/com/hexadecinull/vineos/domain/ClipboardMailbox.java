package com.hexadecinull.vineos.domain;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Single outstanding request per foreground display. Neither endpoint keeps a clipboard history. */
final class ClipboardMailbox implements AutoCloseable {
    private static final int MAX_WIRE = 400 * 1024;
    final String id = UUID.randomUUID().toString();
    private final Path dir, request, reply;
    private boolean published;

    ClipboardMailbox(File hostFiles, String instance) throws IOException {
        if (!UUID.fromString(instance).toString().equals(instance)) throw new IOException("Invalid instance");
        dir = hostFiles.getCanonicalFile().toPath().resolve("instances").resolve(instance)
                .resolve("rootless/data/data/ai.agentos.console/files");
        request = dir.resolve("clipboard.v1.request");
        reply = dir.resolve("clipboard.v1." + id + ".reply");
    }

    private boolean valid() throws IOException {
        return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && dir.toRealPath().equals(dir);
    }

    boolean available() throws IOException {
        Path marker = dir.resolve("a11y.enabled");
        return valid() && Files.isRegularFile(dir.resolve("clipboard.v1.ready"), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                && Math.abs(System.currentTimeMillis() - Files.getLastModifiedTime(marker,
                        LinkOption.NOFOLLOW_LINKS).toMillis()) < 10000;
    }

    void send(String json) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_WIRE || !available()) throw new IOException("Unavailable");
        Path tmp = Files.createTempFile(dir, ".clip-", ".tmp");
        try {
            Files.write(tmp, payload, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Files.move(tmp, request, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            published = true;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    String receive() throws IOException {
        if (!published || !Files.exists(reply, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!valid() || !Files.isRegularFile(reply, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid reply");
        try (InputStream input = Files.newInputStream(reply, LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = input.read(buf)) != -1;) {
                if (bytes.size() + n > MAX_WIRE) throw new IOException("Oversize reply");
                bytes.write(buf, 0, n);
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        }
    }

    @Override public void close() throws IOException {
        if (published && valid()) {
            Files.deleteIfExists(request);
            Files.deleteIfExists(reply);
            published = false;
        }
    }
}
