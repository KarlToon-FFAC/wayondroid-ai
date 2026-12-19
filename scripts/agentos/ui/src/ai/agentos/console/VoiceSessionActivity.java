package ai.agentos.console;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

public final class VoiceSessionActivity extends Activity {
    public static final String EXTRA_START = "start_voice_session";
    public static final String EXTRA_PTT = "start_voice_session_ptt";
    static final String EXTRA_TRAMPOLINE = "voice_session_trampoline";
    private static final int MICROPHONE = 31;
    private static final int NOTIFICATIONS = 32;
    private static final int NIGHT = 0xff101b36;
    private static final int SURFACE = 0xff192b54;
    private static final int SKY = 0xff9fe8ff;
    private static final int MUTED = 0xffb9cbea;
    private static final int AMBER = 0xffffd28d;
    private final Runnable serviceChanged = () -> {
        if (this.trampoline && this.trampolineStarted) finish();
        else render();
    };
    private boolean startRequested;
    private boolean startPushToTalk;
    private boolean requestingPermission;
    private boolean resumed;
    private boolean english;
    private boolean trampoline;
    private boolean trampolineStarted;
    private String localError = "";
    private TextView status;
    private TextView notificationHint;
    private TextView meterHint;
    private ProgressBar meter;
    private TextView transcript;
    private TextView receipt;
    private Button start;
    private Button mute;
    private Button speaker;
    private Button end;
    private Button settings;

    @Override protected void onCreate(Bundle state) {
        trampoline = getIntent().getBooleanExtra(EXTRA_TRAMPOLINE, false);
        if (trampoline) setTheme(android.R.style.Theme_Translucent_NoTitleBar);
        super.onCreate(state);
        english = getSharedPreferences("ConsoleActivity", MODE_PRIVATE).getBoolean("english", false);
        startRequested = state == null && getIntent().getBooleanExtra(EXTRA_START, false) && !VoiceSessionService.isRunning();
        startPushToTalk = state == null && getIntent().getBooleanExtra(EXTRA_PTT, false);
        if (trampoline) {
            setContentView(new View(this));
            if (!startRequested) finish();
            return;
        }
        getWindow().setStatusBarColor(NIGHT);
        getWindow().setNavigationBarColor(NIGHT);
        createContent();
    }

    @Override protected void onStart() {
        super.onStart();
        VoiceSessionService.addListener(serviceChanged);
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        advanceStart();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) advanceStart();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override protected void onStop() {
        VoiceSessionService.removeListener(serviceChanged);
        super.onStop();
    }

    private void createContent() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(NIGHT);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(dp(22), dp(18), dp(22), dp(18));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        TextView title = text(local("语音会话", "Voice session"), 31, Color.WHITE);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        content.addView(title);
        TextView description = text(local("在内嵌系统中说出指令，AgentOS 会在你切换应用后继续监听。",
                "Speak instructions in the Guest. AgentOS can keep listening when you switch apps."), 15, MUTED);
        add(content, description, 8);

        status = text("", 17, SKY);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(dp(14), dp(12), dp(14), dp(12));
        status.setBackground(shape(SURFACE, 17));
        add(content, status, 20);

        meter = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        meter.setMax(100);
        meter.setProgressTintList(ColorStateList.valueOf(AMBER));
        meter.setProgressBackgroundTintList(ColorStateList.valueOf(0xff3a4561));
        add(content, meter, 9);
        meterHint = text("", 12, MUTED);
        add(content, meterHint, 3);
        transcript = text("", 16, AMBER);
        transcript.setMaxLines(5);
        transcript.setEllipsize(TextUtils.TruncateAt.END);
        transcript.setPadding(dp(12), dp(8), dp(12), dp(8));
        transcript.setBackground(shape(0xff303344, 13));
        add(content, transcript, 7);
        receipt = text("", 13, AMBER);
        receipt.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, receipt, 5);

        start = button(local("开始语音会话", "Start voice session"), SKY, NIGHT);
        start.setOnClickListener(view -> {
            localError = "";
            startRequested = true;
            advanceStart();
        });
        add(content, start, 12);

        mute = button("", SURFACE, Color.WHITE);
        mute.setOnClickListener(view -> {
            if (VoiceSessionService.isSpeaking()) VoiceSessionService.interruptSpeech(this);
            else VoiceSessionService.toggleMute(this);
        });
        add(content, mute, 7);

        speaker = button("", SURFACE, Color.WHITE);
        speaker.setOnClickListener(view -> VoiceSessionService.toggleSpeaker(this));
        add(content, speaker, 7);

        end = button(local("结束语音会话", "End voice session"), 0xff512c49, 0xffffc0cb);
        end.setOnClickListener(view -> VoiceSessionService.end(this));
        add(content, end, 7);

        settings = button(local("打开麦克风权限设置", "Open microphone settings"), SURFACE, Color.WHITE);
        settings.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
        add(content, settings, 7);

        notificationHint = text(local("通知权限未打开。仍可从浮窗结束会话。",
                "Notifications are disabled. You can still end the session from the floating controls."), 13, MUTED);
        add(content, notificationHint, 9);

        Button back = button(local("返回内嵌系统", "Back to Guest"), SURFACE, MUTED);
        back.setOnClickListener(view -> finish());
        add(content, back, 12);
        setContentView(scroll);
    }

    private void advanceStart() {
        if (!startRequested || !resumed || !hasWindowFocus() || requestingPermission) return;
        if (VoiceSessionService.isRunning()) {
            startRequested = false;
            if (trampoline) finish();
            render();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (trampoline) {
                finish();
                return;
            }
            requestingPermission = true;
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MICROPHONE);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && !trampoline
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notification_prompted", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_prompted", true).apply();
            requestingPermission = true;
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
            return;
        }
        startRequested = false;
        try {
            if (trampoline) trampolineStarted = true;
            if (startPushToTalk) VoiceSessionService.beginPushToTalk(this);
            else VoiceSessionService.begin(this);
            if (trampoline) new Handler(Looper.getMainLooper()).postDelayed(this::finish, 4500);
        } catch (SecurityException | IllegalStateException error) {
            localError = local("无法启动麦克风会话，请检查内嵌系统权限。", "Could not start the microphone session. Check the Guest permissions.");
            if (trampoline) {
                android.widget.Toast.makeText(this, localError, android.widget.Toast.LENGTH_LONG).show();
                finish();
            }
        }
        render();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != MICROPHONE && request != NOTIFICATIONS) return;
        requestingPermission = false;
        if (request == MICROPHONE && (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)) {
            startRequested = false;
            localError = local("未授权麦克风。请在内嵌系统设置中允许 AgentOS 使用麦克风。",
                    "Microphone access was denied. Allow the AgentOS microphone in Guest settings.");
        }
        advanceStart();
        render();
    }

    private void render() {
        if (trampoline || status == null) return;
        boolean running = VoiceSessionService.isRunning();
        setText(status, localError.isEmpty() ? VoiceSessionService.statusMessage() : localError);
        int level = VoiceSessionService.audioLevel();
        boolean meterMissing = VoiceSessionService.meterUnavailable();
        meter.setVisibility(running && !VoiceSessionService.isMuted() && !meterMissing ? View.VISIBLE : View.GONE);
        if (level >= 0) meter.setProgress(level);
        else meter.setProgress(0);
        meterHint.setVisibility(running && !VoiceSessionService.isMuted() ? View.VISIBLE : View.GONE);
        setText(meterHint, meterMissing ? local("识别服务未提供声级", "The recognition service does not report audio levels")
                : level < 0 ? local("等待麦克风声级", "Waiting for microphone level") : local("麦克风声级", "Microphone level"));
        String partial = VoiceSessionService.partialTranscript();
        boolean hasTranscript = !partial.isEmpty() || VoiceSessionService.partialUnavailable();
        transcript.setVisibility(running && hasTranscript ? View.VISIBLE : View.GONE);
        setText(transcript, local("你", "You") + "\n" + (partial.isEmpty()
                ? local("识别服务未提供实时转写", "The recognition service did not provide live transcription") : partial));
        String delivery = VoiceSessionService.receiptMessage();
        receipt.setVisibility(running && !delivery.isEmpty() ? View.VISIBLE : View.GONE);
        setText(receipt, delivery);
        start.setVisibility(running ? View.GONE : View.VISIBLE);
        mute.setVisibility(running ? View.VISIBLE : View.GONE);
        speaker.setVisibility(running ? View.VISIBLE : View.GONE);
        end.setVisibility(running ? View.VISIBLE : View.GONE);
        mute.setText(VoiceSessionService.isSpeaking() ? local("打断朗读并继续监听", "Interrupt and resume listening")
                : VoiceSessionService.isMuted() ? local("恢复麦克风", "Unmute") : local("静音", "Mute"));
        speaker.setText(VoiceSessionService.speakerEnabled() ? local("关闭朗读回复", "Turn off spoken replies")
                : local("开启朗读回复", "Enable spoken replies"));
        settings.setVisibility(!running && !localError.isEmpty() ? View.VISIBLE : View.GONE);
        notificationHint.setVisibility(running && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ? View.VISIBLE : View.GONE);
    }

    private void setText(TextView view, String value) {
        if (!view.getText().toString().equals(value)) view.setText(value);
    }

    private Button button(String label, int color, int foreground) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setText(label);
        view.setTextColor(foreground);
        view.setMinHeight(dp(46));
        view.setBackground(shape(color, 13));
        view.setStateListAnimator(null);
        return view;
    }

    private TextView text(String label, int size, int color) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }
    private String local(String chinese, String translation) { return english ? translation : chinese; }
}
