package ai.agentos.console;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared AgentOS configuration persisted in SharedPreferences and mirrored to
 * {@code agentos-config.json} inside the AgentOS files directory for live host <-> guest sync.
 */
final class AgentOsConfig {
    static final String FILE_NAME = "agentos-config.json";
    private static final String PREFS = "agentos_config";
    private static final String KEY_DEFAULT_MODE = "default_conversation_mode";
    private static final String KEY_UPDATED_AT = "updated_at_ms";

    private static final Pattern STRING_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern BOOL_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false)");
    private static final Pattern LONG_FIELD = Pattern.compile("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)");

    private static long lastObservedMtime = -1L;
    private static long lastAppliedUpdatedAt = -1L;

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
            this.speechMode = Math.max(0, Math.min(2, speechMode));
            this.englishUi = englishUi;
            this.updatedAtMs = Math.max(0L, updatedAtMs);
        }

        static Snapshot defaults() {
            return new Snapshot(1, ConversationMode.FREE_TALK, false, 0, false, 0L);
        }
    }

    private AgentOsConfig() { }

    static Snapshot parseJson(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Snapshot.defaults();
        int version = 1;
        ConversationMode mode = ConversationMode.FREE_TALK;
        boolean cloudRealtime = false;
        int speechMode = 0;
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
        syncIfChanged(context);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return ConversationMode.fromWire(prefs.getString(KEY_DEFAULT_MODE, ConversationMode.FREE_TALK.wire));
    }

    static void setDefaultConversationMode(Context context, ConversationMode mode) {
        ConversationMode resolved = mode == null ? ConversationMode.FREE_TALK : mode;
        saveFromGuest(
                context,
                resolved,
                RealtimeAudio.enabled(context),
                SpeechGuide.mode(context),
                context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE).getBoolean("english", false)
        );
    }

    static void saveFromGuest(Context context, ConversationMode mode, boolean cloudRealtime,
                              int speechMode, boolean englishUi) {
        ConversationMode resolved = mode == null ? ConversationMode.FREE_TALK : mode;
        int clampedSpeech = Math.max(0, Math.min(2, speechMode));
        long now = System.currentTimeMillis();
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DEFAULT_MODE, resolved.wire)
                .putLong(KEY_UPDATED_AT, now)
                .apply();
        RealtimeAudio.setEnabled(context, cloudRealtime);
        SpeechGuide.configure(context, clampedSpeech);
        context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("english", englishUi)
                .apply();
        if (!cloudRealtime && VoiceSessionService.isRealtimeActive()) {
            VoiceSessionService.end(context);
        }
        Snapshot snapshot = new Snapshot(1, resolved, cloudRealtime, clampedSpeech, englishUi, now);
        File target = new File(context.getFilesDir(), FILE_NAME);
        try {
            AgentFiles.publish(target, toJson(snapshot).getBytes(StandardCharsets.UTF_8));
            lastObservedMtime = target.lastModified();
            lastAppliedUpdatedAt = now;
        } catch (IOException ignored) { }
    }

    /**
     * Checks {@code agentos-config.json} for host-published updates and applies them live.
     * Safe to call from polling loops (stat-cached by mtime).
     */
    static boolean syncIfChanged(Context context) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.isFile()) return false;
        long mtime = file.lastModified();
        if (mtime == lastObservedMtime) return false;
        lastObservedMtime = mtime;
        try {
            if (file.length() > 16 * 1024 || Files.isSymbolicLink(file.toPath())) return false;
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Snapshot snapshot = parseJson(raw);
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long localUpdated = Math.max(lastAppliedUpdatedAt, prefs.getLong(KEY_UPDATED_AT, 0L));
            if (snapshot.updatedAtMs > 0L && snapshot.updatedAtMs < localUpdated) {
                return false;
            }
            prefs.edit()
                    .putString(KEY_DEFAULT_MODE, snapshot.defaultConversationMode.wire)
                    .putLong(KEY_UPDATED_AT, snapshot.updatedAtMs)
                    .apply();
            boolean prevRealtime = RealtimeAudio.enabled(context);
            if (prevRealtime != snapshot.cloudRealtimeVoice) {
                RealtimeAudio.setEnabled(context, snapshot.cloudRealtimeVoice);
                if (!snapshot.cloudRealtimeVoice && VoiceSessionService.isRealtimeActive()) {
                    VoiceSessionService.end(context);
                }
            }
            if (SpeechGuide.mode(context) != snapshot.speechMode) {
                SpeechGuide.configure(context, snapshot.speechMode);
            }
            SharedPreferences consolePrefs = context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE);
            if (consolePrefs.getBoolean("english", false) != snapshot.englishUi) {
                consolePrefs.edit().putBoolean("english", snapshot.englishUi).apply();
            }
            lastAppliedUpdatedAt = snapshot.updatedAtMs;
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }
}
