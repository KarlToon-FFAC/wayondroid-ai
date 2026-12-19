package ai.agentos.console;

import android.accessibilityservice.AccessibilityService;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

final class LiveFeedback {
    private static final String TAG = "AgentOSFeedback";
    private static final String RUNNING = "RUNNING task";
    private static final String REALTIME = "RUNNING realtime";
    private static final long HOLD_MS = 4700;
    private static final long FADE_MS = 650;
    private static final long WORK_LEASE_MS = 8500;
    private static final long WORK_PULSE_MS = 1800;
    private static final Pattern AUTH_TEXT = Pattern.compile(
            "\\b[A-Z0-9]{4,6}-[A-Z0-9]{4,6}\\b|(?i:auth\\.openai\\.com|\\b(?:sk-|sess-)[a-z0-9_-]+"
            + "|\\bbearer\\s|access[_ -]?token|refresh[_ -]?token|device[_ -]?code|api[_ -]?key)|设备码|验证码");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final WindowManager windows;
    private final File response;
    private final File realtimeStatus;
    private final File realtimeWork;
    private final ConversationHistory history;
    private final GlowView surface;
    private final SpeechGuide guide;
    private List<ConversationHistory.Entry> displayedHistory = Collections.emptyList();
    private String status;
    private long nextRead;
    private boolean reading;
    private boolean closed;
    private boolean attached;
    private boolean suppressed;
    private boolean active;
    private boolean realtimeMode;
    private long realtimeCueUntil;
    private long captionUntil;
    private String deferredAction = "";
    private boolean permissionWindow;
    private long retryAttachAt;

    LiveFeedback(AccessibilityService service) {
        guide = new SpeechGuide(service);
        windows = service.getSystemService(WindowManager.class);
        File directory = service.getFilesDir();
        response = new File(directory, "response");
        realtimeStatus = new File(directory, "rt.status");
        realtimeWork = new File(directory, "rt.work");
        history = new ConversationHistory(directory);
        surface = new GlowView(service);
    }

    void update(long now, boolean hidden) {
        if (closed) return;
        setSuppressed(hidden || permissionWindow);
        if (!reading && now >= nextRead) {
            reading = true;
            String callId = VoiceSessionService.currentCallId();
            nextRead = now + (active || RUNNING.equals(status) || REALTIME.equals(status) ? 200 : 500);
            reader.execute(() -> {
                String state = readFirstLine(response, 48);
                boolean working = (callId != null || REALTIME.equals(state)) && readRealtimeWork(callId);
                List<ConversationHistory.Entry> entries;
                try {
                    entries = history.read();
                } catch (IOException ignored) {
                    entries = null;
                }
                List<ConversationHistory.Entry> snapshot = entries;
                main.post(() -> {
                    reading = false;
                    if (closed) return;
                    String current = VoiceSessionService.currentCallId();
                    if (!java.util.Objects.equals(callId, current)) {
                        nextRead = 0;
                        realtimeCueUntil = 0;
                        return;
                    }
                    // The generic response file also carries settings/task
                    // notices. Only this live call owns its work heartbeat.
                    accept(current == null ? state : REALTIME, working, snapshot, SystemClock.uptimeMillis());
                });
            });
        }
        render(now);
    }

    void setPermissionWindow(boolean visible) {
        permissionWindow = visible;
        if (visible) setSuppressed(true);
    }

    boolean isPermissionWindow() {
        return permissionWindow;
    }

    private void setSuppressed(boolean hidden) {
        if (suppressed == hidden) return;
        suppressed = hidden;
        if (hidden) {
            surface.clearGestures();
            if (!active) surface.clear();
            detach();
        }
    }

    void gesture(int x1, int y1, int x2, int y2, long duration) {
        long now = SystemClock.uptimeMillis();
        if (!readyForCue(now)) return;
        surface.addGesture(x1, y1, x2, y2, duration, now);
    }

    void cancelledGesture() {
        surface.cancelLatestGesture(SystemClock.uptimeMillis());
    }

    void key(int code) {
        long now = SystemClock.uptimeMillis();
        if (!readyForCue(now)) return;
        switch (code) {
            case KeyEvent.KEYCODE_BACK: surface.key(local("返回", "Back"), now); break;
            case KeyEvent.KEYCODE_HOME: surface.key(local("主屏幕", "Home"), now); break;
            case KeyEvent.KEYCODE_APP_SWITCH: surface.key(local("最近任务", "Recent apps"), now); break;
            default: break;
        }
    }

    private boolean readyForCue(long now) {
        if (closed || suppressed) return false;
        if (REALTIME.equals(status) || VoiceSessionService.isRealtimeActive()) {
            realtimeCueUntil = now + WORK_PULSE_MS;
            if (!active) beginRealtime(now);
        } else if (!active) {
            if (!RUNNING.equals(status)) return false;
            begin(now);
        }
        render(now);
        return attached;
    }

    void close() {
        closed = true;
        guide.close();
        reader.shutdownNow();
        detach();
        surface.clear();
    }

    private static String readFirstLine(File file, int limit) {
        try (BufferedReader input = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            StringBuilder line = new StringBuilder();
            for (int count = 0; count < limit; count++) {
                int value = input.read();
                if (value < 0 || value == '\n') return line.toString().trim();
                line.append((char) value);
            }
            return "";
        } catch (java.nio.file.NoSuchFileException ignored) {
            return "";
        } catch (IOException ignored) {
            return null;
        }
    }

    private boolean readRealtimeWork(String callId) {
        String session = readFirstLine(realtimeStatus, 128);
        if (callId != null && (session == null || !session.startsWith(callId + " "))) return false;
        String work = readFirstLine(realtimeWork, 128);
        return realtimeWorkIsCurrent(session, work, System.currentTimeMillis() - realtimeWork.lastModified());
    }

    static boolean realtimeWorkIsCurrent(String session, String work, long age) {
        if (session == null || work == null || age < 0) return false;
        int split = session.indexOf(' ');
        if (split <= 0) return false;
        String state = session.substring(split + 1);
        if (!"CONNECTING".equals(state) && !"READY".equals(state)) return false;
        String prefix = session.substring(0, split + 1);
        return (age < WORK_LEASE_MS && work.equals(prefix + "RUNNING"))
                || (age < WORK_PULSE_MS && work.equals(prefix + "PULSE"));
    }

    private void accept(String state, boolean working, List<ConversationHistory.Entry> entries, long now) {
        if (state == null) return;
        List<ConversationHistory.Entry> next = entries == null ? displayedHistory : entries;
        guide.update(state, next);
        if (REALTIME.equals(state) || (realtimeMode && "STOPPING".equals(state))) {
            if (!realtimeMode && active) {
                active = false;
                surface.clear();
            }
            realtimeMode = true;
            if (working) realtimeCueUntil = Math.max(realtimeCueUntil, now + 450);
            boolean showEdge = working || now < realtimeCueUntil;
            if (showEdge && !active) {
                beginRealtime(now);
            } else if (!showEdge && active) {
                active = false;
                surface.finishEdge(now);
            }
            status = state;
            displayedHistory = next;
            render(now);
            return;
        }
        if (realtimeMode) {
            realtimeMode = false;
            realtimeCueUntil = 0;
            active = false;
            surface.clear();
        }
        if (status == null) {
            // A reconnect can show the active edge without replaying an old caption.
            status = state;
            displayedHistory = next;
            if (RUNNING.equals(state)) {
                begin(now);
                render(now);
            }
            return;
        }
        if (!active) {
            deferredAction = "";
            captionUntil = 0;
        }
        String latest = newestPublic(next, displayedHistory, now);
        boolean running = RUNNING.equals(state) || ("STOPPING".equals(state) && active);
        if (running) {
            if (!active && (!state.equals(status) || !latest.isEmpty())) begin(now);
            // Realtime audio already publishes its user/assistant transcript to
            // the voice capsule. Do not create a second copy from chat history.
            if (active && !latest.isEmpty() && !VoiceSessionService.isRealtimeActive()) {
                surface.caption(latest, now);
            }
        } else if (active) {
            active = false;
            if (suppressed) {
                surface.clear();
            } else {
                String finalText = "DONE task".equals(state) ? finalCaption(next) : "";
                if (finalText.isEmpty()) {
                    if ("ERROR".equals(state)) finalText = local("任务未完成", "Task did not finish");
                    else if ("STOPPED".equals(state)) finalText = local("任务已停止", "Task stopped");
                    else finalText = local("任务已完成", "Task finished");
                }
                surface.finish(finalText, now);
            }
        }
        status = state;
        displayedHistory = next;
        render(now);
    }

    private void begin(long now) {
        active = true;
        surface.begin(local("正在执行任务…", "Running task…"), now);
    }

    private void beginRealtime(long now) {
        realtimeMode = true;
        active = true;
        surface.begin("", now);
    }

    private String newestPublic(List<ConversationHistory.Entry> entries, List<ConversationHistory.Entry> previous, long now) {
        // Several tool events can arrive in one frame. Keep the spoken-language
        // update visible long enough to read and coalesce intermediate actions.
        if (entries == previous) return takeActionCaption(now);
        String action = "";
        Map<String, ConversationHistory.Entry> old = new HashMap<>();
        for (ConversationHistory.Entry entry : previous) old.put(entry.key, entry);
        for (int i = entries.size() - 1; i >= 0; i--) {
            ConversationHistory.Entry entry = entries.get(i);
            if (entry.role.equals("user")) break;
            if ((entry.role.equals("assistant") || entry.isActivity()) && !entry.equals(old.get(entry.key))) {
                String text = safeCaption(entry.text);
                if (text.isEmpty()) continue;
                if (entry.role.equals("tool")) {
                    if (action.isEmpty()) action = text;
                    continue;
                }
                if (entry.role.equals("progress") && text.equals("正在处理…") && !action.isEmpty()) continue;
                captionUntil = now + Math.min(6000, 1100 + text.codePointCount(0, text.length()) * 85L);
                deferredAction = action;
                return text;
            }
        }
        if (!action.isEmpty()) deferredAction = action;
        return takeActionCaption(now);
    }

    private String takeActionCaption(long now) {
        if (now < captionUntil) return "";
        String result = deferredAction;
        deferredAction = "";
        return result;
    }

    private String finalCaption(List<ConversationHistory.Entry> entries) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            ConversationHistory.Entry entry = entries.get(i);
            if (entry.role.equals("user")) break;
            if (entry.role.equals("assistant")) return safeCaption(entry.text);
        }
        return "";
    }

    private static String safeCaption(String original) {
        if (original.isEmpty() || AUTH_TEXT.matcher(original).find()) return "";
        String value = SPACE.matcher(original).replaceAll(" ").trim();
        int points = value.codePointCount(0, value.length());
        return points <= 100 ? value : value.substring(0, value.offsetByCodePoints(0, 99)) + "…";
    }

    private void render(long now) {
        if (attached && surface.getParent() == null) attached = false;
        surface.updateMotionPreference();
        if (suppressed || !surface.visible(now)) {
            detach();
            return;
        }
        if (!attached && now >= retryAttachAt) {
            WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            layout.gravity = Gravity.TOP | Gravity.LEFT;
            layout.setTitle("AgentOS live task feedback");
            if (Build.VERSION.SDK_INT >= 28) {
                layout.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            if (Build.VERSION.SDK_INT >= 30) layout.setFitInsetsTypes(0);
            try {
                windows.addView(surface, layout);
                attached = true;
            } catch (WindowManager.BadTokenException | SecurityException error) {
                retryAttachAt = now + 5000;
                Log.w(TAG, "Could not show task feedback", error);
            }
        }
    }

    private void detach() {
        if (!attached) return;
        attached = false;
        try {
            windows.removeViewImmediate(surface);
        } catch (IllegalArgumentException ignored) {
            // The window token may have been removed as the service disconnects.
        }
    }

    private static String local(String simplified, String english) {
        return Locale.getDefault().getLanguage().equals("zh") ? simplified : english;
    }

    private static final class GlowView extends View {
        private static final int SAPPHIRE = 0xff3567dc;
        private static final int ELECTRIC = 0xff518fff;
        private static final int SKY = 0xffa6dfff;
        private static final int NAVY = 0xff08182e;
        private static final int PANEL_BLUE = 0xff112c50;
        private static final int TEXT_BLUE = 0xfff1f7ff;
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Matrix gradientRotation = new Matrix();
        private final RectF edge = new RectF();
        private final RectF pill = new RectF();
        private final int[] origin = new int[2];
        private final Gesture[] gestures = new Gesture[4];
        private final float density;
        private SweepGradient gradient;
        private LinearGradient panelGradient;
        private boolean animated = ValueAnimator.areAnimatorsEnabled();
        private boolean edgeOnly;
        private String caption = "";
        private String lineOne = "";
        private float pillWidth, targetWidth;
        private String key = "";
        private int latestGesture = -1;
        private long started;
        private long captionStarted;
        private long finished = -1;
        private long keyStarted;
        private int topInset;

        GlowView(AccessibilityService service) {
            super(service);
            density = getResources().getDisplayMetrics().density;
            topInset = (int) dp(24);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setFocusable(false);
            setClickable(false);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            text.setTextSize(dp(13));
            brush.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            topInset = Math.max(insets.getSystemWindowInsetTop(), (int) dp(22));
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                topInset = Math.max(topInset, insets.getDisplayCutout().getSafeInsetTop());
            }
            return super.onApplyWindowInsets(insets);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            edge.set(dp(2), dp(2), w - dp(2), h - dp(2));
            gradient = new SweepGradient(w / 2f, h / 2f,
                    new int[]{SAPPHIRE, ELECTRIC, SKY, ELECTRIC, SAPPHIRE, ELECTRIC, SKY, SAPPHIRE},
                    new float[]{0, .16f, .27f, .38f, .54f, .70f, .79f, 1});
            panelGradient = new LinearGradient(w / 2f - dp(165), 0, w / 2f + dp(165), 0,
                    NAVY, PANEL_BLUE, Shader.TileMode.CLAMP);
            layoutCaption();
        }

        void updateMotionPreference() {
            boolean enabled = ValueAnimator.areAnimatorsEnabled();
            if (enabled != animated) {
                animated = enabled;
                invalidate();
            }
        }

        void begin(String value, long now) {
            started = now;
            finished = -1;
            edgeOnly = value.isEmpty();
            clearGestures();
            caption = "";
            if (edgeOnly) invalidate();
            else caption(value, now);
        }

        void caption(String value, long now) {
            if (caption.equals(value)) return;
            caption = value;
            if (VoiceSessionService.isRunning()) FloatingSessionControls.showAgentCaption(value);
            captionStarted = now;
            layoutCaption();
            invalidate();
        }

        void finish(String value, long now) {
            caption(value, now);
            finished = now;
            invalidate();
        }

        void finishEdge(long now) {
            finished = now;
            invalidate();
        }

        boolean visible(long now) {
            if (edgeOnly) return finished < 0 || (animated && now - finished < FADE_MS);
            return !caption.isEmpty() && (finished < 0 || now - finished < HOLD_MS + (animated ? FADE_MS : 0));
        }

        void clear() {
            edgeOnly = false;
            caption = "";
            clearGestures();
        }

        void clearGestures() {
            for (int i = 0; i < gestures.length; i++) gestures[i] = null;
            latestGesture = -1;
            key = "";
        }

        void addGesture(float x1, float y1, float x2, float y2, long duration, long now) {
            getLocationOnScreen(origin);
            latestGesture = (latestGesture + 1) % gestures.length;
            gestures[latestGesture] = new Gesture(
                    x1 - origin[0], y1 - origin[1], x2 - origin[0], y2 - origin[1], duration, now);
            invalidate();
        }

        void cancelLatestGesture(long now) {
            if (latestGesture < 0) return;
            Gesture latest = gestures[latestGesture];
            if (latest == null) return;
            if (animated) latest.cancelled = now;
            else gestures[latestGesture] = null;
            invalidate();
        }

        void key(String label, long now) {
            key = label;
            keyStarted = now;
            invalidate();
        }

        private void layoutCaption() {
            lineOne = caption;
            targetWidth = Math.min(Math.max(dp(112), text.measureText(lineOne) + dp(46)),
                    Math.max(dp(80), Math.min(dp(322), getWidth() - dp(28))));
            if (pillWidth <= 0) pillWidth = dp(96);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long now = SystemClock.uptimeMillis();
            if (!visible(now) || gradient == null) return;
            float fade = finished < 0 || !animated ? 1 : 1 - unit((now - finished - HOLD_MS) / (float) FADE_MS);
            float entrance = animated ? unit((now - started) / 240f) : 1;
            float edgeFade = finished < 0 ? entrance
                    : animated ? entrance * (1 - unit((now - finished) / (float) (edgeOnly ? FADE_MS : 1000))) : 0;
            drawEdge(canvas, now, edgeFade);
            long nextCueExpiry = drawGestures(canvas, now, fade);
            drawPill(canvas, now, fade * entrance);
            if (animated) {
                postInvalidateDelayed(33);
            } else if (nextCueExpiry != Long.MAX_VALUE) {
                postInvalidateDelayed(nextCueExpiry - now);
            }
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) invalidate();
        }

        private void drawEdge(Canvas canvas, long now, float alpha) {
            if (alpha <= 0) return;
            float angle = animated ? (now % 9600L) * 360f / 9600f : 0;
            gradientRotation.setRotate(angle, getWidth() / 2f, getHeight() / 2f);
            gradient.setLocalMatrix(gradientRotation);
            brush.setShader(gradient);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(dp(12));
            brush.setAlpha(Math.round(27 * alpha));
            canvas.drawRoundRect(edge, dp(27), dp(27), brush);
            brush.setStrokeWidth(dp(6));
            brush.setAlpha(Math.round(61 * alpha));
            canvas.drawRoundRect(edge, dp(27), dp(27), brush);
            brush.setStrokeWidth(dp(2));
            brush.setAlpha(Math.round(220 * alpha));
            canvas.drawRoundRect(edge, dp(27), dp(27), brush);
            brush.setShader(null);
        }

        private long drawGestures(Canvas canvas, long now, float fade) {
            long nextExpiry = Long.MAX_VALUE;
            for (int i = 0; i < gestures.length; i++) {
                Gesture mark = gestures[i];
                if (mark == null) continue;
                long age = now - mark.started;
                long lifetime = mark.tap ? 660 : mark.duration + 460;
                long expires = mark.started + lifetime;
                if (mark.cancelled > 0) expires = Math.min(expires, mark.cancelled + 150);
                if (now >= expires) {
                    gestures[i] = null;
                    continue;
                }
                nextExpiry = Math.min(nextExpiry, expires);
                float alpha = fade * (mark.cancelled > 0 ? 1 - unit((now - mark.cancelled) / 150f) : 1);
                if (mark.tap) drawTap(canvas, mark, age, lifetime, alpha);
                else drawSwipe(canvas, mark, age, alpha);
            }
            if (!key.isEmpty() && now - keyStarted < 950) {
                drawKey(canvas, now, fade);
                nextExpiry = Math.min(nextExpiry, keyStarted + 950);
            }
            return nextExpiry;
        }

        private void drawTap(Canvas canvas, Gesture mark, long age, long lifetime, float alpha) {
            float progress = animated ? unit(age / (float) lifetime) : .18f;
            float eased = 1 - (1 - progress) * (1 - progress);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(dp(3));
            brush.setColor(withAlpha(SAPPHIRE, 173 * (1 - progress) * alpha));
            canvas.drawCircle(mark.x1, mark.y1, dp(10 + 26 * eased), brush);
            brush.setStrokeWidth(dp(2));
            brush.setColor(withAlpha(SKY, 255 * (1 - progress) * alpha));
            canvas.drawCircle(mark.x1, mark.y1, dp(8 + 27 * eased), brush);
            brush.setStrokeWidth(dp(1));
            brush.setColor(withAlpha(ELECTRIC, 194 * (1 - progress) * alpha));
            canvas.drawCircle(mark.x1, mark.y1, dp(5 + 14 * eased), brush);
        }

        private void drawSwipe(Canvas canvas, Gesture mark, long age, float alpha) {
            float head = animated ? unit(age / (float) mark.duration) : 1;
            float tail = animated ? Math.max(0, head - .56f) : 0;
            float x = mark.x1 + (mark.x2 - mark.x1) * head;
            float y = mark.y1 + (mark.y2 - mark.y1) * head;
            float tailX = mark.x1 + (mark.x2 - mark.x1) * tail;
            float tailY = mark.y1 + (mark.y2 - mark.y1) * tail;
            float light = animated ? alpha * (1 - unit((age - mark.duration) / 460f)) : alpha;
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(dp(10));
            brush.setColor(withAlpha(NAVY, 155 * light));
            canvas.drawLine(tailX, tailY, x, y, brush);
            brush.setStrokeWidth(dp(6));
            brush.setColor(withAlpha(SAPPHIRE, 204 * light));
            canvas.drawLine(tailX, tailY, x, y, brush);
            brush.setStrokeWidth(dp(2.4f));
            brush.setColor(withAlpha(ELECTRIC, 250 * light));
            canvas.drawLine(tailX, tailY, x, y, brush);
            brush.setStyle(Paint.Style.FILL);
            brush.setColor(withAlpha(SKY, 247 * light));
            canvas.drawCircle(x, y, dp(3.5f), brush);
        }

        private void drawKey(Canvas canvas, long now, float fade) {
            float alpha = animated ? fade * (1 - unit((now - keyStarted - 570) / 380f)) : fade;
            float x = getWidth() / 2f;
            float y = getHeight() - dp(48);
            float half = text.measureText(key) / 2f + dp(15);
            brush.setStyle(Paint.Style.FILL);
            brush.setColor(withAlpha(PANEL_BLUE, 230 * alpha));
            canvas.drawRoundRect(x - half, y - dp(14), x + half, y + dp(14), dp(13), dp(13), brush);
            text.setColor(withAlpha(SKY, 250 * alpha));
            canvas.drawText(key, x - text.measureText(key) / 2f, y + dp(5), text);
        }

        private void drawPill(Canvas canvas, long now, float alpha) {
            // The voice capsule owns speech, transcript, and assistant captions
            // during a session. Keep this full-screen overlay for gesture/edge
            // cues only, avoiding a second top island (including while the
            // capsule is in its first layout pass).
            if (edgeOnly || alpha <= 0 || VoiceSessionService.isRunning()
                    || FloatingSessionControls.feedbackTopInsetPx() > 0) return;
            float delta = targetWidth - pillWidth;
            pillWidth = !animated || Math.abs(delta) < 0.8f ? targetWidth : pillWidth + delta * 0.25f;
            float width = pillWidth;
            float left = (getWidth() - width) / 2f;
            float top = topInset + dp(3);
            pill.set(left, top, left + width, top + dp(34));
            brush.setStyle(Paint.Style.FILL);
            brush.setShader(null);
            brush.setColor(withAlpha(0xff06070a, 250 * alpha));
            canvas.drawRoundRect(pill, dp(17), dp(17), brush);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(dp(.7f));
            brush.setColor(withAlpha(0xffc1dcff, 48 * alpha));
            canvas.drawRoundRect(pill, dp(17), dp(17), brush);
            brush.setStyle(Paint.Style.FILL);
            float pulse = finished < 0 && animated ? .7f + .3f * (float)Math.cos(now / 375.0) : .85f;
            brush.setColor(withAlpha(SAPPHIRE, 135 * pulse * alpha));
            canvas.drawCircle(left + dp(15), top + dp(17), dp(5), brush);
            brush.setColor(withAlpha(SKY, 255 * alpha));
            canvas.drawCircle(left + dp(15), top + dp(17), dp(2.8f), brush);
            text.setColor(withAlpha(0xffb4d9ff, 255 * alpha));
            int end = animated ? boundary(lineOne, (int)Math.min(lineOne.length(), Math.max(0,(now - captionStarted) / 38))) : lineOne.length();
            float start = left + dp(27);
            float available = Math.max(0, width - dp(40));
            canvas.save();
            canvas.clipRect(start,top,left+width-dp(12),pill.bottom);
            float scroll = Math.max(0, text.measureText(lineOne,0,end) - available);
            canvas.drawText(lineOne,0,end,start-scroll,top+dp(17)-(text.ascent()+text.descent())/2,text);
            canvas.restore();
        }

        private static int boundary(String text, int end) {
            return end > 0 && end < text.length() && Character.isLowSurrogate(text.charAt(end)) ? end - 1 : end;
        }

        private float dp(float value) { return value * density; }

        private static float unit(float value) { return Math.max(0, Math.min(1, value)); }

        private static int withAlpha(int color, float alpha) {
            return color & 0x00ffffff | Math.round(alpha) << 24;
        }
    }

    private static final class Gesture {
        final float x1, y1, x2, y2;
        final long duration, started;
        final boolean tap;
        long cancelled;

        Gesture(float x1, float y1, float x2, float y2, long duration, long started) {
            this.x1 = x1;
            this.y1 = y1;
            this.x2 = x2;
            this.y2 = y2;
            this.duration = Math.max(1, duration);
            this.started = started;
            tap = x1 == x2 && y1 == y2;
        }
    }
}
