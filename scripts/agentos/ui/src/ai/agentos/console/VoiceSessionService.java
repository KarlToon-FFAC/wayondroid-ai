package ai.agentos.console;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VoiceSessionService extends Service implements FloatingVoice.Listener, RealtimeAudio.Listener {
    private static final String CHANNEL = "agentos_voice_session";
    private static final int NOTIFICATION_ID = 81;
    private static final String START = "voice.start";
    private static final String START_HOLD = "voice.start_hold";
    private static final String START_PTT = "voice.start_ptt";
    private static final String PTT_PRESS = "voice.ptt_press";
    private static final String PTT_RELEASE = "voice.ptt_release";
    private static final String PTT_CANCEL = "voice.ptt_cancel";
    private static final String START_GENERATION = "voice.start_generation";
    private static final String MUTE = "voice.mute";
    private static final String END = "voice.end";
    private static final String SPEAKER = "voice.speaker";
    private static final String INTERRUPT = "voice.interrupt";
    private static final long SYSTEM_FINALIZE_MS = 3_000;
    private static final long DELIVERY_LIMIT_MS = 65_000;
    private static final int MAX_PENDING_PHRASES = 32;
    private static final AudioAttributes REPLY_AUDIO = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private static final Set<Runnable> LISTENERS = new LinkedHashSet<>();
    private static final VoiceCaptureStarts STARTS = new VoiceCaptureStarts();
    private static VoiceSessionService service;
    private static boolean running;
    private static boolean holdToTalk;
    private static boolean pushToTalkMode;
    private static boolean pttHolding;
    private static boolean muted;
    private static boolean speaker;
    private static boolean speaking;
    private static String message = "语音会话尚未开始";
    private static String partial = "";
    private static String receipt = "";
    private static int audioLevel = -1;
    private static boolean meterUnavailable;
    private static boolean partialUnavailable;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ArrayDeque<Instruction> pending = new ArrayDeque<>();
    private final Object submissionLock = new Object();
    private final Runnable listen = this::listen;
    private final Runnable flush = this::flush;
    private final Runnable watchReceipt = this::watchReceipt;
    private final Runnable checkVoiceEnd = this::checkVoiceEnd;
    private final Runnable pollVoiceEnd = new Runnable() {
        @Override public void run() {
            checkVoiceEnd();
            if (VoiceSessionService.this.active) main.postDelayed(this, 1000);
        }
    };
    private final Runnable refreshRealtimeCaption = this::refreshRealtimeCaption;
    private final Runnable systemFinalize = () -> finishDrain("");
    private final Runnable deliveryTimeout = () -> finishDelivery("送达未确认，请重试");
    private final VoiceInputSignal inputSignal = new VoiceInputSignal();
    private final Runnable checkInputSignal = this::refreshInputSignal;
    private final Runnable checkMeter = () -> {
        if (this.active && !muted && SystemClock.uptimeMillis() - this.lastMeterAt >= 1400) {
            audioLevel = -1;
            meterUnavailable = true;
            changed();
        }
    };
    private final Runnable meterIdle = () -> {
        this.pendingAudioPeak = 0;
        if (this.active && audioLevel > 0) {
            audioLevel = 0;
            changed();
        }
    };
    private final Runnable checkPartial = () -> {
        if (this.active && !muted && partial.isEmpty()) {
            partialUnavailable = true;
            changed();
        }
    };
    private final AudioDeviceCallback routeChanges = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { checkPlaybackRoute(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { checkPlaybackRoute(); }
    };
    private volatile boolean acceptingInstructions;
    private int submissionEpoch;
    private AgentFiles files;
    private VoiceEndInbox voiceEndInbox;
    private WakeWordService wakeWord;
    private File approval;
    private File receiptFile;
    private FileObserver taskStatusObserver;
    private String taskStatus = "";
    private NotificationManager notifications;
    private AudioManager audio;
    private FloatingVoice recognizer;
    private MandarinStream localStream;
    private RealtimeAudio realtime;
    private RealtimeCaptionPriority captionPriority = new RealtimeCaptionPriority();
    private RealtimeCaptionPriority.Caption realtimeCaption;
    private boolean realtimeReady;
    private boolean offlineDisabled;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean active;
    private boolean writing;
    private boolean drainingRecognition;
    private int latestStartId;
    private int ttsGeneration;
    private int consecutiveErrors;
    private int emptyRounds;
    private int speechSequence;
    private String lastUtterance;
    private String synthesized = "";
    private boolean headsetBargeIn;
    private boolean playbackRound;
    private boolean inputMissing;
    private int pendingAudioPeak;
    private long echoGuardUntil;
    private long lastMeterAt;
    private long sentAt;
    private String latestInstruction = "";
    private String awaitingReceipt = "";

    public static boolean isRunning() { return running; }
    public static boolean isHoldToTalk() { return running && holdToTalk; }
    public static boolean isPushToTalkMode() { return running && pushToTalkMode; }
    public static boolean isPushToTalkHolding() { return running && pushToTalkMode && pttHolding; }
    public static boolean isRealtimeActive() { return service != null && service.realtime != null; }
    static String currentCallId() { return isRealtimeActive() ? service.realtime.callId() : null; }
    static RealtimeCaptionPriority.Caption realtimeCaption() {
        if (service == null || service.realtime == null) return null;
        RealtimeCaptionPriority.Caption caption = service.realtimeCaption;
        if (caption != null && !caption.user
                && !service.captionPriority.current(service.realtime.captionGeneration())) return null;
        return caption;
    }
    static void setRealtimePlaybackEnabled(boolean enabled) {
        if (isRealtimeActive()) {
            service.realtime.setPlaybackEnabled(enabled);
            changed();
        }
    }
    public static boolean isMuted() { return muted; }
    public static boolean speakerEnabled() {
        return isRealtimeActive() ? service.realtime.expectsPlayback() : speaker;
    }
    public static boolean isSpeaking() {
        return speaking || (isRealtimeActive() && service.realtime.playingReply());
    }
    static boolean cloudConnecting() { return isRealtimeActive() && !service.realtimeReady; }
    static boolean microphoneSignalMissing() { return service != null && service.inputMissing; }
    public static String statusMessage() { return message; }
    public static String partialTranscript() { return partial; }
    public static String receiptMessage() { return receipt; }
    public static int audioLevel() { return audioLevel; }
    public static boolean meterUnavailable() { return meterUnavailable; }
    public static boolean partialUnavailable() { return partialUnavailable; }
    public static void addListener(Runnable listener) { LISTENERS.add(listener); }
    public static void removeListener(Runnable listener) { LISTENERS.remove(listener); }

    public static void begin(Context context) {
        if (AgentOsConfig.defaultConversationMode(context) == AgentOsConfig.ConversationMode.PUSH_TO_TALK) {
            beginPushToTalk(context);
        } else {
            requestStart(context, false, false);
        }
    }

    /** Explicitly starts (or switches into) Push-to-Talk conversation mode without modifying default config. */
    public static void beginPushToTalk(Context context) {
        requestStart(context, false, true);
    }

    /** Starts cloud PTT with a qualified press that may end before Android starts the service. */
    static void beginPushToTalkHolding(Context context) {
        STARTS.pressPtt();
        requestStart(context, false, true);
        if (isPushToTalkMode() && isRealtimeActive()) service.setPushToTalkHolding(true, false);
    }

    public static void pressPushToTalk(Context context) {
        if (!running || !pushToTalkMode) return;
        STARTS.pressPtt();
        if (service != null && Looper.myLooper() == Looper.getMainLooper()) {
            service.setPushToTalkHolding(true, false);
        } else {
            send(context, PTT_PRESS);
        }
    }

    public static void releasePushToTalk(Context context, boolean discard) {
        STARTS.releasePtt();
        if (!running || !pushToTalkMode) return;
        if (service != null && Looper.myLooper() == Looper.getMainLooper()) {
            service.setPushToTalkHolding(false, discard);
        } else {
            send(context, discard ? PTT_CANCEL : PTT_RELEASE);
        }
    }

    public static void beginHold(Context context) { requestStart(context, true, false); }

    public static void releaseHold(Context context) {
        if (!STARTS.releaseHold()) return;
        if (service != null && isHoldToTalk()) service.releasePushToTalk();
    }

    private static void requestStart(Context context, boolean hold, boolean pttMode) {
        if (running) {
            if (pttMode && !pushToTalkMode && service != null) {
                service.switchToPushToTalk();
            } else if (hold && !holdToTalk && service != null) {
                STARTS.request(true);
                service.switchToHold();
            }
            return;
        }
        int generation = STARTS.request(hold);
        String action = hold ? START_HOLD : pttMode ? START_PTT : START;
        if (service != null) service.wakeWord.pause();
        try {
            context.startForegroundService(new Intent(context, VoiceSessionService.class)
                    .setAction(action).putExtra(START_GENERATION, generation));
        } catch (RuntimeException failed) {
            STARTS.cancel();
            if (service != null && !service.active) service.restoreWakeWord();
            throw failed;
        }
    }

    public static void toggleMute(Context context) { send(context, MUTE); }
    public static void end(Context context) {
        STARTS.cancel();
        if (service != null && service.active) service.finish("语音会话已结束", false);
    }
    public static void toggleSpeaker(Context context) {
        if (isRealtimeActive()) SpeechGuide.configure(context, speakerEnabled() ? 0 : 1);
        else send(context, SPEAKER);
    }
    public static void interruptSpeech(Context context) { send(context, INTERRUPT); }

    public static boolean speakFeedback(String text) {
        if (service == null || !running || holdToTalk || isRealtimeActive() || !speaker || !service.ttsReady || speaking
                || service.drainingRecognition || text == null || text.trim().isEmpty()) {
            return false;
        }
        service.speak(text);
        return true;
    }

    private static void send(Context context, String action) {
        if (running) {
            context.startService(new Intent(context, VoiceSessionService.class).setAction(action));
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        service = this;
        files = new AgentFiles(getFilesDir());
        voiceEndInbox = new VoiceEndInbox(getFilesDir().toPath());
        approval = new File(getFilesDir(), "approval.request");
        receiptFile = new File(getFilesDir(), "voice-receipt.json");
        notifications = getSystemService(NotificationManager.class);
        wakeWord = new WakeWordService(this);
        audio = getSystemService(AudioManager.class);
        audio.registerAudioDeviceCallback(routeChanges, main);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "AgentOS 语音会话", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        String action = intent == null ? "" : intent.getAction();
        if (WakeWordService.ENABLE.equals(action) || (intent == null && WakeWordService.enabled(this))) {
            if (!WakeWordService.enabled(this)) {
                stopWakeWord();
            } else if (!wakeWord.arm()) {
                pauseWakeWordWithNotice("本地唤醒未能启动。点击重试");
            } else if (!active) {
                restoreWakeWord();
            }
        } else if (WakeWordService.DISABLE.equals(action)) {
            stopWakeWord();
        } else if (START.equals(action) || START_HOLD.equals(action) || START_PTT.equals(action)) {
            boolean hold = START_HOLD.equals(action);
            boolean pttMode = START_PTT.equals(action);
            if (STARTS.accepts(intent.getIntExtra(START_GENERATION, -1), hold)) {
                if (!running) startSession(hold, pttMode, false);
                else if (pttMode && !pushToTalkMode) switchToPushToTalk();
                else if (hold && !holdToTalk) switchToHold();
            } else if (!running) {
                // Finish Android's foreground-start handshake even if the user
                // released before onStartCommand. Do not start recognition.
                if (active || !restoreWakeWord()) {
                    promoteForeground();
                    if (!wakeWord.isArmed()) stopForeground(STOP_FOREGROUND_REMOVE);
                    if (!active) stopSelf(startId);
                }
            }
        } else if (running && PTT_PRESS.equals(action) && pushToTalkMode && STARTS.hasPttPress()) setPushToTalkHolding(true, false);
        else if (running && PTT_RELEASE.equals(action) && pushToTalkMode && !STARTS.hasPttPress()) setPushToTalkHolding(false, false);
        else if (running && PTT_CANCEL.equals(action) && pushToTalkMode && !STARTS.hasPttPress()) setPushToTalkHolding(false, true);
        else if (running && MUTE.equals(action) && !holdToTalk && !pushToTalkMode) setMuted(!muted);
        else if (running && SPEAKER.equals(action) && !holdToTalk && realtime == null) setSpeaker(!speaker);
        else if (running && INTERRUPT.equals(action)) {
            if (realtime != null) realtime.interruptReply();
            else endSpeech();
        }
        else if (active && END.equals(action)) end(this);
        else if (!active && !wakeWord.isArmed()) stopSelf(startId);
        return wakeWord.isArmed() ? START_STICKY : START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        wakeWord.close();
        if (active) release("语音会话已结束");
        if (service == this) service = null;
        audio.unregisterAudioDeviceCallback(routeChanges);
        io.shutdown();
        super.onDestroy();
    }

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            main.removeCallbacks(this);
            java.io.File state = new java.io.File(getFilesDir(), "voice.active");
            if (!running || (realtime == null ? muted : !realtime.wantsHeartbeat())) {
                state.delete();
                if (running && realtime != null) main.postDelayed(this, 1500);
                return;
            }
            try {
                if (!state.exists()) state.createNewFile();
                if (state.setLastModified(System.currentTimeMillis()) && realtime != null) realtime.heartbeatPresent();
            } catch (java.io.IOException ignored) { }
            main.postDelayed(this, 1500);
        }
    };

    static void disableWakeWord() {
        if (service != null) service.stopWakeWord();
    }

    static void pauseWakeForDictation() {
        if (service != null) service.wakeWord.pause();
    }

    static void resumeWakeAfterDictation() {
        if (service != null && !service.active) service.restoreWakeWord();
    }

    void stopWakeWord() {
        wakeWord.disarm();
        if (!active) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(latestStartId);
        }
    }

    void pauseWakeWordWithNotice(String detail) {
        wakeWord.close();
        if (!active) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(latestStartId);
        }
        WakeWordService.showResumeNotification(this, detail);
    }

    void startWakeConversation() {
        if (!active && !running && wakeWord.isArmed()) startSession(false, false, true);
    }

    private boolean restoreWakeWord() {
        if (!wakeWord.isArmed()) return false;
        if (!WakeWordService.available(this) || !promoteForeground(wakeWord.waitingNotification())) {
            pauseWakeWordWithNotice("本地唤醒未能恢复。点击重试");
            return false;
        }
        wakeWord.resume();
        return true;
    }

    private void startSession(boolean hold, boolean pttMode, boolean fromWakeWord) {
        wakeWord.pause();
        if (fromWakeWord && !WakeWordService.available(this)) {
            pauseWakeWordWithNotice("本地唤醒未能继续。点击重试");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finish("请先允许 AgentOS 使用麦克风", true);
            return;
        }
        if (!promoteForeground()) {
            finish("无法启动语音会话。请在内嵌系统的前台打开 AgentOS，并检查麦克风授权。", true);
            return;
        }
        voiceEndInbox.arm(System.currentTimeMillis());
        active = true;
        acceptingInstructions = true;
        running = true;
        holdToTalk = hold;
        pushToTalkMode = pttMode;
        pttHolding = false;
        muted = pttMode;
        if (!hold && (fromWakeWord || RealtimeAudio.enabled(this))) {
            realtime = RealtimeAudio.begin(getFilesDir(), SpeechGuide.mode(this) > 0, this);
            if (realtime == null) {
                finish("上一次云端实时语音仍在结束，请稍后再试", true);
                return;
            }
            if (pttMode) realtime.setMuted(true);
        }
        heartbeat.run();
        speaker = false;
        speaking = false;
        partial = "";
        receipt = "";
        audioLevel = -1;
        meterUnavailable = false;
        partialUnavailable = false;
        consecutiveErrors = 0;
        emptyRounds = 0;
        main.removeCallbacks(deliveryTimeout);
        notifications.cancel(NOTIFICATION_ID + 1);
        SpeechGuide.stopPlayback();
        if (!hold && realtime == null && SpeechGuide.mode(this) > 0) setSpeaker(true);
        setStatus(pttMode
                ? (realtime == null ? "按住说话 · 麦克风已静音" : "按住说话 · 正在连接云端语音（已静音）")
                : realtime == null ? (hold ? "本地收音 · 按住说话" : "正在连接语音识别服务…")
                : "正在连接 ChatGPT 云端实时语音…");
        if (pttMode && realtime != null && STARTS.hasPttPress()) setPushToTalkHolding(true, false);
        else if (!muted) scheduleListening(0);
        startTaskStatusWatch();
        main.removeCallbacks(pollVoiceEnd);
        if (active) pollVoiceEnd.run();
        if (running) notifications.notify(NOTIFICATION_ID, notification());
    }

    private boolean promoteForeground() {
        return promoteForeground(notification());
    }

    private boolean promoteForeground(Notification message) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, message, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, message);
            }
            return true;
        } catch (SecurityException | IllegalStateException denied) {
            return false;
        }
    }

    private void switchToPushToTalk() {
        holdToTalk = false;
        pushToTalkMode = true;
        pttHolding = false;
        muted = true;
        if (realtime != null) realtime.setMuted(true);
        if (!drainingRecognition) closeRecognition();
        clearListeningFeedback();
        heartbeat.run();
        setStatus("按住说话 · 麦克风已静音");
        notifications.notify(NOTIFICATION_ID, notification());
    }

    private void setPushToTalkHolding(boolean holding, boolean discard) {
        if (!running || !pushToTalkMode || holding && !STARTS.hasPttPress()) return;
        if (holding) {
            if (pttHolding && !muted) return;
            pttHolding = true;
            muted = false;
            if (speaking) endSpeech();
            if (realtime != null) realtime.setMuted(false);
            heartbeat.run();
            setStatus(realtime != null ? "云端语音 · 按住说话中" : "按住说话 · 正在收音");
            scheduleListening(0);
            notifications.notify(NOTIFICATION_ID, notification());
            return;
        }
        if (!pttHolding && muted) return;
        pttHolding = false;
        muted = true;
        if (realtime != null) {
            realtime.setMuted(true);
            closeRecognition();
            clearListeningFeedback();
            heartbeat.run();
            setStatus("按住说话 · 麦克风已静音");
            notifications.notify(NOTIFICATION_ID, notification());
            return;
        }
        main.removeCallbacks(listen);
        heartbeat.run();
        clearListeningFeedback();
        if (!discard && !drainingRecognition && (localStream != null || recognizer != null)) {
            drainingRecognition = true;
            if (localStream != null) {
                MandarinStream stream = localStream;
                stream.finish(text -> {
                    if (localStream == stream) finishDrain(text);
                });
            } else if (recognizer != null) {
                main.postDelayed(systemFinalize, SYSTEM_FINALIZE_MS);
                recognizer.stopListening();
            }
            setStatus("按住说话 · 正在识别并静音");
        } else {
            drainingRecognition = false;
            main.removeCallbacks(systemFinalize);
            closeRecognition();
            setStatus("按住说话 · 麦克风已静音");
        }
        notifications.notify(NOTIFICATION_ID, notification());
    }

    private void switchToHold() {
        boolean wasRealtime = realtime != null;
        if (wasRealtime) closeRealtime();
        boolean retainCapture = !wasRealtime && !muted && !speaking && !drainingRecognition;
        boolean wasSpeaking = speaking;
        holdToTalk = true;
        pushToTalkMode = false;
        pttHolding = false;
        STARTS.releasePtt();
        SpeechGuide.stopPlayback();
        if (speaker) setSpeaker(false);
        if (!retainCapture && !drainingRecognition) {
            closeRecognition();
            clearListeningFeedback();
        }
        muted = false;
        playbackRound = false;
        consecutiveErrors = 0;
        emptyRounds = 0;
        heartbeat.run();
        notifications.notify(NOTIFICATION_ID, notification());
        setStatus("本地收音 · 按住说话");
        scheduleListening(wasRealtime ? 340 : wasSpeaking ? 160 : 0);
    }

    @Override public void onRealtimeState(RealtimeAudio audio, String state, String detail) {
        if (!active || realtime != audio) return;
        switch (state) {
            case "PREPARE":
                heartbeat.run();
                break;
            case "READY":
                realtimeReady = true;
                setStatus(pushToTalkMode
                        ? (muted ? "按住说话 · 麦克风已静音" : "云端语音 · 按住说话中")
                        : muted ? "ChatGPT 实时语音 · 麦克风已静音" : "ChatGPT 云端实时语音已连接");
                break;
            case "ERROR":
                finish(detail, true);
                break;
            case "CLOSED":
                finish("ChatGPT 云端实时语音已结束", false);
                break;
            default:
                break;
        }
    }

    @Override public void onRealtimeCaption(RealtimeAudio audio, long generation,
                                            RealtimeCaptionPriority.Caption caption) {
        if (!currentCaptionGeneration(audio, generation)) return;
        captionPriority.offer(generation, caption, SystemClock.uptimeMillis(),
                audio.expectsPlayback() && !audio.playingReply());
        refreshRealtimeCaption();
    }

    @Override public void onRealtimeReplyStarted(RealtimeAudio audio, long generation) {
        if (!currentCaptionGeneration(audio, generation)) return;
        if (inputMissing) refreshInputSignal();
        captionPriority.playbackStarted(generation, SystemClock.uptimeMillis());
        refreshRealtimeCaption();
    }

    @Override public void onRealtimeCaptionInterrupted(RealtimeAudio audio, long generation) {
        if (!currentCaptionGeneration(audio, generation)) return;
        captionPriority.interrupt(generation, SystemClock.uptimeMillis());
        refreshRealtimeCaption();
    }

    @Override public void onRealtimeCaptionBoundary(RealtimeAudio audio, long generation) {
        if (!currentCaptionGeneration(audio, generation)) return;
        captionPriority.acknowledge(generation, SystemClock.uptimeMillis());
        refreshRealtimeCaption();
    }

    private boolean currentCaptionGeneration(RealtimeAudio audio, long generation) {
        return active && realtime == audio && generation == audio.captionGeneration();
    }

    private void refreshRealtimeCaption() {
        main.removeCallbacks(refreshRealtimeCaption);
        if (realtime == null) return;
        long now = SystemClock.uptimeMillis();
        captionPriority.interrupt(realtime.captionGeneration(), now);
        captionPriority.advance(now);
        long nextUpdate = captionPriority.nextUpdateAt();
        if (nextUpdate != Long.MAX_VALUE) main.postAtTime(refreshRealtimeCaption, nextUpdate);
        RealtimeCaptionPriority.Caption updated = captionPriority.visible();
        if (updated != realtimeCaption) {
            realtimeCaption = updated;
            changed();
        }
    }

    private void closeRealtime() {
        if (realtime != null) realtime.stop();
        realtime = null;
        realtimeReady = false;
        realtimeCaption = null;
        captionPriority = new RealtimeCaptionPriority();
        main.removeCallbacks(refreshRealtimeCaption);
    }

    private void releasePushToTalk() {
        running = false;
        holdToTalk = false;
        main.removeCallbacks(listen);
        heartbeat.run();
        clearListeningFeedback();
        if (!drainingRecognition) {
            drainingRecognition = localStream != null || recognizer != null;
            if (localStream != null) {
                MandarinStream stream = localStream;
                stream.finish(text -> {
                    if (localStream == stream) finishDrain(text);
                });
            } else if (recognizer != null) {
                main.postDelayed(systemFinalize, SYSTEM_FINALIZE_MS);
                recognizer.stopListening();
            }
        }
        if (!active) return;
        if (!wakeWord.isArmed()) stopForeground(STOP_FOREGROUND_REMOVE);
        setStatus("松手，收音已结束");
        extendDeliveryDeadline();
        completeHandoff();
    }

    private void finishDrain(String text) {
        if (!drainingRecognition) return;
        drainingRecognition = false;
        main.removeCallbacks(systemFinalize);
        closeRecognition();
        if (!text.trim().isEmpty()) queueInstruction(text);
        if (running) {
            if (pushToTalkMode && muted) setStatus("按住说话 · 麦克风已静音");
            else scheduleListening(0);
        } else completeHandoff();
    }

    private void startTaskStatusWatch() {
        if (taskStatusObserver != null) return;
        taskStatus = readTaskStatus();
        // FileObserver callbacks can outlive stopWatching(). Bind them to
        // this transport rather than looking up the next session's audio.
        final RealtimeAudio sessionAudio = realtime;
        taskStatusObserver = new FileObserver(getFilesDir().getAbsolutePath(),
                FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override public void onEvent(int event, String path) {
                if ("response".equals(path)) main.post(VoiceSessionService.this::checkTaskStatus);
                else if ("voice.end".equals(path)) main.post(checkVoiceEnd);
                else if (sessionAudio != null) sessionAudio.onTransportFile(path);
            }
        };
        taskStatusObserver.startWatching();
        checkTaskStatus();
    }

    private void checkVoiceEnd() {
        if (active && voiceEndInbox.take()) {
            STARTS.cancel();
            finish("助手已结束本次语音会话", false);
        }
    }

    private String readTaskStatus() {
        try {
            return files.read().status;
        } catch (IOException ignored) {
            return taskStatus;
        }
    }

    private void checkTaskStatus() {
        if (!active) return;
        String updated = readTaskStatus();
        if (updated.equals(taskStatus)) return;
        taskStatus = updated;
        if ("STOPPING".equals(updated) || "STOPPED".equals(updated)) {
            finish("任务已停止，收音已结束", false);
        }
    }

    private Notification notification() {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("AgentOS 语音会话")
                .setContentText(notificationText())
                .setContentIntent(openControls())
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (running && !holdToTalk) {
            if (pushToTalkMode) {
                if (speaking) {
                    builder.addAction(new Notification.Action.Builder(null, "打断朗读",
                            serviceAction(INTERRUPT)).build());
                }
            } else {
                builder.addAction(new Notification.Action.Builder(null, speaking ? "打断朗读" : muted ? "恢复麦克风" : "静音",
                        serviceAction(speaking ? INTERRUPT : MUTE)).build());
            }
        }
        return builder.addAction(new Notification.Action.Builder(null, "结束会话", serviceAction(END)).build()).build();
    }

    private String notificationText() {
        if (!running) return "正在准备收音";
        if (holdToTalk) return "本地收音 · 松手停止";
        if (pushToTalkMode) {
            return pttHolding && !muted ? "按住说话 · 正在收音" : "按住说话 · 麦克风已静音（按住悬浮球说话）";
        }
        if (realtime != null) return muted ? "ChatGPT 实时语音 · 麦克风已静音" : "ChatGPT 云端实时语音";
        if (speaking) return "正在朗读，可点击通知打断";
        return muted ? "麦克风已静音" : "麦克风会话正在运行";
    }

    private PendingIntent openControls() {
        Intent intent = new Intent(this, VoiceSessionActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent serviceAction(String action) {
        Intent intent = new Intent(this, VoiceSessionService.class).setAction(action);
        return PendingIntent.getService(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void setMuted(boolean value) {
        muted = value;
        if (realtime != null) realtime.setMuted(value);
        heartbeat.run();
        if (value) {
            if (!drainingRecognition) closeRecognition();
            clearListeningFeedback();
            setStatus("麦克风已静音");
        } else if (!speaking || headsetBargeIn) {
            setStatus("正在恢复监听…");
            scheduleListening(0);
        }
        notifications.notify(NOTIFICATION_ID, notification());
    }

    private void scheduleListening(long delay) {
        main.removeCallbacks(listen);
        if (running && !muted && (!speaking || headsetBargeIn)) main.postDelayed(listen, delay);
    }

    private void listen() {
        if (!running || muted || (pushToTalkMode && !STARTS.hasPttPress())
                || drainingRecognition || recognizer != null || localStream != null) return;
        if (realtime == null && RealtimeAudio.outputAudible()) {
            scheduleListening(40);
            return;
        }
        if (speaking && (!headsetBargeIn || !verifiedHeadsetRoute())) {
            checkPlaybackRoute();
            return;
        }
        playbackRound = speaking;
        main.removeCallbacks(checkMeter);
        main.postDelayed(checkMeter, 1400);
        pendingAudioPeak = 0;
        inputSignal.start(SystemClock.uptimeMillis());
        refreshInputSignal();
        if (realtime != null || !offlineDisabled) {
            localStream = new MandarinStream(this, this, realtime);
            localStream.start();
            return;
        }
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            finish("内嵌系统没有可用的离线普通话识别服务", true);
            return;
        }
        recognizer = new FloatingVoice(this, this);
        recognizer.start();
    }

    private void closeRecognition() {
        main.removeCallbacks(listen);
        stopInputSignal();
        if (localStream != null) {
            localStream.close();
            localStream = null;
        }
        if (recognizer == null) return;
        recognizer.close();
        recognizer = null;
    }

    @Override public void onListening() {
        if (running && !speaking && emptyRounds < 5) {
            if (pushToTalkMode) {
                setStatus(realtime != null ? "云端语音 · 按住说话中" : "按住说话 · 正在收音");
            } else if (realtime != null) {
                setStatus(realtimeReady ? "ChatGPT 云端实时语音已连接" : "已开始收音，正在连接 ChatGPT…");
            } else {
                setStatus(holdToTalk ? "本地收音 · 按住说话" : "正在监听普通话");
            }
        }
    }

    @Override public void onSpeechDetected() {
        noteInputSignal(SystemClock.uptimeMillis());
        if (speaking && playbackRound && headsetBargeIn) {
            if (verifiedHeadsetRoute()) stopPlayback(true);
            else checkPlaybackRoute();
        }
        if (!speaking && running && !muted) {
            partial = "";
            partialUnavailable = false;
            main.removeCallbacks(checkPartial);
            main.postDelayed(checkPartial, 1400);
            setStatus("检测到说话，正在识别…");
        }
    }

    @Override public void onAudioLevel(float rms) {
        updateInputLevel(rms, rms > -2f);
    }

    @Override public void onPcmLevel(float rms, boolean signal) {
        updateInputLevel(rms, signal);
    }

    private void updateInputLevel(float rms, boolean signal) {
        if (!running || muted || speaking && !headsetBargeIn) return;
        long now = SystemClock.uptimeMillis();
        if (signal) noteInputSignal(now);
        int level = Math.max(0, Math.min(100, Math.round((rms + 2f) * 100 / 14f)));
        pendingAudioPeak = Math.max(pendingAudioPeak, level);
        if (now - lastMeterAt < 90) return;
        lastMeterAt = now;
        main.removeCallbacks(meterIdle);
        main.postDelayed(meterIdle, 380);
        level = pendingAudioPeak;
        pendingAudioPeak = 0;
        if (level != audioLevel || meterUnavailable) {
            audioLevel = level;
            meterUnavailable = false;
            changed();
        }
    }

    @Override public void onPartialTranscript(String text) {
        if (!running || muted || realtime != null || speaking || playbackRound && resemblesSpeechOutput(text)) return;
        if (partial.equals(text) && !partialUnavailable) return;
        partial = text;
        partialUnavailable = false;
        main.removeCallbacks(checkPartial);
        changed();
    }

    @Override public void onTranscribing() {
        if (recognizer != null) stopInputSignal();
        if (running && !speaking) setStatus("正在识别语音…");
    }

    @Override public void onResult(String text) {
        if (drainingRecognition) {
            if (localStream == null) finishDrain(text);
            else if (!text.trim().isEmpty()) queueInstruction(text);
            return;
        }
        if (!running || muted || realtime != null || text.trim().isEmpty()) return;
        if (localStream == null) stopInputSignal();
        recognizer = null;
        main.removeCallbacks(checkPartial);
        if (partial.isEmpty()) partialUnavailable = true;
        partial = "";
        consecutiveErrors = 0;
        emptyRounds = 0;
        if (playbackRound && !verifiedHeadsetRoute()) {
            checkPlaybackRoute();
            scheduleListening(360);
            return;
        }
        if ((playbackRound || SystemClock.uptimeMillis() < echoGuardUntil) && resemblesSpeechOutput(text)) {
            setStatus(speaking ? playbackStatus() : "已过滤朗读回声，继续监听");
            scheduleListening(310);
            return;
        }
        if (speaking && playbackRound) stopPlayback(true);
        if (speaking) return;
        queueInstruction(text);
        if (running) {
            setStatus(holdToTalk ? "已识别指令，继续收音" : "已识别完整指令，继续监听");
            scheduleListening(240);
        }
    }

    private void queueInstruction(String text) {
        if (pending.size() >= MAX_PENDING_PHRASES) {
            Toast.makeText(this, "语音指令队列已满，请稍后重说这条指令", Toast.LENGTH_SHORT).show();
            return;
        }
        Instruction instruction = new Instruction(text);
        latestInstruction = instruction.id;
        receipt = "● 已识别完整指令";
        pending.addLast(instruction);
        changed();
        flush();
    }

    @Override public void onFailure(int error) {
        if (drainingRecognition) {
            if (localStream == null) finishDrain("");
            return;
        }
        if (!running || muted) return;
        stopInputSignal();
        if (realtime != null) {
            finish("无法读取麦克风，ChatGPT 实时语音已结束", true);
            return;
        }
        if (localStream != null) {
            localStream.close();
            localStream = null;
            offlineDisabled = true;
            setStatus("本地识别不可用，切换系统识别");
            scheduleListening(300);
            return;
        }
        recognizer = null;
        main.removeCallbacks(checkPartial);
        partial = "";
        if (speaking) {
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                scheduleListening(450);
            } else {
                headsetBargeIn = false;
                setStatus("识别服务无法在朗读时同时监听，点击可打断");
            }
            return;
        }
        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            consecutiveErrors = 0;
            emptyRounds++;
            setStatus(emptyRounds < 5 ? "暂未识别到语音，继续监听"
                    : "持续未识别到语音。若你已经说话，请检查 Wayondroid 麦克风支持和语音识别服务权限。");
            scheduleListening(emptyRounds < 5 ? 500 : 1200);
        } else if (error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            finish("无法读取麦克风。请确认 Wayondroid 已更新至支持麦克风的版本，并为 AgentOS 和内嵌系统的语音识别服务授予麦克风权限。", true);
        } else if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) {
            finish("内嵌系统没有可用的普通话识别服务。请检查语音识别服务及普通话语言包。", true);
        } else if (++consecutiveErrors < 3) {
            setStatus("语音识别短暂中断，正在重试…");
            scheduleListening(consecutiveErrors * 1000L);
        } else {
            finish("语音识别服务连续失败。请检查内嵌系统的语音识别服务及其权限，再重新开始。", true);
        }
    }

    private void flush() {
        if (!active || writing || !awaitingReceipt.isEmpty() || pending.isEmpty()) return;
        Instruction instruction = pending.getFirst();
        int epoch = submissionEpoch;
        writing = true;
        io.execute(() -> {
            boolean submitted = false;
            boolean failed = false;
            try {
                synchronized (submissionLock) {
                    if (acceptingInstructions && epoch == submissionEpoch && !approval.exists()) {
                        submitted = files.submit("steer " + instruction.id, instruction.text);
                    }
                }
            } catch (IOException problem) {
                failed = true;
            }
            boolean sent = submitted;
            boolean error = failed;
            main.post(() -> {
                if (!active || pending.peekFirst() != instruction) return;
                writing = false;
                if (sent || error) pending.removeFirst();
                if (sent) {
                    awaitingReceipt = instruction.id;
                    sentAt = SystemClock.uptimeMillis();
                    extendDeliveryDeadline();
                    reportReceipt(instruction.id, "↗ 已发送，等待送达");
                    main.post(watchReceipt);
                } else if (error) {
                    reportReceipt(instruction.id, "未发送，请重说指令");
                } else {
                    reportReceipt(instruction.id, "● 已识别，等待发送");
                }
                if (!sent && !pending.isEmpty()) main.postDelayed(flush, 320);
                completeHandoff();
            });
        });
    }

    private void watchReceipt() {
        if (!active || awaitingReceipt.isEmpty()) return;
        String id = awaitingReceipt;
        io.execute(() -> {
            String ack = "";
            try {
                JSONObject value = new JSONObject(new String(Files.readAllBytes(receiptFile.toPath()), StandardCharsets.UTF_8));
                if (id.equals(value.optString("id"))) ack = value.optString("status");
            } catch (IOException | JSONException ignored) { }
            String status = ack;
            main.post(() -> {
                if (!active || !awaitingReceipt.equals(id)) return;
                if (status.equals("delivered")) {
                    reportReceipt(id, "✓ 已送达 Agent");
                } else if (status.equals("failed") || SystemClock.uptimeMillis() - sentAt >= 20_000) {
                    reportReceipt(id, "送达未确认，请重试");
                } else {
                    main.postDelayed(watchReceipt, 300);
                    return;
                }
                awaitingReceipt = "";
                extendDeliveryDeadline();
                flush();
                completeHandoff();
            });
        });
    }

    private void completeHandoff() {
        if (!running && !drainingRecognition && !writing && pending.isEmpty() && awaitingReceipt.isEmpty()) {
            finishDelivery(receipt.isEmpty() ? message : receipt);
        }
    }

    private void extendDeliveryDeadline() {
        if (running) return;
        main.removeCallbacks(deliveryTimeout);
        main.postDelayed(deliveryTimeout, DELIVERY_LIMIT_MS);
    }

    private void finishDelivery(String detail) {
        if (!active || running) return;
        receipt = detail;
        release(detail, true);
        if (!wakeWord.isArmed()) stopSelf(latestStartId);
    }

    private void reportReceipt(String id, String feedback) {
        if (!latestInstruction.equals(id) || receipt.equals(feedback)) return;
        receipt = feedback;
        changed();
    }

    private void clearListeningFeedback() {
        stopInputSignal();
        main.removeCallbacks(checkMeter);
        main.removeCallbacks(checkPartial);
        main.removeCallbacks(meterIdle);
        partial = "";
        audioLevel = -1;
        pendingAudioPeak = 0;
        meterUnavailable = false;
        partialUnavailable = false;
    }

    private void noteInputSignal(long now) {
        inputSignal.receivedSignal(now);
        if (inputMissing) refreshInputSignal();
    }

    private void stopInputSignal() {
        inputSignal.stop();
        refreshInputSignal();
    }

    private void refreshInputSignal() {
        main.removeCallbacks(checkInputSignal);
        long now = SystemClock.uptimeMillis();
        boolean missing = inputSignal.missing(now);
        boolean show = missing && running && !muted && !isSpeaking();
        if (inputMissing != show) {
            inputMissing = show;
            changed();
        }
        long deadline = inputSignal.deadline();
        if (deadline != Long.MAX_VALUE && !missing) {
            main.postAtTime(checkInputSignal, deadline);
        } else if (missing && isSpeaking()) {
            main.postDelayed(checkInputSignal, 250);
        }
    }

    private static final class Instruction {
        final String id = UUID.randomUUID().toString();
        final String text;
        Instruction(String text) { this.text = text; }
    }

    private void setSpeaker(boolean enabled) {
        int generation = ++ttsGeneration;
        speaker = enabled;
        if (!enabled) {
            endSpeech();
            if (tts != null) tts.shutdown();
            tts = null;
            ttsReady = false;
            changed();
            return;
        }
        initSpeakerEngine(generation, null, new LinkedHashSet<>());
        changed();
    }

    private void initSpeakerEngine(int generation, String enginePackage, Set<String> tried) {
        if (enginePackage != null) tried.add(enginePackage);
        TextToSpeech.OnInitListener listener = result -> main.post(() -> {
            if (!active || !speaker || tts == null || ttsGeneration != generation) return;
            String activeDefault = SpeechGuide.safeDefaultEngine(tts);
            if (enginePackage == null && activeDefault != null && !activeDefault.isEmpty()) {
                tried.add(activeDefault);
            }
            if (result == TextToSpeech.SUCCESS && SpeechGuide.selectOfflineVoice(tts)) {
                ttsReady = true;
                tts.setAudioAttributes(REPLY_AUDIO);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { }
                    @Override public void onDone(String id) { main.post(() -> { if (id.equals(lastUtterance)) endSpeech(); }); }
                    @Override public void onError(String id) { main.post(() -> { if (id.equals(lastUtterance)) endSpeech(); }); }
                });
                return;
            }
            String nextEngine = SpeechGuide.nextFallbackEngine(this, tts, tried);
            tts.shutdown();
            tts = null;
            if (nextEngine != null) {
                initSpeakerEngine(generation, nextEngine, tried);
                return;
            }
            setSpeaker(false);
            Toast.makeText(this, "内嵌系统未找到可用的中文朗读语音", Toast.LENGTH_LONG).show();
        });
        tts = enginePackage == null
                ? new TextToSpeech(this, listener)
                : new TextToSpeech(this, listener, enginePackage);
    }

    private void speak(String text) {
        closeRecognition();
        clearListeningFeedback();
        speaking = true;
        synthesized = normalizeSpeech(text);
        headsetBargeIn = verifiedHeadsetRoute();
        setStatus(playbackStatus());
        notifications.notify(NOTIFICATION_ID, notification());
        tts.setSpeechRate(SpeechGuide.rateFor(text));
        int speech = ++speechSequence;
        int limit = TextToSpeech.getMaxSpeechInputLength();
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + limit, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            String id = "answer-" + speech + "-" + end;
            if (end == text.length()) lastUtterance = id;
            if (tts.speak(text.substring(start, end), start == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD,
                    null, id) == TextToSpeech.ERROR) {
                endSpeech();
                Toast.makeText(this, "朗读失败，已恢复监听", Toast.LENGTH_SHORT).show();
                return;
            }
            start = end;
        }
        if (headsetBargeIn) scheduleListening(160);
    }

    private void endSpeech() {
        stopPlayback(false);
    }

    private void stopPlayback(boolean keepRecognition) {
        if (!speaking) return;
        lastUtterance = null;
        speaking = false;
        ++speechSequence;
        headsetBargeIn = false;
        echoGuardUntil = SystemClock.uptimeMillis() + 1000;
        if (tts != null) tts.stop();
        setStatus(muted ? "麦克风已静音" : keepRecognition ? "朗读已打断，继续识别…" : "正在恢复监听…");
        notifications.notify(NOTIFICATION_ID, notification());
        if (!keepRecognition) {
            closeRecognition();
            scheduleListening(300);
        }
    }

    private void checkPlaybackRoute() {
        if (!speaking) return;
        boolean privateOutput = verifiedHeadsetRoute();
        if (!privateOutput && headsetBargeIn) {
            headsetBargeIn = false;
            closeRecognition();
            setStatus(playbackStatus());
        } else if (privateOutput && !headsetBargeIn) {
            headsetBargeIn = true;
            setStatus(playbackStatus());
            scheduleListening(300);
        }
    }

    private String playbackStatus() {
        return headsetBargeIn && !muted ? "耳机朗读中，说话即可打断" : "朗读防回声，点击可打断";
    }

    private boolean verifiedHeadsetRoute() {
        if (Build.VERSION.SDK_INT < 33) return false;
        try {
            List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(REPLY_AUDIO);
            if (devices == null || devices.isEmpty()) return false;
            for (AudioDeviceInfo device : devices) {
                int type = device.getType();
                if (type != AudioDeviceInfo.TYPE_WIRED_HEADSET && type != AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        && type != AudioDeviceInfo.TYPE_USB_HEADSET && type != AudioDeviceInfo.TYPE_BLE_HEADSET) return false;
            }
            return true;
        } catch (SecurityException | UnsupportedOperationException error) {
            return false;
        }
    }

    private String normalizeSpeech(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private boolean resemblesSpeechOutput(String text) {
        String candidate = normalizeSpeech(text);
        if (candidate.isEmpty() || synthesized.contains(candidate)) return true;
        int pairs = candidate.length() - 1;
        if (pairs < 2) return false;
        int matching = 0;
        for (int index = 0; index < pairs; index++) {
            if (synthesized.contains(candidate.substring(index, index + 2))) matching++;
        }
        return matching * 4 >= pairs * 3;
    }

    private void finish(String detail, boolean error) {
        release(detail);
        if (error) {
            Toast.makeText(this, detail, Toast.LENGTH_LONG).show();
            notifications.notify(NOTIFICATION_ID + 1, new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("AgentOS 语音会话已停止")
                    .setStyle(new Notification.BigTextStyle().bigText(detail))
                    .setContentIntent(openControls()).setAutoCancel(true).build());
        }
        if (!wakeWord.isArmed()) stopSelf(latestStartId);
    }

    private void release(String detail) {
        release(detail, false);
    }

    private void release(String detail, boolean keepReceipt) {
        STARTS.releasePtt();
        active = false;
        voiceEndInbox.disarm();
        main.removeCallbacks(checkVoiceEnd);
        main.removeCallbacks(pollVoiceEnd);
        acceptingInstructions = false;
        if (holdToTalk) STARTS.cancel();
        running = false;
        holdToTalk = false;
        pushToTalkMode = false;
        pttHolding = false;
        drainingRecognition = false;
        closeRecognition();
        closeRealtime();
        heartbeat.run();
        main.removeCallbacks(systemFinalize);
        main.removeCallbacks(deliveryTimeout);
        if (taskStatusObserver != null) {
            taskStatusObserver.stopWatching();
            taskStatusObserver = null;
        }
        synchronized (submissionLock) { submissionEpoch++; }
        main.removeCallbacks(flush);
        pending.clear();
        main.removeCallbacks(watchReceipt);
        awaitingReceipt = "";
        latestInstruction = "";
        if (!keepReceipt) receipt = "";
        writing = false;
        clearListeningFeedback();
        ++ttsGeneration;
        if (tts != null) tts.shutdown();
        tts = null;
        ttsReady = false;
        muted = false;
        speaker = false;
        speaking = false;
        if (!restoreWakeWord()) stopForeground(STOP_FOREGROUND_REMOVE);
        setStatus(detail);
    }

    private static void setStatus(String value) {
        message = value;
        changed();
    }

    private static void changed() {
        for (Runnable listener : new ArrayList<>(LISTENERS)) listener.run();
    }
}
