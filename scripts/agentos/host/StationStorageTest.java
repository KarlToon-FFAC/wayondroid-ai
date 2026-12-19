package com.hexadecinull.vineos.domain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public final class StationStorageTest {
    public static void main(String[] args) throws Exception {
        Path host = Paths.get(args[0]).toRealPath();
        String a = UUID.randomUUID().toString();
        String b = UUID.randomUUID().toString();
        Files.createDirectories(host.resolve("instances").resolve(a));
        Files.createDirectories(host.resolve("instances").resolve(b));
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        SecretKey key = generator.generateKey();
        StationStorage first = new StationStorage(host.toFile(), a);
        StationStorage second = new StationStorage(host.toFile(), b);
        String saved = "跨系统文字\nhttps://example.org/?q=📱";
        String name = first.add(key, saved);
        for (int i = 0; i < 12; i++) first.add(key, "note-" + i);
        StationStorage reopened = new StationStorage(host.toFile(), a);
        assert reopened.load(key).size() == 13;
        assert name.equals(reopened.load(key).get(saved));
        assert second.load(key).isEmpty();
        second.add(key, saved);
        reopened.remove(name);
        assert !first.load(key).containsKey(saved);
        assert second.load(key).containsKey(saved);
        System.out.println("Station storage tests passed");
    }
}
