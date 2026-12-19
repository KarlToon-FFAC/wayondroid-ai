package ai.agentos.console;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified AgentOS in-app configuration persisted in SharedPreferences and mirrored to
 * {@code agentos-config.json} inside AgentOS's own files directory.
 */
final class AgentOsConfig {
    static final String FILE_NAME = "agentos-config.json";
    static final int SPEECH_OFF = 0;
    static final int SPEECH_REPLIES = 1;
    static final int SPEECH_ACTIONS_AND_REPLIES = 2;

    private static final String PREFS = "agentos_config";
    private static final String KEY_DEFAULT_MODE = "default_conversation_mode";
    private static final String KEY_UPDATED_AT = "updated_at_ms";
    private static final String CONSOLE_PREFS = "ConsoleActivity";
    private static final String KEY_ENGLISH = "english";

        private static final Pattern STRING_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"");
        private static final Pattern BOOL_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false)");
        private static final Pattern LONG_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)");

    enum ConversationMode {
        FREE_TALK("free_talk"),
        PUSH_TO_TALK("push_to_talk");

        final String wire;

        ConversationMode(String wire) {
            this.wire = wire;
        }

        static ConversationMode fromWire(String raw) {
            if (raw != null && "push_to_talk".equalsIgnoreCase(raw.trim())) {
                return PUSH_TO_TALK;
            }
            return FREE_TALK;
        }
    }

    static final class Snapshot {
        final int version;
        final ConversationMode defaultConversationMode;
        final boolean cloudRealtimeVoice;
        final int speechMode;
        final boolean englishUi;
        final long updatedAtMs;

        Snapshot(int version, ConversationMode defaultConversationMode, boolean cloudRealtimeVoice,
                 int speechMode, boolean englishUi, long updatedAtMs) {
            this.version = version > 0 ? version : 1;
            this.defaultConversationMode = defaultConversationMode == null
                    ? ConversationMode.FREE_TALK : defaultConversationMode;
            this.cloudRealtimeVoice = cloudRealtimeVoice;
            this.speechMode = clampSpeechMode(speechMode);
            this.englishUi = englishUi;
            this.updatedAtMs = Math.max(0L, updatedAtMs);
        }

        static Snapshot defaults() {
            return new Snapshot(1, ConversationMode.FREE_TALK, false, SPEECH_OFF, false, 0L);
        }

        Snapshot withDefaultConversationMode(ConversationMode mode, long nowMs) {
            return new Snapshot(version, mode, cloudRealtimeVoice, speechMode, englishUi, nowMs);
        }

        Snapshot withCloudRealtimeVoice(boolean enabled, long nowMs) {
            return new Snapshot(version, defaultConversationMode, enabled, speechMode, englishUi, nowMs);
        }

        Snapshot withSpeechMode(int mode, long nowMs) {
            return new Snapshot(version, defaultConversationMode, cloudRealtimeVoice, mode, englishUi, nowMs);
        }

        Snapshot withEnglishUi(boolean english, long nowMs) {
            return new Snapshot(version, defaultConversationMode, cloudRealtimeVoice, speechMode, english, nowMs);
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Snapshot)) return false;
            Snapshot that = (Snapshot) other;
            return version == that.version
                    && defaultConversationMode == that.defaultConversationMode
                    && cloudRealtimeVoice == that.cloudRealtimeVoice
                    && speechMode == that.speechMode
                    && englishUi == that.englishUi
                    && updatedAtMs == that.updatedAtMs;
        }

        @Override public int hashCode() {
            return Objects.hash(version, defaultConversationMode, cloudRealtimeVoice, speechMode, englishUi, updatedAtMs);
        }
    }

    private AgentOsConfig() { }

    static int clampSpeechMode(int mode) {
        return Math.max(SPEECH_OFF, Math.min(SPEECH_ACTIONS_AND_REPLIES, mode));
    }

    static Snapshot parseJson(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Snapshot.defaults();
        int version = 1;
        ConversationMode mode = ConversationMode.FREE_TALK;
        boolean cloudRealtime = false;
        int speechMode = SPEECH_OFF;
        boolean englishUi = false;
        long updatedAtMs = 0L;

        Matcher sm = STRING_FIELD.matcher(raw);
        while (sm.find()) {
            if ("defaultConversationMode".equals(sm.group(1))) {
                mode = ConversationMode.fromWire(sm.group(2));
            }
        }
        Matcher bm = BOOL_FIELD.matcher(raw);
        while (bm.find()) {
            String key = bm.group(1);
            boolean val = "true".equals(bm.group(2));
            if ("cloudRealtimeVoice".equals(key)) cloudRealtime = val;
            else if ("englishUi".equals(key)) englishUi = val;
        }
        Matcher lm = LONG_FIELD.matcher(raw);
        while (lm.find()) {
            String key = lm.group(1);
            long val;
            try {
                val = Long.parseLong(lm.group(2));
            } catch (NumberFormatException ignored) {
                continue;
            }
            if ("version".equals(key)) version = (int) val;
            else if ("speechMode".equals(key)) speechMode = (int) val;
            else if ("updatedAtMs".equals(key)) updatedAtMs = val;
        }
        return new Snapshot(version, mode, cloudRealtime, speechMode, englishUi, updatedAtMs);
    }

    static String toJson(Snapshot snapshot) {
        Snapshot s = snapshot == null ? Snapshot.defaults() : snapshot;
        return "{\n"
                + "  \"version\": " + s.version + ",\n"
                + "  \"defaultConversationMode\": \"" + s.defaultConversationMode.wire + "\",\n"
                + "  \"cloudRealtimeVoice\": " + s.cloudRealtimeVoice + ",\n"
                + "  \"speechMode\": " + s.speechMode + ",\n"
                + "  \"englishUi\": " + s.englishUi + ",\n"
                + "  \"updatedAtMs\": " + s.updatedAtMs + "\n"
                + "}\n";
    }

    static ConversationMode defaultConversationMode(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return ConversationMode.fromWire(prefs.getString(KEY_DEFAULT_MODE, ConversationMode.FREE_TALK.wire));
    }

    static boolean englishUi(Context context) {
        return context.getSharedPreferences(CONSOLE_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENGLISH, false);
    }

    static Snapshot load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ConversationMode mode = ConversationMode.fromWire(
                prefs.getString(KEY_DEFAULT_MODE, ConversationMode.FREE_TALK.wire));
        long updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L);
        return new Snapshot(
                1,
                mode,
                RealtimeAudio.enabled(context),
                SpeechGuide.mode(context),
                englishUi(context),
                updatedAt
        );
    }

    static Snapshot save(Context context, ConversationMode mode, boolean cloudRealtime,
                         int speechMode, boolean englishUi) {
        ConversationMode resolved = mode == null ? ConversationMode.FREE_TALK : mode;
        int clampedSpeech = clampSpeechMode(speechMode);
        long now = System.currentTimeMillis();
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DEFAULT_MODE, resolved.wire)
                .putLong(KEY_UPDATED_AT, now)
                .apply();
        RealtimeAudio.setEnabled(context, cloudRealtime);
        SpeechGuide.configure(context, clampedSpeech);
        context.getSharedPreferences(CONSOLE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENGLISH, englishUi)
                .apply();
        if (!cloudRealtime && VoiceSessionService.isRealtimeActive()) {
            VoiceSessionService.end(context);
        }
        Snapshot snapshot = new Snapshot(1, resolved, cloudRealtime, clampedSpeech, englishUi, now);
        File target = new File(context.getFilesDir(), FILE_NAME);
        try {
            AgentFiles.publish(target, toJson(snapshot).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
        return snapshot;
    }

    static Snapshot setDefaultConversationMode(Context context, ConversationMode mode) {
        Snapshot current = load(context);
        return save(context, mode, current.cloudRealtimeVoice, current.speechMode, current.englishUi);
    }

    static Snapshot setCloudRealtimeVoice(Context context, boolean enabled) {
        Snapshot current = load(context);
        return save(context, current.defaultConversationMode, enabled, current.speechMode, current.englishUi);
    }

    static Snapshot setSpeechMode(Context context, int speechMode) {
        Snapshot current = load(context);
        return save(context, current.defaultConversationMode, current.cloudRealtimeVoice, speechMode, current.englishUi);
    }

    static Snapshot setEnglishUi(Context context, boolean englishUi) {
        Snapshot current = load(context);
        return save(context, current.defaultConversationMode, current.cloudRealtimeVoice, current.speechMode, englishUi);
    }
}
