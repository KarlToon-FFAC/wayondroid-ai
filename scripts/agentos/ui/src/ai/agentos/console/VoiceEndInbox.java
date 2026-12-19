package ai.agentos.console;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

/** Consumes MCP's app-private, one-shot voice session end request. */
final class VoiceEndInbox {
    private static final int MAX_ID_CHARS = 128;
    private static final Pattern HEX_ID = Pattern.compile("[0-9a-fA-F]{1,128}");
    private final Path request;
    private final Path claimed;
    private boolean armed;
    private long startedAt;
    private String lastRequest = "";

    VoiceEndInbox(Path directory) {
        request = directory.resolve("voice.end");
        claimed = directory.resolve(".voice.end.claim");
    }

    void arm(long now) {
        armed = false;
        try {
            Files.deleteIfExists(claimed);
            if (claim()) Files.deleteIfExists(claimed);
        } catch (IOException ignored) { }
        startedAt = now;
        armed = true;
    }

    void disarm() { armed = false; }

    boolean take() {
        if (!armed) return false;
        try {
            if (!claim()) return false;
            try {
                if (!Files.isRegularFile(claimed, LinkOption.NOFOLLOW_LINKS)
                        || Files.getLastModifiedTime(claimed, LinkOption.NOFOLLOW_LINKS).toMillis() < startedAt) {
                    return false;
                }
                String id = readId();
                if (!HEX_ID.matcher(id).matches() || lastRequest.equalsIgnoreCase(id)) return false;
                lastRequest = id;
                return true;
            } finally {
                try { Files.deleteIfExists(claimed); } catch (IOException ignored) { }
            }
        } catch (IOException ignored) {
            return false;
        }
    }

    private boolean claim() throws IOException {
        if (!Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS)) return false;
        // The daemon can atomically publish another request while this file is read.
        try {
            Files.move(request, claimed, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(request, claimed, StandardCopyOption.REPLACE_EXISTING);
        }
        return true;
    }

    private String readId() throws IOException {
        try (BufferedReader in = Files.newBufferedReader(claimed, StandardCharsets.UTF_8)) {
            StringBuilder id = new StringBuilder();
            for (int ch; (ch = in.read()) != -1 && ch != '\n' && ch != '\r'; ) {
                if (id.length() == MAX_ID_CHARS) return "";
                id.append((char) ch);
            }
            return id.toString();
        }
    }
}
