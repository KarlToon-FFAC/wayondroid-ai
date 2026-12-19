package ai.agentos.console;

import android.accessibilityservice.AccessibilityService;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.OvershootInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

final class FloatingSessionControls {
    private static final int INK = 0xff101012;
    private static final int ACTION_SURFACE = 0xff252326;
    private static final int AMBER = 0xffffba63;
    private static final int SOFT_AMBER = 0xffffd7a2;
    private static final int PAPER = 0xfff4ede7;
    private static final int ASSISTANT_BLUE = 0xffa8d9ff;
    private static final long TRANSCRIPT_HOLD_MS = 3600;
    private static final long RECEIPT_HOLD_MS = 2200;
    private static final long ASSISTANT_HOLD_MS = 3000;
    private static volatile int feedbackInset;
    private static volatile FloatingSessionControls current;
    private final AccessibilityService context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed = this::refresh;
    private final int[] position = new int[2];
    private LinearLayout capsule;
    private LinearLayout actions;
    private TextView caption;
    private TextView mute;
    private TextView interrupt;
    private VoiceGlyph glyph;
    private WindowManager.LayoutParams layout;
    private ValueAnimator widthMotion;
    private int targetWidth;
    private String lastTranscript = "";
    private String lastReceipt = "";
    private String assistantCaption = "";
    private RealtimeCaptionPriority.Caption lastCloudCaption;
    private String captionCall;
    private long gapUntil;
    private long transcriptUntil;
    private long receiptUntil;
    private long assistantUntil;
    private long cloudCaptionUntil;
    private boolean manualExpansion;
    private boolean suppressed;
    private boolean watching;

    FloatingSessionControls(AccessibilityService context, WindowManager windows) {
        this.context = context;
        this.windows = windows;
    }

    /** Screen coordinate below the capsule, including clearance for the task caption. */
    public static int feedbackTopInsetPx() {
        return feedbackInset;
    }

    public static void showAgentCaption(String text) {
        FloatingSessionControls active = current;
        if (active == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) active.showAssistant(text);
        else active.main.post(() -> active.showAssistant(text));
    }

    private void showAssistant(String text) {
        if (!watching || suppressed || !VoiceSessionService.isRunning() || VoiceSessionService.isRealtimeActive()) return;
        String value = text == null ? "" : text.trim();
        if (value.equals(assistantCaption)) return;
        assistantCaption = value;
        assistantUntil = value.isEmpty() ? 0 : SystemClock.uptimeMillis() + ASSISTANT_HOLD_MS;
        refresh();
    }

    void start(boolean hidden) {
        suppressed = hidden;
        if (watching) return;
        watching = true;
        current = this;
        lastReceipt = VoiceSessionService.receiptMessage();
        VoiceSessionService.addListener(changed);
        refresh();
    }

    void setSuppressed(boolean hidden) {
        if (suppressed == hidden) return;
        suppressed = hidden;
        refresh();
    }

    void close() {
        watching = false;
        if (current == this) current = null;
        VoiceSessionService.removeListener(changed);
        detach();
    }

    private void refresh() {
        main.removeCallbacks(changed);
        if (!watching || suppressed || !VoiceSessionService.isRunning()) {
            lastTranscript = VoiceSessionService.partialTranscript();
            lastReceipt = VoiceSessionService.receiptMessage();
            transcriptUntil = receiptUntil = 0;
            assistantCaption = "";
            assistantUntil = 0;
            lastCloudCaption = VoiceSessionService.realtimeCaption();
            cloudCaptionUntil = 0;
            manualExpansion = false;
            detach();
            return;
        }
        if (capsule != null && capsule.getParent() == null) detach();
        if (capsule == null && !attach()) {
            main.postDelayed(changed, 1000);
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean pttMode = VoiceSessionService.isPushToTalkMode();
        boolean pttHolding = VoiceSessionService.isPushToTalkHolding();
        boolean muted = VoiceSessionService.isMuted();
        boolean speaking = VoiceSessionService.isSpeaking();
        glyph.update(muted ? -1 : VoiceSessionService.audioLevel(), muted, speaking);
        if (pttMode) {
            setText(mute, pttHolding ? local("说话中", "Live") : local("按住球", "Hold"));
            mute.setAlpha(0.75f);
        } else {
            setText(mute, muted ? local("恢复", "Unmute") : local("静音", "Mute"));
            mute.setAlpha(1f);
        }
        interrupt.setEnabled(speaking);
        interrupt.setAlpha(speaking ? 1f : .48f);

        String nextTranscript = VoiceSessionService.partialTranscript();
        if (!nextTranscript.equals(lastTranscript)) {
            lastTranscript = nextTranscript;
            transcriptUntil = nextTranscript.isEmpty() ? 0 : now + TRANSCRIPT_HOLD_MS;
        }
        String nextReceipt = VoiceSessionService.receiptMessage();
        if (!nextReceipt.equals(lastReceipt)) {
            lastReceipt = nextReceipt;
            receiptUntil = nextReceipt.isEmpty() ? 0 : now + RECEIPT_HOLD_MS;
        }
        boolean cloud = VoiceSessionService.isRealtimeActive();
        String call = VoiceSessionService.currentCallId();
        if (!java.util.Objects.equals(call, captionCall)) {
            captionCall = call;
            gapUntil = cloudCaptionUntil = 0;
            lastCloudCaption = null;
        }
        RealtimeCaptionPriority.Caption cloudCaption = VoiceSessionService.realtimeCaption();
        // The playback start and the next transcript are separate events.
        // Don't flash the idle label in the small gap between the two.
        if (cloud && !muted && cloudCaption == null && lastCloudCaption != null && now < cloudCaptionUntil) {
            if (gapUntil == 0) gapUntil = now + 200;
            if (now < gapUntil) cloudCaption = lastCloudCaption;
        } else {
            gapUntil = 0;
        }
        if (cloudCaption != lastCloudCaption) {
            lastCloudCaption = cloudCaption;
            cloudCaptionUntil = cloudCaption == null ? 0
                    : now + (cloudCaption.user ? TRANSCRIPT_HOLD_MS : ASSISTANT_HOLD_MS);
        }
        boolean showCloudCaption = cloud && cloudCaption != null && now < cloudCaptionUntil;
        boolean showTranscript = !cloud && now < transcriptUntil;
        boolean showReceipt = !cloud && now < receiptUntil;
        boolean showAssistant = !cloud && now < assistantUntil;
        String line = showCloudCaption ? cloudCaption.text : showTranscript ? lastTranscript
                : showReceipt ? stripReceiptMarker(lastReceipt) : showAssistant ? assistantCaption : "";
        boolean showInputWarning = line.isEmpty() && !muted && !speaking && VoiceSessionService.microphoneSignalMissing();
        String mode = pttMode
                ? (pttHolding && !muted
                        ? local("按住说话 · 收音中", "PTT · Speaking")
                        : local("按住说话 · 已静音", "PTT · Muted"))
                : cloud && !muted && VoiceSessionService.cloudConnecting()
                ? local("云端连接中", "Connecting")
                : cloud ? local("云端语音", "Cloud voice")
                : VoiceSessionService.isHoldToTalk() && RealtimeAudio.enabled(context) ? local("本地收音", "Local voice") : "";
        if (showInputWarning) line = local("语音已开启，未收到麦克风声音", "Voice on · No microphone sound");
        else if (!mode.isEmpty() && !showCloudCaption) line = line.isEmpty() ? mode : mode + " · " + line;
        boolean showCaption = !line.isEmpty();
        caption.setVisibility(showCaption ? View.VISIBLE : View.GONE);
        if (showCaption) {
            // Repeated streaming deltas restart a marquee at the oldest words.
            // Keep the newest text visible and the full caption accessible.
            TextUtils.TruncateAt overflow = showCloudCaption ? TextUtils.TruncateAt.START : TextUtils.TruncateAt.MARQUEE;
            if (caption.getEllipsize() != overflow) caption.setEllipsize(overflow);
            setText(caption, line);
            boolean userCaption = showCloudCaption ? cloudCaption.user : showTranscript || showReceipt;
            caption.setTextColor(showInputWarning ? PAPER : userCaption ? SOFT_AMBER : ASSISTANT_BLUE);
            caption.setContentDescription(showCloudCaption
                    ? (cloudCaption.user ? local("你 · ", "You · ") : local("助手 · ", "Assistant · ")) + cloudCaption.text
                    : line);
        }
        actions.setVisibility(manualExpansion ? View.VISIBLE : View.GONE);
        glyph.getLayoutParams().width = showCaption || manualExpansion ? dp(60) : -1;
        animateWidth(capsuleWidth(showCaption, manualExpansion, showInputWarning));
        String label = muted ? local("麦克风已静音", "Microphone muted")
                : speaking ? local("正在朗读", "Speaking") : local("语音会话", "Voice session");
        if (!mode.isEmpty()) label = mode + " · " + label;
        label += manualExpansion ? local("，收起控件", ", collapse controls") : local("，展开控件", ", expand controls");
        if (!label.contentEquals(glyph.getContentDescription() == null ? "" : glyph.getContentDescription())) {
            glyph.setContentDescription(label);
        }
        long nextExpiry = showCloudCaption ? cloudCaptionUntil : Math.min(
                Math.min(showTranscript ? transcriptUntil : Long.MAX_VALUE, showReceipt ? receiptUntil : Long.MAX_VALUE),
                showAssistant ? assistantUntil : Long.MAX_VALUE);
        if (gapUntil > now) nextExpiry = Math.min(nextExpiry, gapUntil);
        if (nextExpiry != Long.MAX_VALUE) main.postAtTime(changed, nextExpiry);
    }

    private boolean attach() {
        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(shape(INK, 0x40342521, 19));
        pill.setClipToOutline(true);
        pill.setElevation(dp(5));

        glyph = new VoiceGlyph(context);
        View.OnClickListener toggle = view -> {
            if (manualExpansion) {
                transcriptUntil = receiptUntil = 0;
                assistantUntil = 0;
            }
            manualExpansion = !manualExpansion;
            refresh();
        };
        glyph.setOnClickListener(toggle);
        pill.setOnClickListener(toggle);
        pill.addView(glyph, new LinearLayout.LayoutParams(-1, dp(34)));

        caption = caption();
        pill.addView(caption, new LinearLayout.LayoutParams(0, -1, 1f));

        actions = new LinearLayout(context);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(0, 0, dp(5), 0);
        actions.setVisibility(View.GONE);
        pill.addView(actions, new LinearLayout.LayoutParams(dp(133), dp(34)));
        mute = action("", PAPER, view -> {
            if (!VoiceSessionService.isPushToTalkMode()) VoiceSessionService.toggleMute(context);
        });
        interrupt = action(local("打断", "Interrupt"), SOFT_AMBER,
                view -> VoiceSessionService.interruptSpeech(context));
        action(local("结束", "End"), 0xffffa99e, view -> VoiceSessionService.end(context));

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(capsuleWidth(false, false, false), dp(34),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = 4;
        params.setTitle("AgentOS voice capsule");
        if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);

        pill.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (capsule == pill) {
                pill.getLocationOnScreen(position);
                feedbackInset = position[1] + pill.getHeight() + dp(8);
            }
        });
        try {
            windows.addView(pill, params);
            capsule = pill;
            layout = params;
            targetWidth = params.width;
            feedbackInset = params.y + dp(42);
            return true;
        } catch (WindowManager.BadTokenException | SecurityException unavailable) {
            return false;
        }
    }

    private void detach() {
        main.removeCallbacks(changed);
        if (capsule == null) return;
        LinearLayout old = capsule;
        capsule = null;
        feedbackInset = 0;
        if (widthMotion != null) {
            widthMotion.cancel();
            widthMotion = null;
        }
        try {
            windows.removeViewImmediate(old);
        } catch (IllegalArgumentException ignored) {
            // Android may already have removed the accessibility window token.
        }
        actions = null;
        caption = mute = interrupt = null;
        glyph = null;
        layout = null;
    }

    private int capsuleWidth(boolean hasCaption, boolean withControls, boolean inputWarning) {
        int screen = context.getResources().getDisplayMetrics().widthPixels;
        if (Build.VERSION.SDK_INT >= 30) screen = windows.getCurrentWindowMetrics().getBounds().width();
        int width = withControls ? (hasCaption ? 314 : 194) : inputWarning ? 280 : hasCaption ? 250 : 110;
        return Math.max(dp(80), Math.min(dp(width), screen - dp(20)));
    }

    private void animateWidth(int width) {
        if (targetWidth == width) return;
        targetWidth = width;
        glyph.requestLayout();
        if (widthMotion != null) widthMotion.cancel();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            applyWidth(width);
            return;
        }
        widthMotion = ValueAnimator.ofInt(layout.width, width);
        widthMotion.setDuration(290);
        widthMotion.setInterpolator(new OvershootInterpolator(.55f));
        widthMotion.addUpdateListener(animation -> applyWidth((int) animation.getAnimatedValue()));
        widthMotion.start();
    }

    private void applyWidth(int width) {
        if (capsule == null || layout == null || layout.width == width) return;
        layout.width = width;
        windows.updateViewLayout(capsule, layout);
    }

    private TextView caption() {
        TextView view = new TextView(context);
        view.setTextColor(SOFT_AMBER);
        view.setTextSize(13);
        view.setIncludeFontPadding(false);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        view.setMarqueeRepeatLimit(1);
        view.setSelected(true);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        view.setPadding(dp(4), 0, dp(10), 0);
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setVisibility(View.GONE);
        return view;
    }

    private TextView action(String label, int color, View.OnClickListener listener) {
        TextView button = new TextView(context);
        button.setText(label);
        button.setTextColor(color);
        button.setTextSize(12);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setGravity(Gravity.CENTER);
        button.setMaxLines(1);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x29ffba63),
                shape(ACTION_SURFACE, 0x00000000, 16), null));
        button.setOnClickListener(listener);
        button.setFocusable(true);
        LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, dp(32), 1f);
        slot.setMargins(dp(2), 0, dp(2), 0);
        actions.addView(button, slot);
        return button;
    }

    private GradientDrawable shape(int color, int border, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (border != 0) shape.setStroke(Math.max(1, dp(1)), border);
        return shape;
    }

    private void setText(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }

    private String stripReceiptMarker(String text) {
        return text.startsWith("●") ? text.substring(1).trim() : text;
    }

    private String local(String chinese, String english) {
        return context.getSharedPreferences("ConsoleActivity", AccessibilityService.MODE_PRIVATE)
                .getBoolean("english", false) ? english : chinese;
    }

    private int dp(int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    private static final class VoiceGlyph extends View {
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mic = new RectF();
        private final RectF cradle = new RectF();
        private final float[] levels = new float[7];
        private final float[] shown = new float[7];
        private final float density;
        private int previousLevel = -2;
        private boolean muted;
        private boolean speaking;

        VoiceGlyph(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            setFocusable(true);
            setClickable(true);
            brush.setStrokeCap(Paint.Cap.ROUND);
            brush.setStrokeJoin(Paint.Join.ROUND);
        }

        void update(int rms, boolean nextMuted, boolean nextSpeaking) {
            boolean modeChanged = muted != nextMuted || speaking != nextSpeaking;
            muted = nextMuted;
            speaking = nextSpeaking;
            if (previousLevel != rms) {
                previousLevel = rms;
                if (rms <= 0) {
                    for (int i = 0; i < levels.length; i++) levels[i] = 0;
                } else {
                    System.arraycopy(levels, 1, levels, 0, levels.length - 1);
                    levels[levels.length - 1] = Math.min(1f, rms / 100f);
                }
                invalidate();
            } else if (modeChanged) {
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float center = getWidth() / 2f;
            float y = getHeight() / 2f;
            float micX = center - 24 * density;
            int color = muted ? 0xff967851 : speaking ? SOFT_AMBER : AMBER;
            drawMicrophone(canvas, micX, y, color);

            boolean animate = ValueAnimator.areAnimatorsEnabled();
            boolean unsettled = false;
            brush.setStrokeWidth(2.3f * density);
            for (int i = 0; i < levels.length; i++) {
                float target = muted ? 0 : levels[i];
                float difference = target - shown[i];
                if (animate && Math.abs(difference) > .025f) {
                    shown[i] += difference * .34f;
                    unsettled = true;
                } else {
                    shown[i] = target;
                }
                float edge = 1f - Math.abs(i - 3) * .14f;
                float half = (1.1f + shown[i] * 8.3f * edge) * density;
                float x = center - 7 * density + i * 5.1f * density;
                brush.setColor(color);
                brush.setAlpha(Math.round(94 + shown[i] * 161));
                canvas.drawLine(x, y - half, x, y + half, brush);
            }
            if (unsettled) postInvalidateDelayed(24);
        }

        private void drawMicrophone(Canvas canvas, float x, float y, int color) {
            brush.setColor(color);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(1.45f * density);
            mic.set(x - 2.9f * density, y - 7.1f * density, x + 2.9f * density, y + 2.0f * density);
            canvas.drawRoundRect(mic, 2.9f * density, 2.9f * density, brush);
            cradle.set(x - 5.25f * density, y - 3.8f * density, x + 5.25f * density, y + 5.0f * density);
            canvas.drawArc(cradle, 0, 180, false, brush);
            canvas.drawLine(x, y + 5.0f * density, x, y + 8.0f * density, brush);
            if (muted) canvas.drawLine(x - 6 * density, y - 7 * density, x + 6 * density, y + 6 * density, brush);
        }
    }
}
