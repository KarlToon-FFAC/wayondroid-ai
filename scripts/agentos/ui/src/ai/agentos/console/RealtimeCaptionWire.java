package ai.agentos.console;

import java.util.function.Consumer;

import ai.agentos.console.RealtimeCaptionPriority.Caption;

/** Consumed only by WIRE. File notifications may coalesce several rewrites. */
final class RealtimeCaptionWire {
    private final String session;
    private Caption user;
    private Caption assistant;
    private Caption legacy;

    RealtimeCaptionWire(String session) { this.session = session; }

    void read(String data, Consumer<Caption> emit) {
        String[] rows = data.split("\\r?\\n", -1);
        if (rows.length < 3 || !session.equals(rows[0])) return;
        if ("user".equals(rows[1]) || "assistant".equals(rows[1])) {
            Caption next = changed(legacy, "user".equals(rows[1]), 0, rows[2]);
            if (next != null) {
                legacy = next;
                emit.accept(next);
            }
            return;
        }
        if (!"v2".equals(rows[1]) || rows.length != 7 || !rows[6].isEmpty()) return;
        long u, a;
        try {
            u = Long.parseLong(rows[2]);
            a = Long.parseLong(rows[4]);
        } catch (NumberFormatException ignored) { return; }
        if (u < 0 || a < 0 || u == a || user != null && u < user.utterance
                || assistant != null && a < assistant.utterance) return;
        Caption nextUser = u == 0 ? null : changed(user, true, u, rows[3]);
        if (nextUser != null) {
            boolean revision = user != null && user.utterance == u;
            if (revision || assistant == null || u > assistant.utterance) emit.accept(nextUser);
            user = nextUser;
        }
        // The old reply may still be finishing in parallel with a new user
        // utterance. Never present that tail as the answer to the new one.
        Caption nextAssistant = a <= u ? null : changed(assistant, false, a, rows[5]);
        if (nextAssistant != null) {
            assistant = nextAssistant;
            emit.accept(assistant);
        }
    }

    private static Caption changed(Caption previous, boolean user, long serial, String line) {
        String text = line.replaceAll("[\\p{Cc}\\s]+", " ").trim();
        if (text.isEmpty() || previous != null && previous.user == user
                && previous.utterance == serial && previous.text.equals(text)) return null;
        return new Caption(user, text, serial);
    }

    // Two-line markers from older daemons were driven by asynchronous
    // transcripts, which are not evidence that playback should be flushed.
    long speechOnset(String data) {
        String[] lines = data.trim().split("\\r?\\n", 3);
        if (lines.length != 3 || !session.equals(lines[0]) || !"speech".equals(lines[2])) return -1;
        try { return Long.parseLong(lines[1]); }
        catch (NumberFormatException ignored) { return -1; }
    }
}
