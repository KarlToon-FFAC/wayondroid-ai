package ai.agentos.console;

import java.util.ArrayDeque;

/** Orders streaming captions across normal handoffs and interruptions, independently of playback. */
final class RealtimeCaptionPriority {
    static final long NORMAL_HANDOFF_MS = 240;
    static final long USER_PRIORITY_MS = 600;
    static final long NO_USER_FALLBACK_MS = 2_200;
    private static final long ACK_PRIORITY_MS = 300;
    private static final long LEGACY_REVISION_MS = 2_000;
    private static final long RETIRED_TAIL_MS = 5_000;
    private static final int MAX_RETIRED = 6;

    static final class Caption {
        final boolean user;
        final String text;
        final long utterance; // Monotonic across both speakers, or 0 for the original protocol.

        Caption(boolean user, String text) {
            this(user, text, 0);
        }

        Caption(boolean user, String text, long utterance) {
            this.user = user;
            this.text = text;
            this.utterance = utterance;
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
    private Caption lastUser;
    private Caption lastAssistant;
    private long legacyRevisionUntil;

    void interrupt(long nextGeneration, long now) {
        if (nextGeneration <= generation) return;
        generation = nextGeneration;
        interrupted = true;
        userBoundary = false;
        showAssistantAfter = 0;
        fallbackAt = now + NO_USER_FALLBACK_MS;
        pending = null;
        unconfirmedAssistant = null;
        if (lastAssistant != null) retire(lastAssistant.text);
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
        offer(nextGeneration, incoming, now, false);
    }

    void offer(long nextGeneration, Caption incoming, long now, boolean waitForPlayback) {
        interrupt(nextGeneration, now);
        if (nextGeneration != generation) return;
        // If the main thread was busy, honor the original handoff deadline
        // before accepting any more revisions of that user utterance.
        if (pending != null) advance(now);
        if (incoming.user) {
            if (isLateUser(incoming, now)) return;
            // A new question supersedes an earlier queued answer. A final
            // correction of the question that produced it has a lower ID.
            if (pending != null && pending.utterance > 0 && incoming.utterance > pending.utterance) {
                pending = null;
            }
            if (visible != null && !visible.user) {
                retire(visible.text);
                retiredUntil = now + RETIRED_TAIL_MS;
            }
            lastUser = incoming;
            visible = incoming;
            // Once a reply is queued, a late final can refine the user line
            // but must neither discard the reply nor push the deadline back.
            if (pending == null) showAssistantAfter = now + (interrupted ? USER_PRIORITY_MS : NORMAL_HANDOFF_MS);
            if (interrupted) {
                userBoundary = true;
                unconfirmedAssistant = null;
            }
            return;
        }
        advance(now);
        if (incoming.utterance > 0 && lastUser != null && incoming.utterance < lastUser.utterance) return;
        if (interrupted && !userBoundary) {
            unconfirmedAssistant = incoming;
            retire(incoming.text);
            return;
        }
        if (!interrupted && now >= retiredUntil) retired.clear();
        if (incoming.utterance > 0 && lastAssistant != null && lastAssistant.utterance > 0) {
            if (incoming.utterance < lastAssistant.utterance) return;
            if (incoming.utterance == lastAssistant.utterance && pending == null
                    && (interrupted || visible != null && visible.user)) return;
        } else if (isRetired(incoming.text)) {
            retire(incoming.text);
            return;
        }
        // Text may lead the first audible packet. Coalesce only the start
        // of the answer, and never wait indefinitely for missing audio.
        if (waitForPlayback && pending == null && (visible == null || visible.user)) {
            showAssistantAfter = Math.max(showAssistantAfter, now + NORMAL_HANDOFF_MS);
        }
        if (now < showAssistantAfter) {
            lastAssistant = incoming;
            pending = incoming;
            return;
        }
        showAssistant(incoming, now);
    }

    void playbackStarted(long expectedGeneration, long now) {
        if (generation != expectedGeneration || interrupted && !userBoundary) return;
        showAssistantAfter = now;
        if (pending != null) {
            showAssistant(pending, now);
        } else if (visible != null && visible.user) {
            // The audio won the race. Do not label a spoken reply with
            // the preceding question while waiting for the first delta.
            visible = null;
        }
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
        if (visible != null && visible.user) legacyRevisionUntil = now + LEGACY_REVISION_MS;
        visible = caption;
        pending = null;
        lastAssistant = caption;
        if (interrupted) retiredUntil = now + RETIRED_TAIL_MS;
        interrupted = false;
    }

    private boolean isLateUser(Caption incoming, long now) {
        if (incoming.utterance > 0 && lastAssistant != null && incoming.utterance < lastAssistant.utterance
                && (pending == null || lastUser == null || incoming.utterance != lastUser.utterance)) return true;
        if (lastUser == null) return false;
        if (incoming.utterance > 0 && lastUser.utterance > 0) {
            return incoming.utterance < lastUser.utterance
                    || incoming.utterance == lastUser.utterance && visible != lastUser;
        }
        if (interrupted || visible == null || visible.user || now >= legacyRevisionUntil) return false;
        // Older daemons only send cumulative text. Limit this heuristic to
        // the handoff so an explicit interruption or a later repeat still works.
        String previous = lastUser.text.replaceAll("[\\p{P}\\s]+", "");
        String next = incoming.text.replaceAll("[\\p{P}\\s]+", "");
        return !previous.isEmpty() && !next.isEmpty()
                && (previous.startsWith(next) || next.startsWith(previous));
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
