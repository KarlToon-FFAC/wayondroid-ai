package ai.agentos.console;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;

/** Standalone filesystem tests for the MCP voice-end request inbox. */
public final class VoiceEndInboxTest {
    private static final long STARTED_AT = 1_750_000_000_000L;

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("agentos-voice-end-");
        Path request = directory.resolve("voice.end");
        Path claimed = directory.resolve(".voice.end.claim");
        try {
            VoiceEndInbox inbox = new VoiceEndInbox(directory);
            write(request, "0bad\n", STARTED_AT);
            check(!inbox.take() && Files.exists(request), "inactive service touched the mailbox");
            inbox.arm(STARTED_AT);
            check(!inbox.take() && !Files.exists(request), "preexisting request survived a new voice start");

            write(request, "abc001\n", STARTED_AT - 1_000);
            check(!inbox.take() && !Files.exists(request), "stale request ended the session");

            write(request, "not-hex\n", STARTED_AT + 1_000);
            check(!inbox.take() && !Files.exists(request), "malformed ID was accepted or left behind");
            write(request, new String(new char[129]).replace('\0', 'a') + "\n", STARTED_AT + 1_000);
            check(!inbox.take() && !Files.exists(request), "oversized ID was accepted");

            write(request, "aBcDce31\nignored payload\n", STARTED_AT + 1_000);
            check(inbox.take() && !Files.exists(request) && !Files.exists(claimed),
                    "fresh request was not consumed and cleaned");
            write(request, "ABCDCE31\n", STARTED_AT + 1_000);
            check(!inbox.take() && !Files.exists(request), "duplicate request was consumed twice");

            inbox.disarm();
            write(request, "eecadda1\n", STARTED_AT + 2_000);
            check(!inbox.take() && Files.exists(request), "a disarmed session accepted a request");
            inbox.arm(STARTED_AT + 2_000);
            check(!inbox.take() && !Files.exists(request), "ended session's request leaked to the next session");
            System.out.println("PASS: inactive, fresh, stale, malformed, replayed, and prior-session end requests");
        } finally {
            Files.deleteIfExists(claimed);
            Files.deleteIfExists(request);
            Files.deleteIfExists(directory);
        }
    }

    private static void write(Path request, String value, long modified) throws Exception {
        Path staged = Files.createTempFile(request.getParent(), "request-", ".tmp");
        try {
            Files.write(staged, value.getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(staged, FileTime.fromMillis(modified));
            Files.move(staged, request, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
