package com.hexadecinull.vineos.domain;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypted, host-private entries. The guest does not mount the instance's top-level directory. */
final class StationStorage {
    private static final int LIMIT = 64 * 1024;
    private static final int IV = 12;
    private final Path dir;
    private final String instance;

    StationStorage(File hostFiles, String instance) throws IOException {
        if (!UUID.fromString(instance).toString().equals(instance)) throw new IOException("Invalid instance");
        this.instance = instance;
        Path parent = hostFiles.getCanonicalFile().toPath().resolve("instances").resolve(instance);
        if (!parent.equals(parent.toRealPath())) throw new IOException("Invalid instance directory");
        dir = parent.resolve("clipboard-station-v1");
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid storage");
    }

    private byte[] binding(Path file) {
        return ("station/v1/" + instance + "/" + file.getFileName()).getBytes(StandardCharsets.UTF_8);
    }

    LinkedHashMap<String, String> load(SecretKey key) throws IOException, GeneralSecurityException {
        ArrayList<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "*.clip")) {
            for (Path file : entries) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) files.add(file);
            }
        }
        files.sort(Comparator.reverseOrder());
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (Path file : files) {
            long size = Files.size(file);
            if (size <= IV + 16 || size > IV + 16 + LIMIT) throw new IOException("Invalid record size");
            byte[] data = Files.readAllBytes(file);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, IV));
            cipher.updateAAD(binding(file));
            byte[] plain = cipher.doFinal(data, IV, data.length - IV);
            result.put(new String(plain, StandardCharsets.UTF_8), file.getFileName().toString());
        }
        return result;
    }

    String add(SecretKey key, String text) throws IOException, GeneralSecurityException {
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        if (plain.length == 0 || plain.length > LIMIT) throw new IOException("Invalid length");
        String name = System.currentTimeMillis() + "-" + UUID.randomUUID() + ".clip";
        Path file = dir.resolve(name);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(binding(file));
        byte[] iv = cipher.getIV();
        if (iv.length != IV) throw new GeneralSecurityException("Invalid nonce size");
        byte[] sealed = cipher.doFinal(plain);
        Path tmp = Files.createTempFile(dir, ".station-", ".tmp");
        try {
            Files.write(tmp, ByteBuffer.allocate(IV + sealed.length).put(iv).put(sealed).array(),
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return name;
    }

    void remove(String name) throws IOException {
        if (!name.matches("[0-9]+-[0-9a-f-]{36}\\.clip")) throw new IOException("Invalid record");
        Files.deleteIfExists(dir.resolve(name));
    }
}
