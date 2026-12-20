package ai.agentos.nativeprobe;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;

/**
 * 52dp circular frosted-glass floating orb for DesktopOverlay.
 * Pure visual view: gesture handling and actions are owned by DesktopOverlay.
 * Animates at low frame rate only while active or while context usage changes,
 * and stops scheduling immediately when idle, invisible, or detached.
 */
public final class DesktopBall extends View {
    private static final String MODE_IDLE = "idle";
    private static final String MODE_WORKING = "working";
    private static final String MODE_RECORDING = "recording";
    private static final String MODE_TRANSCRIBING = "transcribing";
    private static final String MODE_CALLING = "calling";
    private static final String MODE_HOLDING = "holding";

    private static final String MODEL_LABEL = "Terra";
    private static final float ORB_DP = 52f;
    private static final long FILL_DURATION_MS = 560L;
    private static final long RIPPLE_SETTLE_MS = 960L;
    private static final long FRAME_FAST_MS = 33L;
    private static final long FRAME_VOICE_MS = 50L;
    private static final long FRAME_SHIMMER_MS = 66L;

    private static final int WAVE_SEGMENTS = 16;
    private static final float[] BAR_BASE = new float[] {0.42f, 0.78f, 1.0f, 0.72f, 0.46f};
    private static final float[] BAR_PHASE = new float[] {0.0f, 1.15f, 2.3f, 3.45f, 4.6f};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipCircle = new Path();
    private final Path frontWave = new Path();
    private final Path backWave = new Path();
    private final RectF arcBounds = new RectF();
    private final RectF barRect = new RectF();
    private final Matrix shimmerMatrix = new Matrix();

    private final float density;
    private final int defaultSizePx;

    private final Runnable frameTask = new Runnable() {
        @Override public void run() {
            frameScheduled = false;
            if (canAnimate() && needsAnimation(SystemClock.uptimeMillis())) {
                invalidate();
            }
        }
    };

    private String mode = MODE_IDLE;
    private int usage = -1;
    private float previousFill = 0f;
    private float targetFill = -1f;
    private long usageChangedAt;
    private long modeStartedAt;
    private boolean frameScheduled;

    // Geometry cached on size change.
    private float viewSize;
    private float cx;
    private float cy;
    private float bodyRadius;
    private float innerRadius;
    private float maxPulseRadius;

    // Shaders cached on size change.
    private Shader shadowShader;
    private Shader idleGlassShader;
    private Shader activeGlassShader;
    private Shader callingGlassShader;
    private Shader holdingGlassShader;
    private Shader backWaterShader;
    private Shader frontWaterShader;
    private Shader topGlossShader;
    private Shader bottomBounceShader;
    private Shader shimmerShader;

    public DesktopBall(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        defaultSizePx = Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, ORB_DP, context.getResources().getDisplayMetrics()));

        paint.setDither(true);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setColor(0xdc1d4163);

        textPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        textPaint.setFontFeatureSettings("tnum");
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xf20a2c4f);

        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        updateContentDescription();
    }

    public void state(String mode) {
        String next = normalizeMode(mode);
        if (this.mode.equals(next)) return;
        this.mode = next;
        modeStartedAt = SystemClock.uptimeMillis();
        updateContentDescription();
        invalidate();
        syncAnimation();
    }

    public void usage(int percent) {
        int next = percent < 0 ? -1 : Math.min(100, percent);
        if (usage == next) return;
        long now = SystemClock.uptimeMillis();
        if (next < 0) {
            previousFill = 0f;
            targetFill = -1f;
            usageChangedAt = 0L;
        } else {
            previousFill = targetFill < 0f ? 0f : interpolatedFill(now);
            targetFill = next / 100f;
            usageChangedAt = now;
        }
        usage = next;
        updateContentDescription();
        invalidate();
        syncAnimation();
    }

    private static String normalizeMode(String raw) {
        if (raw == null) return MODE_IDLE;
        switch (raw) {
            case MODE_WORKING:
            case MODE_RECORDING:
            case MODE_TRANSCRIBING:
            case MODE_CALLING:
            case MODE_HOLDING:
                return raw;
            case MODE_IDLE:
            default:
                return MODE_IDLE;
        }
    }

    private boolean isActiveMode() {
        return !MODE_IDLE.equals(mode);
    }

    private boolean isVoiceMode() {
        return MODE_RECORDING.equals(mode)
                || MODE_HOLDING.equals(mode)
                || MODE_CALLING.equals(mode);
    }

    private boolean isUsageAnimating(long now) {
        return targetFill >= 0f && usageChangedAt > 0L && now - usageChangedAt < RIPPLE_SETTLE_MS;
    }

    private boolean canAnimate() {
        return isAttachedToWindow()
                && getWindowVisibility() == VISIBLE
                && getVisibility() == VISIBLE
                && getAlpha() > 0f
                && ValueAnimator.areAnimatorsEnabled();
    }

    private boolean needsAnimation(long now) {
        return isActiveMode() || isUsageAnimating(now);
    }

    private void syncAnimation() {
        if (!canAnimate()) {
            stopAnimation();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (needsAnimation(now)) {
            scheduleNextFrame(now);
        } else {
            stopAnimation();
        }
    }

    private void scheduleNextFrame(long now) {
        if (frameScheduled) return;
        long delay;
        if (isUsageAnimating(now)) {
            delay = FRAME_FAST_MS;
        } else if (isVoiceMode()) {
            delay = FRAME_VOICE_MS;
        } else {
            delay = FRAME_SHIMMER_MS;
        }
        frameScheduled = true;
        postDelayed(frameTask, delay);
    }

    private void stopAnimation() {
        if (frameScheduled) {
            removeCallbacks(frameTask);
            frameScheduled = false;
        }
    }

    private void updateContentDescription() {
        String stateText;
        switch (mode) {
            case MODE_WORKING:
                stateText = "处理中";
                break;
            case MODE_RECORDING:
                stateText = "录音中";
                break;
            case MODE_TRANSCRIBING:
                stateText = "转写中";
                break;
            case MODE_CALLING:
                stateText = "通话中";
                break;
            case MODE_HOLDING:
                stateText = "按住说话中";
                break;
            case MODE_IDLE:
            default:
                stateText = "待命";
                break;
        }
        String usageText = usage < 0 ? "上下文未知" : "上下文 " + usage + "%";
        setContentDescription("悬浮球，" + stateText + "，模型 " + MODEL_LABEL + "，" + usageText);
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
                resolveSize(defaultSizePx, widthMeasureSpec),
                resolveSize(defaultSizePx, heightMeasureSpec));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        syncAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        stopAnimation();
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        syncAnimation();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        syncAnimation();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        viewSize = Math.min(w, h);
        cx = w * 0.5f;
        cy = h * 0.5f;
        bodyRadius = viewSize * 0.455f;
        innerRadius = bodyRadius - Math.max(1f, viewSize * 0.02f);
        maxPulseRadius = viewSize * 0.494f;

        clipCircle.reset();
        if (bodyRadius <= 0f) return;
        clipCircle.addCircle(cx, cy, bodyRadius, Path.Direction.CW);

        float top = cy - bodyRadius;
        float bottom = cy + bodyRadius;
        float left = cx - bodyRadius;
        float right = cx + bodyRadius;

        shadowShader = new RadialGradient(
                cx, cy + viewSize * 0.014f, viewSize * 0.498f,
                new int[] {0x00133657, 0x26133657, 0x12133657, 0x00133657},
                new float[] {0.72f, 0.87f, 0.94f, 1f},
                Shader.TileMode.CLAMP);

        // Luminous cool-white glass modeled on DockGlass, with subtle mode tints.
        idleGlassShader = new LinearGradient(
                left, top, right, bottom,
                new int[] {0xf6fafeff, 0xede2effc, 0xf2d9e4f3},
                new float[] {0f, 0.52f, 1f},
                Shader.TileMode.CLAMP);
        activeGlassShader = new LinearGradient(
                left, top, right, bottom,
                new int[] {0xf7f4fbff, 0xedd6eefc, 0xf2c5e2f7},
                new float[] {0f, 0.52f, 1f},
                Shader.TileMode.CLAMP);
        callingGlassShader = new LinearGradient(
                left, top, right, bottom,
                new int[] {0xf7f2faff, 0xedcee8fe, 0xf2bedbf9},
                new float[] {0f, 0.5f, 1f},
                Shader.TileMode.CLAMP);
        holdingGlassShader = new LinearGradient(
                left, top, right, bottom,
                new int[] {0xf7f2fdf9, 0xedd0f3e7, 0xf2bce8dc},
                new float[] {0f, 0.52f, 1f},
                Shader.TileMode.CLAMP);

        backWaterShader = new LinearGradient(
                cx, top, cx, bottom,
                new int[] {0x70c7eeff, 0x809fd5f0, 0x888db1e4},
                new float[] {0f, 0.55f, 1f},
                Shader.TileMode.CLAMP);
        frontWaterShader = new LinearGradient(
                left, top, right, bottom,
                new int[] {0xa6bceeff, 0xbd8fcbe9, 0xc982a9e0},
                new float[] {0f, 0.5f, 1f},
                Shader.TileMode.CLAMP);

        topGlossShader = new LinearGradient(
                cx, top, cx, top + bodyRadius * 1.02f,
                new int[] {0xcaffffff, 0x42ffffff, 0x00ffffff},
                new float[] {0f, 0.52f, 1f},
                Shader.TileMode.CLAMP);
        bottomBounceShader = new LinearGradient(
                cx, cy + bodyRadius * 0.25f, cx, bottom,
                new int[] {0x00dff6ff, 0x52dcf6ff},
                new float[] {0f, 1f},
                Shader.TileMode.CLAMP);

        float bandHalf = bodyRadius * 0.48f;
        shimmerShader = new LinearGradient(
                -bandHalf, 0f, bandHalf, 0f,
                new int[] {0x00ffffff, 0x62dff6ff, 0x99ffffff, 0x62bceeff, 0x00ffffff},
                new float[] {0f, 0.34f, 0.5f, 0.66f, 1f},
                Shader.TileMode.CLAMP);

        labelPaint.setTextSize(viewSize * 0.162f);
        labelPaint.setShadowLayer(Math.max(0.8f, density * 0.9f), 0f, Math.max(0.3f, density * 0.35f), 0xb8ffffff);

        textPaint.setTextSize(viewSize * 0.212f);
        textPaint.setShadowLayer(Math.max(0.9f, density * 1.0f), 0f, Math.max(0.3f, density * 0.35f), 0xc8ffffff);
    }

    @Override protected void onDraw(Canvas canvas) {
        if (bodyRadius <= 0f || idleGlassShader == null) return;
        long now = SystemClock.uptimeMillis();
        boolean animate = canAnimate() && needsAnimation(now);

        drawOuterHaloAndRings(canvas, now, animate);

        canvas.save();
        canvas.clipPath(clipCircle);

        // Glass body fill.
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(selectGlassShader());
        canvas.drawCircle(cx, cy, bodyRadius, paint);

        // Liquid water wave representing context usage.
        float fill = targetFill < 0f ? -1f : (animate ? interpolatedFill(now) : targetFill);
        if (fill > 0f) {
            drawWater(canvas, fill, now, animate);
        }

        // Subtle working shimmer band inside the glass.
        if (MODE_WORKING.equals(mode)) {
            drawShimmerSweep(canvas, now, animate);
        }

        // Upper specular gloss and lower internal bounce light.
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(topGlossShader);
        canvas.drawRect(cx - bodyRadius, cy - bodyRadius, cx + bodyRadius, cy + bodyRadius * 0.04f, paint);
        paint.setShader(bottomBounceShader);
        canvas.drawRect(cx - bodyRadius, cy + bodyRadius * 0.25f, cx + bodyRadius, cy + bodyRadius, paint);

        canvas.restore();

        drawGlassRimsAndHighlights(canvas, now, animate);
        drawCenterContent(canvas, now, animate);

        if (animate) {
            scheduleNextFrame(now);
        }
    }

    private Shader selectGlassShader() {
        switch (mode) {
            case MODE_HOLDING:
                return holdingGlassShader;
            case MODE_CALLING:
                return callingGlassShader;
            case MODE_WORKING:
            case MODE_RECORDING:
            case MODE_TRANSCRIBING:
                return activeGlassShader;
            case MODE_IDLE:
            default:
                return idleGlassShader;
        }
    }

    private void drawOuterHaloAndRings(Canvas canvas, long now, boolean animate) {
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(shadowShader);
        paint.setAlpha(255);
        canvas.drawCircle(cx, cy, viewSize * 0.498f, paint);
        paint.setShader(null);

        if (!isVoiceMode()) return;

        int ringRgb;
        long periodMs;
        if (MODE_HOLDING.equals(mode)) {
            ringRgb = 0x10a37f;
            periodMs = 1200L;
        } else if (MODE_CALLING.equals(mode)) {
            ringRgb = 0x1f6fd8;
            periodMs = 1650L;
        } else {
            ringRgb = 0x1d8fd6;
            periodMs = 1450L;
        }

        paint.setStyle(Paint.Style.STROKE);
        float strokeMax = Math.max(1f, viewSize * 0.024f);
        float basePhase = animate ? ((now - modeStartedAt) % periodMs) / (float) periodMs : 0.35f;
        for (int i = 0; i < 2; i++) {
            float p = basePhase + i * 0.5f;
            if (p >= 1f) p -= 1f;
            float eased = 1f - (1f - p) * (1f - p);
            float r = bodyRadius - viewSize * 0.008f + (maxPulseRadius - bodyRadius) * eased;
            int alpha = Math.round((1f - eased) * (MODE_HOLDING.equals(mode) ? 168f : 148f));
            if (alpha <= 2) continue;
            paint.setStrokeWidth(strokeMax * (1f - 0.35f * eased));
            paint.setColor((alpha << 24) | ringRgb);
            canvas.drawCircle(cx, cy, r, paint);
        }
    }

    private void drawWater(Canvas canvas, float fill, long now, boolean animate) {
        float clamped = Math.max(0f, Math.min(1f, fill));
        float top = cy - bodyRadius;
        float bottom = cy + bodyRadius;
        float diameter = bodyRadius * 2f;
        float surface = bottom - clamped * diameter;
        float edgeFade = Math.min(1f, Math.min(clamped, 1f - clamped) * 10f);

        float rippleBoost = 1f;
        if (animate && isUsageAnimating(now)) {
            float settle = Math.max(0f, 1f - (now - usageChangedAt) / (float) RIPPLE_SETTLE_MS);
            rippleBoost = 1f + 0.85f * settle * settle;
        }
        float amplitude = diameter * 0.056f * edgeFade * rippleBoost;

        double basePhase = animate
                ? ((now % 5400L) / 5400.0) * Math.PI * 2.0
                : 0.95;

        // Back wave for liquid depth.
        buildWavePath(backWave, surface - amplitude * 0.28f, amplitude * 0.72f, basePhase + 2.15, 1.15f, bottom);
        paint.setShader(backWaterShader);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        canvas.drawPath(backWave, paint);

        // Front wave with luminous meniscus crest.
        buildWavePath(frontWave, surface, amplitude, basePhase, 1.0f, bottom);
        paint.setShader(frontWaterShader);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        canvas.drawPath(frontWave, paint);

        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, viewSize * 0.021f));
        paint.setColor(0xeef6ffff);
        // Stroke only the crest curve by tracing without bottom closure.
        buildWaveCrest(frontWave, surface, amplitude, basePhase, 1.0f);
        canvas.drawPath(frontWave, paint);
    }

    private void buildWavePath(Path out, float surface, float amplitude, double phase,
                               float frequency, float bottom) {
        buildWaveCrest(out, surface, amplitude, phase, frequency);
        out.lineTo(cx + bodyRadius + 1f, bottom + 1f);
        out.lineTo(cx - bodyRadius - 1f, bottom + 1f);
        out.close();
    }

    private void buildWaveCrest(Path out, float surface, float amplitude, double phase, float frequency) {
        out.reset();
        float left = cx - bodyRadius - 1f;
        float span = bodyRadius * 2f + 2f;
        for (int i = 0; i <= WAVE_SEGMENTS; i++) {
            float t = i / (float) WAVE_SEGMENTS;
            float x = left + span * t;
            float y = surface + amplitude * (float) Math.sin(phase + t * Math.PI * 2.0 * frequency);
            if (i == 0) out.moveTo(x, y);
            else out.lineTo(x, y);
        }
    }

    private void drawShimmerSweep(Canvas canvas, long now, boolean animate) {
        float t = animate ? ((now - modeStartedAt) % 2300L) / 2300f : 0.42f;
        float travel = (t - 0.5f) * bodyRadius * 3.1f;
        shimmerMatrix.reset();
        shimmerMatrix.postRotate(-26f);
        shimmerMatrix.postTranslate(cx + travel, cy);
        shimmerShader.setLocalMatrix(shimmerMatrix);

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(shimmerShader);
        paint.setAlpha(255);
        canvas.drawCircle(cx, cy, bodyRadius, paint);
        paint.setShader(null);
    }

    private void drawGlassRimsAndHighlights(Canvas canvas, long now, boolean animate) {
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);

        // Crisp DockGlass white outer rim.
        float rimWidth = Math.max(1f, viewSize * 0.02f);
        paint.setStrokeWidth(rimWidth);
        paint.setColor(0xf2ffffff);
        canvas.drawCircle(cx, cy, bodyRadius - rimWidth * 0.5f, paint);

        // Upper-left and lower-right specular glass arcs.
        float inset = bodyRadius * 0.145f;
        arcBounds.set(cx - bodyRadius + inset, cy - bodyRadius + inset,
                cx + bodyRadius - inset, cy + bodyRadius - inset);
        paint.setStrokeWidth(Math.max(1f, viewSize * 0.024f));
        paint.setColor(0xefffffff);
        canvas.drawArc(arcBounds, 198f, 76f, false, paint);
        paint.setStrokeWidth(Math.max(0.8f, viewSize * 0.014f));
        paint.setColor(0x94ffffff);
        canvas.drawArc(arcBounds, 20f, 40f, false, paint);

        // Active rim states.
        if (isVoiceMode()) {
            float pulse = animate ? (float) (0.5 + 0.5 * Math.sin((now - modeStartedAt) * Math.PI / 680.0)) : 0.65f;
            float activeWidth = Math.max(1.5f, viewSize * (0.032f + 0.009f * pulse));
            int alpha = Math.round(156f + 68f * pulse);
            int rgb;
            int dotColor;
            if (MODE_HOLDING.equals(mode)) {
                rgb = 0x10a37f;
                dotColor = 0xff0d9472;
            } else if (MODE_CALLING.equals(mode)) {
                rgb = 0x1e6ed8;
                dotColor = 0xff1a64c8;
            } else {
                rgb = 0x2292d6;
                dotColor = 0xff187ec7;
            }
            paint.setStrokeWidth(activeWidth);
            paint.setColor((alpha << 24) | rgb);
            canvas.drawCircle(cx, cy, bodyRadius - activeWidth * 0.5f - 0.5f, paint);

            // Top status dot matching DockGlass.
            float dotY = cy - bodyRadius * 0.72f;
            float dotR = Math.max(1.6f, viewSize * 0.042f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xe8ffffff);
            canvas.drawCircle(cx, dotY, dotR * 1.45f, paint);
            paint.setColor(dotColor);
            canvas.drawCircle(cx, dotY, dotR, paint);
        } else if (MODE_WORKING.equals(mode)) {
            float angle = animate ? ((now - modeStartedAt) % 1800L) / 1800f * 360f : 230f;
            float arcW = Math.max(1.4f, viewSize * 0.032f);
            float r = innerRadius - arcW * 0.45f;
            arcBounds.set(cx - r, cy - r, cx + r, cy + r);
            paint.setStrokeWidth(arcW * 1.35f);
            paint.setColor(0x3a209ce8);
            canvas.drawArc(arcBounds, angle - 78f, 78f, false, paint);
            paint.setStrokeWidth(arcW);
            paint.setColor(0xd81f8fe0);
            canvas.drawArc(arcBounds, angle - 52f, 52f, false, paint);
            // Bright orbiting pearl head.
            double rad = Math.toRadians(angle);
            float hx = cx + r * (float) Math.cos(rad);
            float hy = cy + r * (float) Math.sin(rad);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xf8ffffff);
            canvas.drawCircle(hx, hy, arcW * 0.72f, paint);
        } else if (MODE_TRANSCRIBING.equals(mode)) {
            float angle = animate ? ((now - modeStartedAt) % 2400L) / 2400f * 360f : 120f;
            float arcW = Math.max(1.3f, viewSize * 0.028f);
            float r = innerRadius - arcW * 0.4f;
            arcBounds.set(cx - r, cy - r, cx + r, cy + r);
            paint.setStrokeWidth(arcW);
            paint.setColor(0xbb2b8fd6);
            canvas.drawArc(arcBounds, angle, 56f, false, paint);
            paint.setColor(0x8838a9df);
            canvas.drawArc(arcBounds, angle + 180f, 56f, false, paint);
        }
    }

    private void drawCenterContent(Canvas canvas, long now, boolean animate) {
        boolean showBars = isVoiceMode();
        boolean showDots = MODE_TRANSCRIBING.equals(mode);
        float shiftUp = (showBars || showDots) ? viewSize * 0.045f : 0f;

        float labelBaseline = cy - viewSize * 0.045f - shiftUp;
        canvas.drawText(MODEL_LABEL, cx, labelBaseline, labelPaint);

        if (usage >= 0) {
            float valueBaseline = cy + viewSize * 0.175f - shiftUp;
            canvas.drawText(usage + "%", cx, valueBaseline, textPaint);
        } else {
            drawUnknownGlyph(canvas, cy + viewSize * 0.118f - shiftUp);
        }

        if (showBars) {
            drawSoundBars(canvas, cy + viewSize * 0.278f, now, animate);
        } else if (showDots) {
            drawTranscribingDots(canvas, cy + viewSize * 0.272f, now, animate);
        }
    }

    private void drawUnknownGlyph(Canvas canvas, float y) {
        // Refined centered dash with tiny flanking pearls for crisp legibility at 52dp.
        float dashHalf = viewSize * 0.068f;
        float stroke = Math.max(1.1f, viewSize * 0.027f);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke + Math.max(0.8f, density * 0.8f));
        paint.setColor(0xa6ffffff);
        canvas.drawLine(cx - dashHalf, y, cx + dashHalf, y, paint);
        paint.setStrokeWidth(stroke);
        paint.setColor(0xd2143a60);
        canvas.drawLine(cx - dashHalf, y, cx + dashHalf, y, paint);

        paint.setStyle(Paint.Style.FILL);
        float dotOffset = dashHalf + viewSize * 0.048f;
        float dotR = Math.max(0.8f, viewSize * 0.014f);
        paint.setColor(0x961d4a75);
        canvas.drawCircle(cx - dotOffset, y, dotR, paint);
        canvas.drawCircle(cx + dotOffset, y, dotR, paint);
    }

    private void drawSoundBars(Canvas canvas, float centerY, long now, boolean animate) {
        int barColor;
        double speed;
        if (MODE_HOLDING.equals(mode)) {
            barColor = 0xea0b8566;
            speed = 135.0;
        } else if (MODE_CALLING.equals(mode)) {
            barColor = 0xe81762c4;
            speed = 195.0;
        } else {
            barColor = 0xe81478be;
            speed = 160.0;
        }

        float barW = Math.max(1.4f, viewSize * 0.036f);
        float gap = viewSize * 0.036f;
        float maxH = viewSize * 0.128f;
        float minH = Math.max(barW, viewSize * 0.042f);
        float startX = cx - (BAR_BASE.length * barW + (BAR_BASE.length - 1) * gap) * 0.5f;
        double t = animate ? (now - modeStartedAt) / speed : 0.7;

        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        float corner = barW * 0.5f;
        for (int i = 0; i < BAR_BASE.length; i++) {
            float wave = (float) (0.5 + 0.5 * Math.sin(t + BAR_PHASE[i]));
            float h = minH + (maxH - minH) * BAR_BASE[i] * (0.38f + 0.62f * wave);
            float x = startX + i * (barW + gap);
            float halfH = h * 0.5f;
            // Subtle pale backing for contrast over the water wave.
            paint.setColor(0x9effffff);
            barRect.set(x - 0.5f, centerY - halfH - 0.5f, x + barW + 0.5f, centerY + halfH + 0.5f);
            canvas.drawRoundRect(barRect, corner + 0.5f, corner + 0.5f, paint);

            paint.setColor(barColor);
            barRect.set(x, centerY - halfH, x + barW, centerY + halfH);
            canvas.drawRoundRect(barRect, corner, corner, paint);
        }
    }

    private void drawTranscribingDots(Canvas canvas, float centerY, long now, boolean animate) {
        float gap = viewSize * 0.074f;
        float baseR = Math.max(1f, viewSize * 0.021f);
        double t = animate ? (now - modeStartedAt) / 210.0 : 1.0;

        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 3; i++) {
            float phase = (float) (0.5 + 0.5 * Math.sin(t - i * 1.15));
            float x = cx + (i - 1) * gap;
            float r = baseR * (0.78f + 0.34f * phase);
            int alpha = Math.round(108f + 132f * phase);
            paint.setColor(Color.argb(alpha, 24, 114, 186));
            canvas.drawCircle(x, centerY, r, paint);
        }
    }

    private float interpolatedFill(long now) {
        if (targetFill < 0f) return -1f;
        if (usageChangedAt <= 0L) return targetFill;
        float elapsed = now - usageChangedAt;
        if (elapsed >= FILL_DURATION_MS) return targetFill;
        float t = Math.max(0f, elapsed / (float) FILL_DURATION_MS);
        float eased = 1f - (1f - t) * (1f - t) * (1f - t);
        return previousFill + (targetFill - previousFill) * eased;
    }
}
