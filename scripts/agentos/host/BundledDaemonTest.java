package com.hexadecinull.vineos.domain;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

public class BundledDaemonTest {
    public static void main(String[] args) throws Exception {
        Path instance = Paths.get(args[0]).toRealPath();
        Path folder = Files.createDirectories(instance.resolve("rootless/data/local/tmp/agentos"));
        Path live = folder.resolve("agentosd");
        byte[] old = new byte[22];
        old[0] = 127; old[1] = 'E'; old[2] = 'L'; old[3] = 'F';
        old[4] = 2; old[5] = 1; old[18] = (byte)183;
        byte[] next = old.clone();
        next[21] = 1;
        Files.createFile(folder.resolve("start.sh"));
        assert !BundledDaemon.upgrade(instance.toFile(), new ByteArrayInputStream(next));
        Files.write(live, old);
        assert BundledDaemon.upgrade(instance.toFile(), new ByteArrayInputStream(next));
        assert Arrays.equals(Files.readAllBytes(live), next) && Files.isExecutable(live);
        assert !BundledDaemon.upgrade(instance.toFile(), new ByteArrayInputStream(next));
        assert Arrays.equals(Files.readAllBytes(folder.resolve("agentosd.previous")), old);
        Files.write(folder.resolve("agentos-mcp"), old);
        assert BundledDaemon.upgrade(instance.toFile(), "agentos-mcp", new ByteArrayInputStream(next));
        assert Arrays.equals(Files.readAllBytes(folder.resolve("agentos-mcp")), next);
        assert Arrays.equals(Files.readAllBytes(folder.resolve("agentos-mcp.previous")), old);
        try {
            BundledDaemon.upgrade(instance.toFile(), new ByteArrayInputStream(new byte[1]));
            throw new AssertionError("Invalid candidate installed");
        } catch (java.io.IOException expected) {
            assert Arrays.equals(Files.readAllBytes(live), next);
        }
        Files.delete(live);
        Files.createSymbolicLink(live, folder.resolve("agentosd.previous"));
        assert !BundledDaemon.upgrade(instance.toFile(), new ByteArrayInputStream(next));
        System.out.println("Daemon upgrade tests passed");
    }
}
