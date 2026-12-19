package ai.agentos.console;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.widget.Toast;
import java.util.*;
import java.util.regex.Pattern;

/** Speaks only newly published, public agent messages. Never reads screen text or raw tool data. */
final class SpeechGuide {
    private static final Pattern PRIVATE = Pattern.compile(
        "(?i)auth\\.openai\\.com|\\b(?:sk-|sess-|bearer\\s)|(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|password|device[_ -]?code)|验证码|密码|密钥|口令|\\b[A-Z0-9]{4,6}-[A-Z0-9]{4,6}\\b");
    private static SpeechGuide instance;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech local;
    private boolean ready;
    private String waiting;
    private long previousAction;
    private String lastLabel = "";
    private final Set<String> spoken = new LinkedHashSet<>();
    private boolean initialized;
    private boolean tracking;
    private long generation;

    SpeechGuide(Context context) {
        this.context = context.getApplicationContext();
        instance = this;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("speech_guide", Context.MODE_PRIVATE);
    }

    static int mode(Context c) { return prefs(c).getInt("mode", 0); }
    static void configure(Context c, int value) {
        stopPlayback();
        prefs(c).edit().putInt("mode", value).apply();
        if (VoiceSessionService.isRealtimeActive()) {
            VoiceSessionService.setRealtimePlaybackEnabled(value > 0);
        } else if (VoiceSessionService.isRunning() && !VoiceSessionService.isHoldToTalk()
                && VoiceSessionService.speakerEnabled() != (value > 0)) VoiceSessionService.toggleSpeaker(c);
    }

    static void preview(Context ctx) {
        if (instance == null || VoiceSessionService.isRunning()) {
            Toast.makeText(ctx, "请在无障碍已开启、语音会话已结束时试听", Toast.LENGTH_SHORT).show();
            return;
        }
        instance.say("你好，我是你的语音助手。你可以按住悬浮球告诉我接下来要做什么。", true);
    }

    static void stopPlayback() {
        if (instance != null) {
            instance.generation++;
            instance.waiting = null;
            if (instance.local != null) instance.local.stop();
        }
    }

    void close() {
        if (instance != this) return;
        stopPlayback();
        if (local != null) local.shutdown();
        instance = null;
    }

    private static String phrase(String original) {
        if (PRIVATE.matcher(original).find()) return "";
        String s = original.replaceAll("(?s)```.*?```", " ")
                .replaceAll("https?://\\S+", "链接")
                .replaceAll("[#*`_>|]+", " ").replaceAll("\\s+", " ").trim();
        if (s.length() > 600) {
            int boundary = s.lastIndexOf('。', 560);
            s = s.substring(0, boundary >= 180 ? boundary + 1 : 540) + "其余内容可以在对话里查看。";
        }
        return s;
    }

    void update(String state, List<ConversationHistory.Entry> entries) {
        boolean task = "RUNNING task".equals(state);
        boolean done = "DONE task".equals(state);
        boolean fresh = initialized && (task || (tracking && done));
        initialized = true;
        if (tracking && (state.startsWith("STOP") || state.equals("ERROR"))) stopPlayback();
        tracking = task;
        int mode = mode(context);
        if (VoiceSessionService.speakerEnabled() && mode == 0) mode = 1;
        String answer = "", progress = "", action = "";
        for (ConversationHistory.Entry e : entries) {
            if (!e.status.equals("completed")) continue;
            if (!spoken.add(e.key) || !fresh || mode == 0) continue;
            if (e.role.equals("assistant")) answer = phrase(e.text);
            if (mode == 2 && e.role.equals("progress") && !e.text.equals("处理完成")
                    && !e.text.startsWith("已将调整")) progress = phrase(e.text);
            if (mode == 2 && e.role.equals("tool")) {
                switch (e.text) {
                    case "点击界面": action = "我来点开看看。"; break;
                    case "滑动界面": action = "我再滑动一下。"; break;
                    case "等待用户确认": action = "这一步需要你来确认。"; break;
                    default: break;
                }
            }
        }
        if (spoken.size() > 400) {
            spoken.clear();
            for (ConversationHistory.Entry e : entries) if (e.status.equals("completed")) spoken.add(e.key);
        }
        if (!answer.isEmpty()) {
            lastLabel = "";
            say(answer, true);
        } else if (task && mode == 2) {
            String label = !progress.isEmpty() ? progress : action;
            long now = SystemClock.elapsedRealtime();
            if (!label.isEmpty() && !label.equals(lastLabel) && now - previousAction > 6500) {
                previousAction = now;
                lastLabel = label;
                say(label, false);
            }
        }
    }

    private void say(String text, boolean finalReply) {
        if (VoiceSessionService.isRealtimeActive()) return;
        if (VoiceSessionService.isRunning()) {
            if (VoiceSessionService.isHoldToTalk() || !VoiceSessionService.speakerEnabled()) return;
            if (finalReply && VoiceSessionService.isSpeaking()) VoiceSessionService.interruptSpeech(context);
            final long token = ++generation;
            main.postDelayed(() -> {
                if (instance == this && generation == token && VoiceSessionService.isRunning())
                    VoiceSessionService.speakFeedback(text);
            }, finalReply ? 180 : 0);
            return;
        }
        waiting = text;
        if (local == null) {
            local = new TextToSpeech(context, code -> main.post(() -> {
                if (instance != this || local == null) return;
                if (code != TextToSpeech.SUCCESS || !selectOfflineVoice(local)) {
                    Toast.makeText(context, "没有可用的离线普通话声音，请检查语言包", Toast.LENGTH_LONG).show();
                    local.shutdown(); local = null; waiting = null; return;
                }
                local.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                ready = true;
                playLocal();
            }));
        } else if (ready) playLocal();
    }

    static float rateFor(String text) {
        int length = text.codePointCount(0, text.length());
        return 1f + Math.max(0, Math.min(240, length - 40)) / 1200f;
    }

    private static int priority(Voice voice) {
        switch (voice.getName()) {
            case "cmn-cn-x-cce-local": return 0;
            case "cmn-cn-x-ssa-local": return 1;
            case "cmn-cn-x-ccd-local": return 2;
            default: return 3;
        }
    }

    static boolean selectOfflineVoice(TextToSpeech engine) {
        Set<Voice> voices = engine.getVoices();
        if (voices == null) return false;
        List<Voice> candidates = new ArrayList<>();
        for (Voice voice : voices) {
            Locale locale = voice.getLocale();
            String name = voice.getName().toLowerCase(Locale.ROOT);
            if (!Arrays.asList("zh", "cmn").contains(locale.getLanguage()) || !"CN".equals(locale.getCountry())
                    || voice.isNetworkConnectionRequired() || name.contains("network") || name.contains("server")
                    || name.contains("legacysetlanguagevoice")
                    || (voice.getFeatures() != null && voice.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))) continue;
            candidates.add(voice);
        }
        candidates.sort(Comparator.comparingInt(SpeechGuide::priority)
                .thenComparing(Comparator.comparingInt(Voice::getQuality).reversed()).thenComparing(Voice::getName));
        for (Voice voice : candidates) {
            try {
                if (engine.setVoice(voice) == TextToSpeech.SUCCESS) return true;
            } catch (RuntimeException ignored) {
                // A stale voice entry should not prevent trying the remaining local voices.
            }
        }
        return false;
    }

    private void playLocal() {
        if (waiting == null || VoiceSessionService.isRunning()) return;
        local.setSpeechRate(rateFor(waiting));
        local.speak(waiting, TextToSpeech.QUEUE_FLUSH, null, "guide-" + (++generation));
        waiting = null;
    }
}
