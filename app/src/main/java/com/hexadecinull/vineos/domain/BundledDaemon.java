package com.hexadecinull.vineos.domain;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** Upgrade only an existing ARM64 installation before its guest init starts. */
final class BundledDaemon {
    private static byte[] digest(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = input.read(buf)) > 0;) digest.update(buf, 0, n);
            return digest.digest();
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static boolean arm64(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        try (java.io.DataInputStream stream = new java.io.DataInputStream(Files.newInputStream(file))) {
            byte[] h = new byte[20];
            stream.readFully(h);
            return h[0] == 127 && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'
                    && h[4] == 2 && h[5] == 1 && (h[18] & 255) == 183 && h[19] == 0;
        }
    }

    static boolean upgrade(File instance, InputStream signedAsset) throws IOException {
        return upgrade(instance, "agentosd", signedAsset);
    }

    static boolean upgrade(File instance, String program, InputStream signedAsset) throws IOException {
        if (!"agentosd".equals(program) && !"agentos-mcp".equals(program)) throw new IOException("Unknown runtime");
        Path dir = instance.toPath().toAbsolutePath().normalize().resolve("rootless/data/local/tmp/agentos");
        Path live = dir.resolve(program);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir)
                || !Files.isRegularFile(dir.resolve("start.sh"), LinkOption.NOFOLLOW_LINKS)
                || !arm64(live)) return false;
        Path staged = Files.createTempFile(dir, ".daemon-", ".new");
        try {
            Files.copy(signedAsset, staged, StandardCopyOption.REPLACE_EXISTING);
            if (!arm64(staged)) throw new IOException("Invalid bundled daemon");
            if (Arrays.equals(digest(staged), digest(live))) return false;
            if (!staged.toFile().setExecutable(true, true)) throw new IOException("Cannot set execute bit");
            Path backup = Files.createTempFile(dir, ".daemon-", ".bak");
            try {
                Files.copy(live, backup, StandardCopyOption.REPLACE_EXISTING);
                if (!backup.toFile().setExecutable(true, true)) throw new IOException("Cannot back up daemon");
                Files.move(backup, dir.resolve(program + ".previous"), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(backup); }
            Files.move(staged, live, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } finally { Files.deleteIfExists(staged); }
    }
}
