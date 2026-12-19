package ai.agentos.console;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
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
    private static final String GOOGLE_TTS_PACKAGE = "com.google.android.tts";
    private static final Pattern PRIVATE = Pattern.compile(
        "(?i)auth\\.openai\\.com|\\b(?:sk-|sess-|bearer\\s)|(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|password|device[_ -]?code)|验证码|密码|密钥|口令|\\b[A-Z0-9]{4,6}-[A-Z0-9]{4,6}\\b");
    private static final List<Locale> MANDARIN_LOCALES = Collections.unmodifiableList(Arrays.asList(
        Locale.SIMPLIFIED_CHINESE,
        Locale.forLanguageTag("cmn-CN"),
        Locale.forLanguageTag("zh-Hans-CN"),
        Locale.CHINESE
    ));

    private static SpeechGuide instance;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech local;
    private boolean ready;
    private String waiting;
    private long previousAction;
    private String lastLabel = "";
    private final Set<String> spoken = new LinkedHashSet<>();
    private final Set<String> triedEngines = new LinkedHashSet<>();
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
        local = null;
        ready = false;
        triedEngines.clear();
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
            triedEngines.clear();
            initLocalEngine(null);
        } else if (ready) {
            playLocal();
        }
    }

    private void initLocalEngine(String enginePackage) {
        ready = false;
        if (enginePackage != null) triedEngines.add(enginePackage);
        TextToSpeech.OnInitListener listener = code -> main.post(() -> {
            if (instance != this || local == null) return;
            String activeDefault = safeDefaultEngine(local);
            if (enginePackage == null && activeDefault != null && !activeDefault.isEmpty()) {
                triedEngines.add(activeDefault);
            }
            if (code == TextToSpeech.SUCCESS && selectOfflineVoice(local)) {
                local.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                ready = true;
                playLocal();
                return;
            }
            String nextEngine = nextFallbackEngine(context, local, triedEngines);
            local.shutdown();
            local = null;
            if (nextEngine != null) {
                initLocalEngine(nextEngine);
                return;
            }
            Toast.makeText(context, "没有可用的中文语音播报引擎，请检查系统文字转语音设置", Toast.LENGTH_LONG).show();
            waiting = null;
        });
        local = enginePackage == null
                ? new TextToSpeech(context, listener)
                : new TextToSpeech(context, listener, enginePackage);
    }

    static float rateFor(String text) {
        int length = text.codePointCount(0, text.length());
        return 1f + Math.max(0, Math.min(240, length - 40)) / 1200f;
    }

    static boolean isChineseLocale(Locale locale) {
        if (locale == null) return false;
        String language = locale.getLanguage().toLowerCase(Locale.ROOT);
        if ("zh".equals(language) || "cmn".equals(language) || "zho".equals(language)) return true;
        String tag = locale.toLanguageTag().toLowerCase(Locale.ROOT);
        return tag.startsWith("zh-") || tag.equals("zh") || tag.startsWith("cmn-") || tag.equals("cmn");
    }

    static boolean isMainlandMandarin(Locale locale, String voiceName) {
        if (!isChineseLocale(locale)) return false;
        String country = locale.getCountry().toUpperCase(Locale.ROOT);
        String script = locale.getScript().toLowerCase(Locale.ROOT);
        String name = voiceName == null ? "" : voiceName.toLowerCase(Locale.ROOT);
        if ("CN".equals(country) || "CHN".equals(country)) return true;
        if (country.isEmpty()) {
            return !"hant".equals(script) && !name.contains("tw") && !name.contains("hk") && !name.contains("yue");
        }
        return false;
    }

    /**
     * Classifies a Chinese TTS voice candidate into priority tiers:
     * 0 = preferred offline Mainland Mandarin, 1 = other offline Mainland Mandarin,
     * 2 = other offline Chinese (including legacy/regional), 3 = online/network Chinese fallback,
     * -1 = unusable (non-Chinese or explicitly marked not installed).
     */
    static int classifyVoiceTier(Locale locale, String voiceName, boolean networkRequired, Set<String> features) {
        if (!isChineseLocale(locale)) return -1;
        if (features != null && features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) return -1;
        String name = voiceName == null ? "" : voiceName.toLowerCase(Locale.ROOT);
        boolean online = networkRequired || name.contains("network") || name.contains("server");
        if (online) return 3;
        boolean legacy = name.contains("legacysetlanguagevoice");
        boolean mainland = isMainlandMandarin(locale, name);
        if (mainland && !legacy) {
            return preferredNameRank(name) < 3 ? 0 : 1;
        }
        return 2;
    }

    static int preferredNameRank(String voiceName) {
        if (voiceName == null) return 3;
        switch (voiceName.toLowerCase(Locale.ROOT)) {
            case "cmn-cn-x-cce-local": return 0;
            case "cmn-cn-x-ssa-local": return 1;
            case "cmn-cn-x-ccd-local": return 2;
            default: return 3;
        }
    }

    static boolean selectOfflineVoice(TextToSpeech engine) {
        List<Voice> offlineCandidates = new ArrayList<>();
        List<Voice> onlineCandidates = new ArrayList<>();
        Set<Voice> voices = null;
        try {
            voices = engine.getVoices();
        } catch (RuntimeException ignored) {
            // Some engines throw before voice catalogs finish loading; fall back to setLanguage.
        }
        if (voices != null) {
            for (Voice voice : voices) {
                if (voice == null) continue;
                int tier = classifyVoiceTier(voice.getLocale(), voice.getName(),
                        voice.isNetworkConnectionRequired(), voice.getFeatures());
                if (tier < 0) continue;
                if (tier <= 2) offlineCandidates.add(voice);
                else onlineCandidates.add(voice);
            }
        }
        Comparator<Voice> order = Comparator
                .comparingInt((Voice v) -> classifyVoiceTier(v.getLocale(), v.getName(),
                        v.isNetworkConnectionRequired(), v.getFeatures()))
                .thenComparingInt(v -> preferredNameRank(v.getName()))
                .thenComparing(Comparator.comparingInt(Voice::getQuality).reversed())
                .thenComparing(Voice::getName);
        offlineCandidates.sort(order);
        if (applyFirstVoice(engine, offlineCandidates)) return true;

        // Fallback to setLanguage() when getVoices() is empty, delayed, or only exposes language-level packs.
        for (Locale locale : MANDARIN_LOCALES) {
            try {
                int availability = engine.setLanguage(locale);
                if (availability >= TextToSpeech.LANG_AVAILABLE) return true;
            } catch (RuntimeException ignored) {
                // Try the next Mandarin locale tag.
            }
        }

        onlineCandidates.sort(order);
        return applyFirstVoice(engine, onlineCandidates);
    }

    private static boolean applyFirstVoice(TextToSpeech engine, List<Voice> candidates) {
        for (Voice voice : candidates) {
            try {
                if (engine.setVoice(voice) == TextToSpeech.SUCCESS) return true;
            } catch (RuntimeException ignored) {
                // A stale voice entry should not prevent trying the remaining voices.
            }
        }
        return false;
    }

    static String safeDefaultEngine(TextToSpeech engine) {
        try {
            return engine == null ? null : engine.getDefaultEngine();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static String nextFallbackEngine(Context context, TextToSpeech current, Set<String> tried) {
        LinkedHashSet<String> available = new LinkedHashSet<>();
        if (current != null) {
            try {
                List<TextToSpeech.EngineInfo> engines = current.getEngines();
                if (engines != null) {
                    for (TextToSpeech.EngineInfo info : engines) {
                        if (info != null && info.name != null && !info.name.isEmpty()) available.add(info.name);
                    }
                }
            } catch (RuntimeException ignored) {
                // Fall back to PackageManager query below.
            }
        }
        PackageManager pm = context.getPackageManager();
        List<ResolveInfo> services = pm.queryIntentServices(
                new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
        if (services != null) {
            for (ResolveInfo info : services) {
                if (info != null && info.serviceInfo != null && info.serviceInfo.packageName != null) {
                    available.add(info.serviceInfo.packageName);
                }
            }
        }
        if (available.contains(GOOGLE_TTS_PACKAGE) && !tried.contains(GOOGLE_TTS_PACKAGE)) {
            return GOOGLE_TTS_PACKAGE;
        }
        for (String pkg : available) {
            if (!tried.contains(pkg)) return pkg;
        }
        return null;
    }

    private void playLocal() {
        if (waiting == null || VoiceSessionService.isRunning()) return;
        local.setSpeechRate(rateFor(waiting));
        local.speak(waiting, TextToSpeech.QUEUE_FLUSH, null, "guide-" + (++generation));
        waiting = null;
    }
}
