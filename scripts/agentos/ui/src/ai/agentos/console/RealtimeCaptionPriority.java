package ai.agentos.console;

import java.util.ArrayDeque;

/** Orders display captions around an interruption without changing playback. */
final class RealtimeCaptionPriority {
    static final long USER_PRIORITY_MS = 600;
    static final long NO_USER_FALLBACK_MS = 2_200;
    private static final long ACK_PRIORITY_MS = 300;
    private static final long RETIRED_TAIL_MS = 5_000;
    private static final int MAX_RETIRED = 6;

    static final class Caption {
        final boolean user;
        final String text;

        Caption(boolean user, String text) {
            this.user = user;
            this.text = text;
        }
    }

    private final ArrayDeque<String> retired = new ArrayDeque<>();
    private long generation;
    private long showAssistantAfter;
    private long fallbackAt;
    private long retiredUntil;
    private boolean interrupted;
    private boolean userBoundary;
    private Caption visible;
    private Caption pending;
    private Caption unconfirmedAssistant;
    private String lastAssistant = "";

    void interrupt(long nextGeneration, long now) {
        if (nextGeneration <= generation) return;
        generation = nextGeneration;
        interrupted = true;
        userBoundary = false;
        showAssistantAfter = 0;
        fallbackAt = now + NO_USER_FALLBACK_MS;
        pending = null;
        unconfirmedAssistant = null;
        retire(lastAssistant);
        if (visible != null && !visible.user) visible = null;
    }

    void acknowledge(long nextGeneration, long now) {
        interrupt(nextGeneration, now);
        if (!interrupted || nextGeneration != generation || userBoundary) return;
        userBoundary = true;
        unconfirmedAssistant = null;
        showAssistantAfter = now + ACK_PRIORITY_MS;
    }

    void offer(long nextGeneration, Caption incoming, long now) {
        interrupt(nextGeneration, now);
        if (nextGeneration != generation) return;
        if (incoming.user) {
            visible = incoming;
            if (interrupted) {
                userBoundary = true;
                showAssistantAfter = now + USER_PRIORITY_MS;
                unconfirmedAssistant = null;
                pending = null;
            }
            return;
        }
        advance(now);
        if (interrupted && !userBoundary) {
            unconfirmedAssistant = incoming;
            retire(incoming.text);
            return;
        }
        if (!interrupted && now >= retiredUntil) retired.clear();
        if (isRetired(incoming.text)) {
            retire(incoming.text);
            return;
        }
        if (interrupted && now < showAssistantAfter) {
            pending = incoming;
            return;
        }
        showAssistant(incoming, now);
    }

    void advance(long now) {
        if (interrupted && !userBoundary && now >= fallbackAt) {
            // A local detector can fire on a transient. With no evidence of a
            // user turn, re-open captions for the continuing reply.
            interrupted = false;
            retired.clear();
            if (unconfirmedAssistant != null) showAssistant(unconfirmedAssistant, now);
            unconfirmedAssistant = null;
        }
        if (pending != null && now >= showAssistantAfter) showAssistant(pending, now);
    }

    Caption visible() { return visible; }

    boolean current(long expected) { return generation == expected; }

    long nextUpdateAt() {
        if (interrupted && !userBoundary) return fallbackAt;
        return pending == null ? Long.MAX_VALUE : showAssistantAfter;
    }

    private void showAssistant(Caption caption, long now) {
        visible = caption;
        pending = null;
        lastAssistant = caption.text;
        if (interrupted) retiredUntil = now + RETIRED_TAIL_MS;
        interrupted = false;
    }

    private void retire(String text) {
        if (text.isEmpty()) return;
        retired.remove(text);
        if (retired.size() == MAX_RETIRED) retired.removeFirst();
        retired.addLast(text);
    }

    private boolean isRetired(String text) {
        for (String previous : retired) {
            if (text.equals(previous)) return true;
            int shared = Math.min(text.length(), previous.length());
            int minimumPrefix = Character.UnicodeScript.of(previous.codePointAt(0)) == Character.UnicodeScript.HAN
                    ? 4 : 8;
            if (shared >= minimumPrefix && (text.startsWith(previous) || previous.startsWith(text))) return true;
            if (shared < 8) continue;
            // The daemon retains only the tail when a cumulative caption grows.
            for (int overlap = shared; overlap >= Math.max(8, shared / 2); overlap--) {
                if (previous.regionMatches(previous.length() - overlap, text, 0, overlap)
                        || text.regionMatches(text.length() - overlap, previous, 0, overlap)) return true;
            }
        }
        return false;
    }
}
