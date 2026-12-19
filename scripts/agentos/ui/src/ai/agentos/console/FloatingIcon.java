package ai.agentos.console;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;

final class FloatingIcon extends Drawable {
    enum Kind { SPARK, GLINT, BOLT, CLOSE, MICROPHONE, KEYBOARD, NEW_CHAT, SETTINGS, OPEN, STOP, SEND }

    private final Kind kind;
    private final int size;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Orb orb;
    private final Runnable frame = () -> {
        frameScheduled = false;
        if (isVisible()) invalidateSelf();
    };
    private int alpha = 255;
    private boolean frameScheduled;
    private long animationStart;

    FloatingIcon(Kind kind, int color, int size) {
        this.kind = kind;
        this.size = size;
        orb = kind == Kind.SPARK ? new Orb() : null;
        paint.setColor(color);
        paint.setStrokeWidth(1.65f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        canvas.save();
        canvas.translate(bounds.left, bounds.top);
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
        if (orb != null) {
            drawOrb(canvas);
            canvas.restore();
            return;
        }
        paint.setStyle(Paint.Style.STROKE);
        switch (kind) {
            case GLINT:
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(10.5f, 2.5f);
                path.cubicTo(11.5f, 7.4f, 13.2f, 9.3f, 18.3f, 10.4f);
                path.cubicTo(13.2f, 11.5f, 11.5f, 13.4f, 10.5f, 18.4f);
                path.cubicTo(9.5f, 13.4f, 7.7f, 11.5f, 2.7f, 10.4f);
                path.cubicTo(7.7f, 9.3f, 9.5f, 7.4f, 10.5f, 2.5f);
                path.close();
                canvas.drawPath(path, paint);
                canvas.drawCircle(18.7f, 17.3f, 1.55f, paint);
                break;
            case BOLT:
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(13.2f, 1.8f);
                path.lineTo(5.2f, 13.1f);
                path.lineTo(10.4f, 13.1f);
                path.lineTo(8.3f, 22.2f);
                path.lineTo(18.8f, 9.4f);
                path.lineTo(13.4f, 9.4f);
                path.close();
                canvas.drawPath(path, paint);
                break;
            case CLOSE:
                canvas.drawLine(7, 7, 17, 17, paint);
                canvas.drawLine(7, 17, 17, 7, paint);
                break;
            case MICROPHONE:
                canvas.drawRoundRect(8.5f, 2.8f, 15.5f, 14.2f, 3.5f, 3.5f, paint);
                canvas.drawArc(5.5f, 6.5f, 18.5f, 18.5f, 0, 180, false, paint);
                canvas.drawLine(12, 18.5f, 12, 21, paint);
                canvas.drawLine(8.5f, 21, 15.5f, 21, paint);
                break;
            case KEYBOARD:
                canvas.drawRoundRect(2.7f, 5.6f, 21.3f, 18.4f, 3, 3, paint);
                for (int x = 7; x <= 17; x += 5) {
                    canvas.drawPoint(x, 10, paint);
                    canvas.drawPoint(x, 13, paint);
                }
                canvas.drawLine(9.5f, 15.5f, 14.5f, 15.5f, paint);
                break;
            case NEW_CHAT:
                path.reset();
                path.moveTo(6.8f, 4.2f);
                path.lineTo(17.2f, 4.2f);
                path.quadTo(20.5f, 4.2f, 20.5f, 7.5f);
                path.lineTo(20.5f, 13.7f);
                path.quadTo(20.5f, 17.0f, 17.2f, 17.0f);
                path.lineTo(9.8f, 17.0f);
                path.lineTo(5.6f, 20.1f);
                path.lineTo(6.1f, 17.0f);
                path.quadTo(3.5f, 16.7f, 3.5f, 13.7f);
                path.lineTo(3.5f, 7.5f);
                path.quadTo(3.5f, 4.2f, 6.8f, 4.2f);
                path.close();
                canvas.drawPath(path, paint);
                canvas.drawLine(12, 7.6f, 12, 13.6f, paint);
                canvas.drawLine(9, 10.6f, 15, 10.6f, paint);
                break;
            case OPEN:
                path.reset();
                path.moveTo(11, 5);
                path.lineTo(6.8f, 5);
                path.quadTo(4, 5, 4, 7.8f);
                path.lineTo(4, 17.2f);
                path.quadTo(4, 20, 6.8f, 20);
                path.lineTo(16.2f, 20);
                path.quadTo(19, 20, 19, 17.2f);
                path.lineTo(19, 13);
                canvas.drawPath(path, paint);
                canvas.drawLine(11, 13, 20, 4, paint);
                canvas.drawLine(14.5f, 4, 20, 4, paint);
                canvas.drawLine(20, 4, 20, 9.5f, paint);
                break;
            case STOP:
                canvas.drawRoundRect(4, 4, 20, 20, 4.2f, 4.2f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(8.8f, 8.8f, 15.2f, 15.2f, 1.1f, 1.1f, paint);
                break;
            case SETTINGS:
                canvas.drawCircle(12, 12, 3.2f, paint);
                canvas.drawCircle(12, 12, 6.8f, paint);
                for (int i = 0; i < 8; i++) {
                    double angle = i * Math.PI / 4.0;
                    float cos = (float) Math.cos(angle);
                    float sin = (float) Math.sin(angle);
                    canvas.drawLine(12 + cos * 6.8f, 12 + sin * 6.8f, 12 + cos * 9.3f, 12 + sin * 9.3f, paint);
                }
                break;
            case SEND:
                canvas.drawLine(12, 19, 12, 5, paint);
                path.reset();
                path.moveTo(5.7f, 11.2f);
                path.lineTo(12, 5);
                path.lineTo(18.3f, 11.2f);
                canvas.drawPath(path, paint);
                break;
        }
        canvas.restore();
    }

    private void drawOrb(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        if (animationStart == 0) animationStart = now;
        long elapsed = now - animationStart;
        boolean animate = alpha > 0 && isVisible() && getCallback() != null && ValueAnimator.areAnimatorsEnabled();
        double phase = animate ? elapsed % 6800 / 6800.0 : 0.13;
        orb.draw(canvas, paint, alpha, phase);
        if (animate && !frameScheduled) {
            frameScheduled = true;
            scheduleSelf(frame, now + (elapsed < 8000 ? 66 : 100));
        }
    }

    @Override public boolean setVisible(boolean visible, boolean restart) {
        if (orb != null && (!visible || restart)) {
            unscheduleSelf(frame);
            frameScheduled = false;
            if (restart) animationStart = 0;
        }
        return super.setVisible(visible, restart);
    }

    @Override public void setAlpha(int alpha) {
        this.alpha = alpha;
        paint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public int getIntrinsicWidth() { return size; }
    @Override public int getIntrinsicHeight() { return size; }

    static final class DockGlass extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF shape = new RectF();
        private final Path outline = new Path();
        private final Path wave = new Path();
        private final Runnable frame = () -> {
            pendingFrame = false;
            if (isVisible()) invalidateSelf();
        };
        private Shader blue;
        private Shader frost;
        private Shader water;
        private Shader gloss;
        private boolean frosted;
        private boolean pendingFrame;
        private int alpha = 255;
        private float previousLevel = -1;
        private float level = -1;
        private long changedAt;
        private boolean micActive;
        private boolean pttStandby;
        private boolean pttSpeaking;
        private int micLevel;

        void setFrosted(boolean value) {
            if (frosted == value) return;
            frosted = value;
            invalidateSelf();
        }

        void setLevel(float value) {
            if (Float.compare(level, value) == 0) return;
            long now = SystemClock.uptimeMillis();
            previousLevel = level < 0 ? 0 : interpolatedLevel(now);
            level = value;
            changedAt = now;
            invalidateSelf();
        }

        void setMic(boolean active, int rms) {
            setVoiceState(active, false, active, rms);
        }

        void setVoiceState(boolean sessionActive, boolean pttMode, boolean micOpen, int rms) {
            boolean nextMicActive = sessionActive && micOpen;
            boolean nextPttStandby = sessionActive && pttMode && !micOpen;
            boolean nextPttSpeaking = sessionActive && pttMode && micOpen;
            if (micActive == nextMicActive && pttStandby == nextPttStandby
                    && pttSpeaking == nextPttSpeaking && micLevel == rms) return;
            micActive = nextMicActive;
            pttStandby = nextPttStandby;
            pttSpeaking = nextPttSpeaking;
            micLevel = rms;
            invalidateSelf();
        }

        @Override protected void onBoundsChange(Rect bounds) {
            shape.set(bounds);
            outline.reset();
            float radius = shape.height() / 2;
            outline.addRoundRect(shape, radius, radius, Path.Direction.CW);
            if (shape.isEmpty()) return;
            blue = gradient(0xf4f9fdff, 0xebdfecfc, 0xf0dcd6ed);
            frost = gradient(0xe1ffffff, 0xc9e6f2ff, 0xd9e8e0f2);
            water = gradient(0xadbeedff, 0xbe99d0eb, 0xc398afe0);
            gloss = gradient(0xa8ffffff, 0x2effffff, 0x00ffffff);
        }

        @Override public void draw(Canvas canvas) {
            if (blue == null || shape.isEmpty()) return;
            long now = SystemClock.uptimeMillis();
            boolean animate = (level >= 0 || micActive || pttStandby) && alpha > 0 && isVisible() && getCallback() != null
                    && ValueAnimator.areAnimatorsEnabled();
            float fill = animate ? interpolatedLevel(now) : level;
            canvas.save();
            canvas.clipPath(outline);
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(alpha);
            paint.setShader(frosted ? frost : blue);
            canvas.drawRect(shape, paint);
            if (fill > 0) drawWater(canvas, fill, animate ? now : 0);
            paint.setAlpha(alpha);
            paint.setShader(gloss);
            canvas.drawRect(shape.left, shape.top, shape.right, shape.top + shape.height() * 0.48f, paint);
            canvas.restore();

            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1, shape.height() * 0.018f));
            setColor(0xefffffff);
            float half = paint.getStrokeWidth() / 2;
            float radius = shape.height() / 2 - half;
            canvas.drawRoundRect(shape.left + half, shape.top + half, shape.right - half,
                    shape.bottom - half, radius, radius, paint);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(Math.max(1, shape.height() * 0.025f));
            setColor(0xeeffffff);
            float inset = shape.height() * 0.085f;
            canvas.drawArc(shape.left + inset, shape.top + inset, shape.right - inset, shape.bottom - inset,
                    196, 80, false, paint);
            paint.setStrokeWidth(Math.max(1, shape.height() * 0.014f));
            setColor(0x88ffffff);
            canvas.drawArc(shape.left + inset, shape.top + inset, shape.right - inset, shape.bottom - inset,
                    19, 42, false, paint);
            if (micActive) {
                float strength = micLevel < 0 ? 0 : micLevel / 100f;
                float pulse = animate ? (float) (0.5 + 0.5 * Math.sin(now % 1600 * Math.PI / 800.0)) : 0;
                paint.setStrokeWidth(Math.max(1.8f, shape.height() * (0.036f + strength * 0.018f)));
                half = paint.getStrokeWidth() / 2 + 1;
                radius = shape.height() / 2 - half;
                if (pttSpeaking) {
                    setColor(Color.argb((int) (175 + 40 * pulse + 40 * strength), 34, 197, 94));
                } else {
                    setColor(Color.argb((int) (142 + 45 * pulse + 63 * strength), 80, 148, 206));
                }
                canvas.drawRoundRect(shape.left + half, shape.top + half, shape.right - half,
                        shape.bottom - half, radius, radius, paint);
                paint.setStyle(Paint.Style.FILL);
                setColor(pttSpeaking ? 0xff16a34a : 0xff3778ae);
                canvas.drawCircle(shape.centerX(), shape.top + shape.height() * 0.14f, shape.height() * 0.042f, paint);
            } else if (pttStandby) {
                paint.setStrokeWidth(Math.max(1.6f, shape.height() * 0.032f));
                half = paint.getStrokeWidth() / 2 + 1;
                radius = shape.height() / 2 - half;
                setColor(Color.argb(185, 245, 158, 11));
                canvas.drawRoundRect(shape.left + half, shape.top + half, shape.right - half,
                        shape.bottom - half, radius, radius, paint);
                paint.setStyle(Paint.Style.FILL);
                setColor(0xffd97706);
                canvas.drawCircle(shape.centerX(), shape.top + shape.height() * 0.14f, shape.height() * 0.037f, paint);
            }
            if (animate && (micActive || now - changedAt < 460 || level > 0 && level < 1) && !pendingFrame) {
                pendingFrame = true;
                scheduleSelf(frame, now + (now - changedAt < 460 ? 34 : 110));
            }
        }

        private void drawWater(Canvas canvas, float fill, long now) {
            float surface = shape.bottom - fill * shape.height();
            float amplitude = shape.height() * 0.072f * Math.min(1, Math.min(fill, 1 - fill) * 12);
            double phase = now % 6200 / 6200.0 * Math.PI * 2;
            wave.reset();
            for (int point = 0; point <= 12; point++) {
                float x = shape.left + shape.width() * point / 12;
                float y = surface + amplitude * (float) Math.sin(phase + point / 12.0 * Math.PI * 2);
                if (point == 0) wave.moveTo(x, y);
                else wave.lineTo(x, y);
            }
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1, shape.height() * 0.021f));
            setColor(0xe4f3ffff);
            canvas.drawPath(wave, paint);
            wave.lineTo(shape.right, shape.bottom);
            wave.lineTo(shape.left, shape.bottom);
            wave.close();
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(water);
            paint.setAlpha(alpha);
            canvas.drawPath(wave, paint);
        }

        private float interpolatedLevel(long now) {
            float time = Math.min(1, (now - changedAt) / 460f);
            float eased = 1 - (1 - time) * (1 - time) * (1 - time);
            return previousLevel + (level - previousLevel) * eased;
        }

        private Shader gradient(int top, int middle, int bottom) {
            return new LinearGradient(shape.left, shape.top, shape.right, shape.bottom,
                    new int[] {top, middle, bottom}, new float[] {0, 0.5f, 1}, Shader.TileMode.CLAMP);
        }

        private void setColor(int color) {
            paint.setColor(color);
            paint.setAlpha(Color.alpha(color) * alpha / 255);
        }

        @Override public boolean setVisible(boolean visible, boolean restart) {
            if (!visible || restart) {
                unscheduleSelf(frame);
                pendingFrame = false;
            }
            return super.setVisible(visible, restart);
        }

        @Override public void setAlpha(int value) { alpha = value; invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter value) { paint.setColorFilter(value); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class Orb {
        private final RadialGradient sapphire = new RadialGradient(8.2f, 6.1f, 17.7f,
                new int[] {0xff619bff, 0xff2866ed, 0xff153aab, 0xff081849},
                new float[] {0, 0.38f, 0.72f, 1}, Shader.TileMode.CLAMP);
        private final RadialGradient gleam = new RadialGradient(8.4f, 5.5f, 9.7f,
                new int[] {0x75bafbff, 0x2767c9ff, 0x0067c9ff},
                new float[] {0, 0.42f, 1}, Shader.TileMode.CLAMP);
        private final Path sparkle = new Path();

        Orb() {
            sparkle.moveTo(12, 6.2f);
            sparkle.cubicTo(12.7f, 10.1f, 13.7f, 11.1f, 17.4f, 12);
            sparkle.cubicTo(13.7f, 12.9f, 12.7f, 13.9f, 12, 17.8f);
            sparkle.cubicTo(11.3f, 13.9f, 10.3f, 12.9f, 6.6f, 12);
            sparkle.cubicTo(10.3f, 11.1f, 11.3f, 10.1f, 12, 6.2f);
            sparkle.close();
        }

        void draw(Canvas canvas, Paint paint, int alpha, double phase) {
            paint.setStyle(Paint.Style.FILL);
            color(paint, Color.WHITE, alpha);
            paint.setShader(sapphire);
            canvas.drawCircle(12, 12, 11.7f, paint);
            paint.setShader(gleam);
            canvas.drawCircle(12, 12, 11.6f, paint);
            paint.setShader(null);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(0.48f);
            color(paint, 0x829bd9ff, alpha);
            canvas.drawCircle(12, 12, 11.45f, paint);
            paint.setStrokeWidth(0.55f);
            color(paint, 0x78d5f5ff, alpha);
            canvas.drawArc(1.2f, 1.2f, 22.8f, 22.8f, 205, 79, false, paint);

            canvas.save();
            canvas.rotate(-32, 12, 12);
            float angle = (float) (phase * 360.0);
            paint.setStrokeWidth(0.44f);
            color(paint, 0x534fb9ff, alpha);
            canvas.drawOval(2.6f, 7.4f, 21.4f, 16.6f, paint);
            paint.setStrokeWidth(2.05f);
            color(paint, 0x2823ebff, alpha);
            canvas.drawArc(2.6f, 7.4f, 21.4f, 16.6f, angle - 66, 66, false, paint);
            paint.setStrokeWidth(0.77f);
            color(paint, 0xed70edff, alpha);
            canvas.drawArc(2.6f, 7.4f, 21.4f, 16.6f, angle - 46, 46, false, paint);
            double radians = phase * Math.PI * 2;
            float x = 12 + 9.4f * (float) Math.cos(radians);
            float y = 12 + 4.6f * (float) Math.sin(radians);
            paint.setStyle(Paint.Style.FILL);
            color(paint, 0x6958e9ff, alpha);
            canvas.drawCircle(x, y, 1.45f, paint);
            color(paint, 0xffc4f9ff, alpha);
            canvas.drawCircle(x, y, 0.65f, paint);
            canvas.restore();

            float pulse = 1 + 0.065f * (float) Math.sin(radians * 2 - 0.4);
            canvas.save();
            canvas.scale(pulse, pulse, 12, 12);
            color(paint, 0x5441deff, alpha);
            paint.setStyle(Paint.Style.FILL_AND_STROKE);
            paint.setStrokeWidth(1.15f);
            canvas.drawPath(sparkle, paint);
            paint.setStyle(Paint.Style.FILL);
            color(paint, 0xfff6fdff, alpha);
            canvas.drawPath(sparkle, paint);
            canvas.restore();
            color(paint, 0xc7bdedff, alpha);
            canvas.drawCircle(17.4f, 6.3f, 0.55f, paint);
            canvas.drawCircle(6.6f, 17.5f, 0.42f, paint);
        }

        private void color(Paint paint, int color, int alpha) {
            paint.setColor(color);
            paint.setAlpha(Color.alpha(color) * alpha / 255);
        }
    }
}
