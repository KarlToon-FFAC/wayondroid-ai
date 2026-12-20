package ai.agentos.nativeprobe;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Non-touchable HUD overlays (top single-line dynamic island and working edge glow)
 * plus Canvas vector icons and shared ice-glass styling for the desktop orb.
 * Main-thread only. Never intercepts touches and never draws while hidden.
 */
final class DesktopHud {
    // Shared ice-glass palette (light frosted surface with sapphire accents).
    static final int GLASS_INK = 0xff1e2d47;
    static final int GLASS_MUTED = 0xff5a6f8c;
    static final int GLASS_ICON = 0xff304c6d;
    static final int GLASS_ACCENT = 0xff2563eb;
    static final int GLASS_CALL = 0xff0d7ea8;
    static final int GLASS_RECORD = 0xff109168;
    static final int GLASS_AMBER = 0xffc27803;
    static final int GLASS_STOP = 0xffb4234a;
    static final int GLASS_ON_PRIMARY = 0xffffffff;

    // Dynamic island palette (obsidian frosted capsule for contrast on any wallpaper).
    private static final int ISLAND_BG = 0xe811151d;
    private static final int ISLAND_BORDER = 0x3bffffff;
    private static final int USER_TEXT = 0xffffd7a2;
    private static final int USER_TAG_BG = 0x33ffba63;
    private static final int ASSISTANT_TEXT = 0xffa8d9ff;
    private static final int ASSISTANT_TAG_BG = 0x335cb2ff;
    private static final int STATUS_TEXT = 0xffdce8f5;

    private static final long DIALOG_DWELL_MS = 3800L;
    private static final long STATUS_DWELL_MS = 2400L;
    private static final int MAX_CAPTION_CHARS = 240;

    private final Context context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = this::refreshIsland;

    private boolean visible;
    private boolean closed;
    private String mode = "idle";
    private String role = "status";
    private String text = "";
    private long captionUntilMs;

    private LinearLayout islandRoot;
    private TextView islandTag;
    private TextView islandText;
    private PulseDot islandDot;
    private WindowManager.LayoutParams islandParams;
    private boolean islandAttached;

    private EdgeGlowView glowView;
    private WindowManager.LayoutParams glowParams;
    private boolean glowAttached;

    DesktopHud(Context context, WindowManager windows) {
        this.context = context;
        this.windows = windows;
    }

    void setVisible(boolean show) {
        if (closed || visible == show) return;
        visible = show;
        if (!show) {
            main.removeCallbacks(refreshTask);
            detachIsland();
            detachGlow();
            return;
        }
        refreshGlow();
        refreshIsland();
    }

    void setMode(String nextMode) {
        if (closed) return;
        String clean = normalizeMode(nextMode);
        if (clean.equals(mode)) return;
        mode = clean;
        if (!visible) return;
        refreshGlow();
        refreshIsland();
    }

    void setSubtitle(String nextRole, String rawText) {
        if (closed) return;
        String cleanRole = normalizeRole(nextRole);
        String cleanText = collapseSingleLine(rawText);
        if (cleanText.isEmpty()) {
            if (cleanRole.equals(role)) {
                text = "";
                captionUntilMs = 0L;
                if (visible) refreshIsland();
            }
            return;
        }
        role = cleanRole;
        text = cleanText;
        long dwell = "status".equals(cleanRole) ? STATUS_DWELL_MS : DIALOG_DWELL_MS;
        captionUntilMs = SystemClock.uptimeMillis() + dwell;
        if (visible) refreshIsland();
    }

    void onConfigurationChanged() {
        if (closed || !visible) return;
        if (islandAttached && islandRoot != null && islandParams != null) {
            positionIsland(islandParams);
            safeUpdate(islandRoot, islandParams);
        }
        if (glowAttached && glowView != null && glowParams != null) {
            safeUpdate(glowView, glowParams);
        }
    }

    void close() {
        closed = true;
        visible = false;
        main.removeCallbacks(refreshTask);
        detachIsland();
        detachGlow();
        islandRoot = null;
        islandTag = null;
        islandText = null;
        islandDot = null;
        glowView = null;
    }

    private void refreshGlow() {
        if (visible && "working".equals(mode)) {
            attachGlow();
        } else {
            detachGlow();
        }
    }

    private void refreshIsland() {
        main.removeCallbacks(refreshTask);
        if (closed || !visible) {
            detachIsland();
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean hasCaption = !text.isEmpty() && now < captionUntilMs;
        boolean activeMode = !"idle".equals(mode);
        if (!hasCaption && !activeMode) {
            detachIsland();
            return;
        }

        String displayRole;
        String displayText;
        if (hasCaption) {
            displayRole = role;
            displayText = text;
        } else {
            displayRole = "status";
            displayText = modeLabel(mode);
        }

        if (!attachIsland()) return;

        int accent = modeAccent(mode, displayRole);
        boolean animateDot = activeMode;
        islandDot.update(accent, animateDot);

        if ("user".equals(displayRole)) {
            islandTag.setVisibility(View.VISIBLE);
            islandTag.setText("你");
            islandTag.setTextColor(USER_TEXT);
            islandTag.setBackground(pillDrawable(USER_TAG_BG, 0, dp(7)));
            islandText.setTextColor(USER_TEXT);
            islandText.setEllipsize(TextUtils.TruncateAt.START);
            islandRoot.setContentDescription("你：" + displayText);
        } else if ("assistant".equals(displayRole)) {
            islandTag.setVisibility(View.VISIBLE);
            islandTag.setText("AI");
            islandTag.setTextColor(ASSISTANT_TEXT);
            islandTag.setBackground(pillDrawable(ASSISTANT_TAG_BG, 0, dp(7)));
            islandText.setTextColor(ASSISTANT_TEXT);
            islandText.setEllipsize(TextUtils.TruncateAt.START);
            islandRoot.setContentDescription("助手：" + displayText);
        } else {
            islandTag.setVisibility(View.GONE);
            islandText.setTextColor(STATUS_TEXT);
            islandText.setEllipsize(TextUtils.TruncateAt.END);
            islandRoot.setContentDescription(displayText);
        }

        if (!displayText.contentEquals(islandText.getText())) {
            islandText.setText(displayText);
        }

        positionIsland(islandParams);
        safeUpdate(islandRoot, islandParams);

        if (hasCaption) {
            long delay = Math.max(50L, captionUntilMs - now);
            main.postDelayed(refreshTask, delay);
        }
    }

    private boolean attachIsland() {
        if (islandAttached && islandRoot != null && islandRoot.isAttachedToWindow()) {
            return true;
        }
        if (windows == null) return false;
        detachIsland();
        if (islandRoot == null) {
            LinearLayout pill = new LinearLayout(context);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(dp(11), dp(7), dp(13), dp(7));
            pill.setBackground(pillDrawable(ISLAND_BG, ISLAND_BORDER, dp(18)));
            pill.setElevation(dp(8));
            pill.setClickable(false);
            pill.setFocusable(false);

            islandDot = new PulseDot(context);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
            dotLp.rightMargin = dp(7);
            pill.addView(islandDot, dotLp);

            islandTag = new TextView(context);
            islandTag.setTextSize(10f);
            islandTag.setSingleLine(true);
            islandTag.setIncludeFontPadding(false);
            islandTag.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            islandTag.setPadding(dp(5), dp(2), dp(5), dp(2));
            LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(-2, -2);
            tagLp.rightMargin = dp(6);
            pill.addView(islandTag, tagLp);

            islandText = new TextView(context);
            islandText.setTextSize(12.5f);
            islandText.setSingleLine(true);
            islandText.setIncludeFontPadding(false);
            islandText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            islandText.setHorizontallyScrolling(true);
            islandText.setMaxWidth(dp(268));
            pill.addView(islandText, new LinearLayout.LayoutParams(-2, -2));

            islandRoot = pill;
        }

        if (islandParams == null) {
            islandParams = nonTouchableParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            islandParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        }
        positionIsland(islandParams);
        islandRoot.setAlpha(0f);
        islandRoot.setTranslationY(-dp(8));
        try {
            windows.addView(islandRoot, islandParams);
            islandAttached = true;
            if (ValueAnimator.areAnimatorsEnabled()) {
                islandRoot.animate().alpha(1f).translationY(0f).setDuration(190L)
                        .setInterpolator(new DecelerateInterpolator(1.5f)).start();
            } else {
                islandRoot.setAlpha(1f);
                islandRoot.setTranslationY(0f);
            }
            return true;
        } catch (WindowManager.BadTokenException | SecurityException | IllegalArgumentException err) {
            islandAttached = false;
            return false;
        }
    }

    private void positionIsland(WindowManager.LayoutParams params) {
        if (windows == null) return;
        WindowMetrics metrics = windows.getCurrentWindowMetrics();
        Rect bounds = metrics.getBounds();
        int topInset = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).top;
        params.y = Math.max(dp(10), topInset + dp(6));
        int maxTextWidth = Math.max(dp(120), Math.min(dp(280), bounds.width() - dp(104)));
        if (islandText != null) islandText.setMaxWidth(maxTextWidth);
    }

    private void detachIsland() {
        if (islandDot != null) islandDot.setAnimating(false);
        if (!islandAttached || islandRoot == null) {
            islandAttached = false;
            return;
        }
        islandRoot.animate().cancel();
        try {
            windows.removeViewImmediate(islandRoot);
        } catch (IllegalArgumentException ignored) {
            // Window may already be detached during service teardown.
        }
        islandAttached = false;
    }

    private void attachGlow() {
        if (glowAttached && glowView != null && glowView.isAttachedToWindow()) {
            glowView.setActive(true);
            return;
        }
        if (windows == null) return;
        if (glowView == null) {
            glowView = new EdgeGlowView(context);
        }
        if (glowParams == null) {
            glowParams = nonTouchableParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            glowParams.gravity = Gravity.TOP | Gravity.LEFT;
        }
        try {
            windows.addView(glowView, glowParams);
            glowAttached = true;
            glowView.setActive(true);
        } catch (WindowManager.BadTokenException | SecurityException | IllegalArgumentException err) {
            glowAttached = false;
            glowView.setActive(false);
        }
    }

    private void detachGlow() {
        if (glowView != null) glowView.setActive(false);
        if (!glowAttached || glowView == null) {
            glowAttached = false;
            return;
        }
        try {
            windows.removeViewImmediate(glowView);
        } catch (IllegalArgumentException ignored) {
            // Window may already be detached.
        }
        glowAttached = false;
    }

    private WindowManager.LayoutParams nonTouchableParams(int width, int height) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
        params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.setFitInsetsTypes(0);
        params.alpha = safeWindowAlpha();
        return params;
    }

    /**
     * Untouchable overlays must stay below the system's obscuring-opacity limit or Android 12+
     * blocks touches to the app underneath. Two HUD windows overlap (glow + island), so each
     * is capped so the combined opacity stays within the limit and at most 0.75.
     */
    private float safeWindowAlpha() {
        float max = 0.8f;
        try {
            android.hardware.input.InputManager im =
                    context.getSystemService(android.hardware.input.InputManager.class);
            if (im != null) max = im.getMaximumObscuringOpacityForTouch();
        } catch (RuntimeException ignored) {
            // keep the platform default
        }
        max = Math.min(max, 0.75f);
        double perWindow = 1.0 - Math.sqrt(Math.max(0.0, 1.0 - max));
        // Strictly below the limit so floating point never reaches it.
        return (float) Math.max(0.05, Math.min(0.5, perWindow - 0.01));
    }

    private void safeUpdate(View view, WindowManager.LayoutParams params) {
        if (windows == null || view == null || !view.isAttachedToWindow()) return;
        try {
            windows.updateViewLayout(view, params);
        } catch (IllegalArgumentException ignored) {
            // Detached concurrently.
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable pillDrawable(int fill, int stroke, int radiusPx) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radiusPx);
        if (stroke != 0) drawable.setStroke(1, stroke);
        return drawable;
    }

    static String normalizeMode(String raw) {
        if (raw == null) return "idle";
        switch (raw) {
            case "working":
            case "recording":
            case "transcribing":
            case "calling":
            case "holding":
                return raw;
            default:
                return "idle";
        }
    }

    static String normalizeRole(String raw) {
        if ("user".equals(raw)) return "user";
        if ("assistant".equals(raw)) return "assistant";
        return "status";
    }

    static String modeLabel(String mode) {
        switch (mode) {
            case "working":
                return "处理中…";
            case "recording":
                return "单次录音中…";
            case "transcribing":
                return "正在转写…";
            case "calling":
                return "持续通话中";
            case "holding":
                return "按住说话中";
            default:
                return "待命";
        }
    }

    private static int modeAccent(String mode, String role) {
        if ("user".equals(role)) return USER_TEXT;
        if ("assistant".equals(role)) return ASSISTANT_TEXT;
        switch (mode) {
            case "recording":
                return 0xff34d399;
            case "transcribing":
                return 0xfffbbf24;
            case "calling":
                return 0xff38bdf8;
            case "holding":
                return 0xff4ade80;
            case "working":
                return 0xff60a5fa;
            default:
                return 0xff94a3b8;
        }
    }

    static String collapseSingleLine(String raw) {
        if (raw == null) return "";
        String collapsed = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
                .replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= MAX_CAPTION_CHARS) return collapsed;
        return collapsed.substring(collapsed.length() - MAX_CAPTION_CHARS);
    }

    /** Small status indicator dot with gentle pulse when an operation is active. */
    private static final class PulseDot extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Runnable frame = new Runnable() {
            @Override public void run() {
                if (!animating || !isAttachedToWindow()) return;
                invalidate();
                postDelayed(this, 66L);
            }
        };
        private int color = 0xff60a5fa;
        private boolean animating;

        PulseDot(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void update(int color, boolean animate) {
            boolean changed = this.color != color;
            this.color = color;
            setAnimating(animate);
            if (changed) invalidate();
        }

        void setAnimating(boolean animate) {
            boolean next = animate && ValueAnimator.areAnimatorsEnabled();
            if (animating == next) return;
            animating = next;
            removeCallbacks(frame);
            if (next && isAttachedToWindow()) post(frame);
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (animating) {
                removeCallbacks(frame);
                post(frame);
            }
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(frame);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float maxR = Math.min(cx, cy);
            float pulse = animating
                    ? (float) (0.5 + 0.5 * Math.sin(SystemClock.uptimeMillis() % 1400L * Math.PI / 700.0))
                    : 0.25f;
            paint.setColor(Color.argb(Math.round(45 + 75 * pulse),
                    Color.red(color), Color.green(color), Color.blue(color)));
            canvas.drawCircle(cx, cy, maxR * (0.72f + 0.28f * pulse), paint);
            paint.setColor(color);
            canvas.drawCircle(cx, cy, maxR * 0.50f, paint);
        }
    }

    /** Subtle breathing blue perimeter glow shown ONLY while working. */
    private static final class EdgeGlowView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float thickness;
        private Shader topShader;
        private Shader bottomShader;
        private Shader leftShader;
        private Shader rightShader;
        private int lastW;
        private int lastH;
        private boolean active;
        private final Runnable frame = new Runnable() {
            @Override public void run() {
                if (!active || !isAttachedToWindow()) return;
                invalidate();
                postDelayed(this, 50L);
            }
        };

        EdgeGlowView(Context context) {
            super(context);
            this.thickness = 15f * context.getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setClickable(false);
            setFocusable(false);
        }

        void setActive(boolean value) {
            if (active == value) return;
            active = value;
            removeCallbacks(frame);
            if (value && isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled()) {
                post(frame);
            }
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (active && ValueAnimator.areAnimatorsEnabled()) {
                removeCallbacks(frame);
                post(frame);
            }
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(frame);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (!active) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (w != lastW || h != lastH || topShader == null) {
                lastW = w;
                lastH = h;
                int outer = 0x703b82f6;
                int mid = 0x2860a5fa;
                int clear = 0x0060a5fa;
                int[] colors = new int[]{outer, mid, clear};
                float[] stops = new float[]{0f, 0.42f, 1f};
                topShader = new LinearGradient(0, 0, 0, thickness, colors, stops, Shader.TileMode.CLAMP);
                bottomShader = new LinearGradient(0, h, 0, h - thickness, colors, stops, Shader.TileMode.CLAMP);
                leftShader = new LinearGradient(0, 0, thickness, 0, colors, stops, Shader.TileMode.CLAMP);
                rightShader = new LinearGradient(w, 0, w - thickness, 0, colors, stops, Shader.TileMode.CLAMP);
            }

            float breath = ValueAnimator.areAnimatorsEnabled()
                    ? (float) (0.62 + 0.38 * Math.sin(SystemClock.uptimeMillis() % 2400L * Math.PI / 1200.0))
                    : 0.78f;
            int alpha = Math.max(0, Math.min(255, Math.round(breath * 215f)));
            paint.setAlpha(alpha);

            paint.setShader(topShader);
            canvas.drawRect(0, 0, w, thickness, paint);
            paint.setShader(bottomShader);
            canvas.drawRect(0, h - thickness, w, h, paint);
            paint.setShader(leftShader);
            canvas.drawRect(0, 0, thickness, h, paint);
            paint.setShader(rightShader);
            canvas.drawRect(w - thickness, 0, w, h, paint);

            // Crisp hairline outer rim for definition without obscuring screen edges.
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, thickness * 0.14f));
            paint.setColor(Color.argb(Math.round(breath * 125f), 110, 185, 255));
            canvas.drawRect(1f, 1f, w - 1f, h - 1f, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    /** Vector icons rendered with Canvas (no emoji, accessible monochrome glyphs). */
    static final class IconDrawable extends Drawable {
        enum Kind { MIC, CALL, KEYBOARD, SETTINGS, STOP, HIDE, CLOSE, SEND }

        private final Kind kind;
        private final int sizePx;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF oval = new RectF();

        IconDrawable(Kind kind, int color, int sizePx) {
            this.kind = kind;
            this.sizePx = sizePx;
            paint.setColor(color);
            paint.setStrokeWidth(1.75f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            canvas.save();
            canvas.translate(b.left, b.top);
            canvas.scale(b.width() / 24f, b.height() / 24f);
            paint.setStyle(Paint.Style.STROKE);
            switch (kind) {
                case MIC:
                    canvas.drawRoundRect(8.5f, 2.8f, 15.5f, 14.0f, 3.5f, 3.5f, paint);
                    oval.set(5.5f, 6.4f, 18.5f, 18.4f);
                    canvas.drawArc(oval, 0, 180, false, paint);
                    canvas.drawLine(12f, 18.4f, 12f, 21.0f, paint);
                    canvas.drawLine(8.6f, 21.0f, 15.4f, 21.0f, paint);
                    break;
                case CALL:
                    // Distinct live voice waveform bars representing continuous call.
                    canvas.drawLine(4.5f, 10.2f, 4.5f, 13.8f, paint);
                    canvas.drawLine(8.2f, 6.4f, 8.2f, 17.6f, paint);
                    canvas.drawLine(12.0f, 3.6f, 12.0f, 20.4f, paint);
                    canvas.drawLine(15.8f, 6.8f, 15.8f, 17.2f, paint);
                    canvas.drawLine(19.5f, 10.0f, 19.5f, 14.0f, paint);
                    break;
                case KEYBOARD:
                    canvas.drawRoundRect(2.7f, 5.6f, 21.3f, 18.4f, 3f, 3f, paint);
                    for (int x = 7; x <= 17; x += 5) {
                        canvas.drawPoint(x, 9.8f, paint);
                        canvas.drawPoint(x, 12.6f, paint);
                    }
                    canvas.drawLine(9.2f, 15.5f, 14.8f, 15.5f, paint);
                    break;
                case SETTINGS:
                    canvas.drawCircle(12f, 12f, 3.1f, paint);
                    canvas.drawCircle(12f, 12f, 6.6f, paint);
                    for (int i = 0; i < 8; i++) {
                        double angle = i * Math.PI / 4.0;
                        float cos = (float) Math.cos(angle);
                        float sin = (float) Math.sin(angle);
                        canvas.drawLine(12f + cos * 6.6f, 12f + sin * 6.6f,
                                12f + cos * 9.3f, 12f + sin * 9.3f, paint);
                    }
                    break;
                case STOP:
                    canvas.drawRoundRect(4.0f, 4.0f, 20.0f, 20.0f, 4.2f, 4.2f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawRoundRect(8.9f, 8.9f, 15.1f, 15.1f, 1.2f, 1.2f, paint);
                    break;
                case HIDE:
                    // Eye-off symbol for hiding the floating orb.
                    path.reset();
                    path.moveTo(2.8f, 12f);
                    path.quadTo(12f, 4.2f, 21.2f, 12f);
                    path.quadTo(12f, 19.8f, 2.8f, 12f);
                    path.close();
                    canvas.drawPath(path, paint);
                    canvas.drawCircle(12f, 12f, 2.6f, paint);
                    canvas.drawLine(4.6f, 4.6f, 19.4f, 19.4f, paint);
                    break;
                case CLOSE:
                    canvas.drawLine(6.8f, 6.8f, 17.2f, 17.2f, paint);
                    canvas.drawLine(6.8f, 17.2f, 17.2f, 6.8f, paint);
                    break;
                case SEND:
                    canvas.drawLine(12f, 19.0f, 12f, 5.2f, paint);
                    path.reset();
                    path.moveTo(5.8f, 11.2f);
                    path.lineTo(12f, 5.0f);
                    path.lineTo(18.2f, 11.2f);
                    canvas.drawPath(path, paint);
                    break;
            }
            canvas.restore();
        }

        @Override public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public int getIntrinsicWidth() {
            return sizePx;
        }

        @Override public int getIntrinsicHeight() {
            return sizePx;
        }
    }
}
