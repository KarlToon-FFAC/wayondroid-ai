package ai.agentos.console;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.Consumer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class FloatingConsole {
    private static final int BALL_SIZE_DP = 48;
    private static final float BALL_AWAKE_ALPHA = 0.82f;
    private static final float BALL_IDLE_ALPHA = 0.62f;
    private static final long FADE_DELAY_MS = 4_000;
    private static final long TUCK_DELAY_MS = 2_300;
    private static final long PUSH_TO_TALK_HOLD_MS = FloatingButtonTouchStateMachine.LONG_PRESS_MS;
    private static final int GLASS_INK = 0xff24334e;
    private static final int GLASS_MUTED = 0xff5f7490;
    private static final int GLASS_ICON = 0xff385471;
    private static final int GLASS_ACCENT = 0xff2456bc;
    private static final int GLASS_ULTRAFAST = 0xff5240d8;
    private static final int GLASS_STOP = 0xff8b405c;
    private static final int GLASS_ON_PRIMARY = 0xffffffff;

    private final AccessibilityService context;
    private final WindowManager window;
    private final SharedPreferences position;
    private final AgentFiles files;
    private final FloatingSessionControls sessionControls;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Runnable idle = this::fadeBall;
    private final Runnable tuck = this::tuckDock;
    private final Runnable observeTask = this::observeTask;
    private final Runnable observeDock = this::observeDock;
    private final Runnable voiceChanged = this::showVoiceRing;
    private final Runnable voiceLaunchExpiry = this::clearVoiceLaunchProbe;
    private final BallDrag ballDrag;
    private final Consumer<Boolean> blurListener = this::updateFrost;
    private final int ballWidth;
    private final int ballHeight;
    private final int touchSlop;
    private final WindowManager.LayoutParams ballParams;
    private final FloatingIcon.DockGlass glass = new FloatingIcon.DockGlass();
    private final File modelsFile;
    private final File contextFile;

    private LinearLayout ball;
    private View ballHost;
    private Window glassWindow;
    private boolean blurRegistered;
    private TextView dockModel;
    private TextView dockPercent;
    private ImageView dockSpeed;
    private DockStatus telemetry = new DockStatus("", "", -1, "default");
    private boolean readingDock;
    private boolean voiceDockReserved;
    private Runnable voiceLaunchProbe;
    private boolean tucked;
    private int restX;
    private LinearLayout panel;
    private LinearLayout closingPanel;
    private WindowManager.LayoutParams panelParams;
    private EditText prompt;
    private TextView speechStatus;
    private Button voiceButton;
    private Button sendButton;
    private ValueAnimator snap;
    private FloatingVoice voice;
    private String draft = "";
    private boolean sending;
    private boolean taskRunning;
    private static volatile FloatingConsole activeInstance;
    private boolean permissionActivityOpen;
    private boolean suppressed;
    private boolean closed;

    FloatingConsole(AccessibilityService context) {
        this.context = context;
        window = context.getSystemService(WindowManager.class);
        position = context.getSharedPreferences("floating_console", Context.MODE_PRIVATE);
        files = new AgentFiles(context.getFilesDir());
        sessionControls = new FloatingSessionControls(context, window);
        suppressed = ConsoleActivity.isForeground();
        ballWidth = dp(BALL_SIZE_DP);
        ballHeight = ballWidth;
        modelsFile = new File(context.getFilesDir(), "models.json");
        contextFile = new File(context.getFilesDir(), "context.json");
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        int longPressSlop = Math.max(Math.round(touchSlop * 1.5f), dp(18));
        ballDrag = new BallDrag(touchSlop, longPressSlop);
        ballParams = overlayParams(ballWidth, ballHeight, false);
        ballParams.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (Build.VERSION.SDK_INT >= 30) ballParams.setFitInsetsTypes(0);
    }

    void show() {
        if (ball != null || closed) return;
        activeInstance = this;
        Rect safe = safeBounds();
        restX = clamp(position.getInt("x", safe.right - ballWidth), safe.left, safe.right - ballWidth);
        ballParams.x = restX;
        ballParams.y = clamp(position.getInt("y", safe.top + dp(156)), safe.top, safe.bottom - ballHeight);
        LinearLayout control = row();
        control.setGravity(Gravity.CENTER);
        control.setPadding(dp(4), dp(3), dp(4), dp(3));
        control.setBackground(new RippleDrawable(ColorStateList.valueOf(0x58ffffff), glass,
                shape(0xffffffff, BALL_SIZE_DP / 2)));
        control.setAlpha(BALL_AWAKE_ALPHA);
        control.setElevation(dp(4));
        control.setFocusable(true);
        LinearLayout readings = new LinearLayout(context);
        readings.setOrientation(LinearLayout.VERTICAL);
        readings.setGravity(Gravity.CENTER);
        readings.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        dockModel = label("", 9, GLASS_INK);
        dockModel.setSingleLine();
        dockModel.setEllipsize(TextUtils.TruncateAt.END);
        dockModel.setGravity(Gravity.CENTER);
        dockModel.setIncludeFontPadding(false);
        dockModel.setShadowLayer(dp(1), 0, dp(1), 0xc9ffffff);
        dockPercent = label("—", 12, GLASS_INK);
        dockPercent.setSingleLine();
        dockPercent.setIncludeFontPadding(false);
        dockPercent.setGravity(Gravity.CENTER);
        dockPercent.setShadowLayer(dp(1), 0, dp(1), 0xb3ffffff);
        dockSpeed = new ImageView(context);
        dockSpeed.setScaleType(ImageView.ScaleType.CENTER);
        dockSpeed.setImageDrawable(new FloatingIcon(FloatingIcon.Kind.BOLT, GLASS_ACCENT, dp(8)));
        GradientDrawable speedPlate = new GradientDrawable();
        speedPlate.setColor(0xd8ffffff);
        speedPlate.setStroke(dp(1), 0xb8ffffff);
        speedPlate.setCornerRadius(dp(6));
        dockSpeed.setBackground(speedPlate);
        dockSpeed.setPadding(dp(3), dp(1), dp(3), dp(1));
        dockSpeed.setContentDescription(label("快速模型速度", "Fast model speed"));
        dockSpeed.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        dockSpeed.setClickable(false);
        dockSpeed.setFocusable(false);
        dockSpeed.setVisibility(View.GONE);
        readings.addView(dockModel, new LinearLayout.LayoutParams(-1, -2));
        readings.addView(dockPercent, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams speedBounds = new LinearLayout.LayoutParams(dp(16), dp(10));
        speedBounds.topMargin = dp(1);
        readings.addView(dockSpeed, speedBounds);
        control.addView(readings, new LinearLayout.LayoutParams(-1, -1));
        control.setOnClickListener(view -> {
            if (tucked) {
                revealDock(true);
                wakeBall();
            } else if (panel == null) openMenu();
            else dismissPanel(true);
        });
        control.setOnTouchListener(ballDrag);
        ballHost = attachDock(control);
        ball = control;
        VoiceSessionService.addListener(voiceChanged);
        showVoiceRing();
        sessionControls.start(suppressed);
        updateBall();
        if (!suppressed) main.post(observeDock);
        wakeBall();
    }

    private View attachDock(View control) {
        if (Build.VERSION.SDK_INT >= 31 && window.isCrossWindowBlurEnabled()) {
            Dialog shell = new Dialog(context, android.R.style.Theme_Translucent_NoTitleBar);
            Window candidate = shell.getWindow();
            candidate.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            candidate.setBackgroundDrawable(shape(0x18e8efff, BALL_SIZE_DP / 2));
            candidate.setContentView(control);
            View decor = candidate.getDecorView();
            decor.setPadding(0, 0, 0, 0);
            decor.setVisibility(suppressed ? View.GONE : View.VISIBLE);
            try {
                window.addView(decor, ballParams);
                glassWindow = candidate;
            } catch (WindowManager.BadTokenException | SecurityException unavailable) {
                if (control.getParent() instanceof ViewGroup) ((ViewGroup) control.getParent()).removeView(control);
            }
            if (glassWindow != null) {
                updateFrost(true);
                window.addCrossWindowBlurEnabledListener(context.getMainExecutor(), blurListener);
                blurRegistered = true;
                return decor;
            }
        }
        control.setVisibility(suppressed ? View.GONE : View.VISIBLE);
        window.addView(control, ballParams);
        return control;
    }

    private void updateFrost(boolean enabled) {
        if (Build.VERSION.SDK_INT >= 31 && glassWindow != null) {
            glassWindow.setBackgroundBlurRadius(enabled ? dp(12) : 0);
            glass.setFrosted(enabled);
        }
    }

    void close() {
        if (activeInstance == this) activeInstance = null;
        closed = true;
        ballDrag.cancelHold();
        VoiceSessionService.removeListener(voiceChanged);
        clearVoiceLaunchProbe();
        sessionControls.close();
        main.removeCallbacks(idle);
        main.removeCallbacks(tuck);
        main.removeCallbacks(observeDock);
        cancelSnap();
        dismissPanel(false);
        if (ball != null) {
            ball.animate().cancel();
            if (Build.VERSION.SDK_INT >= 31 && blurRegistered) window.removeCrossWindowBlurEnabledListener(blurListener);
            window.removeViewImmediate(ballHost);
            ballHost = null;
            ball = null;
            glassWindow = null;
        }
        writer.shutdown();
    }

    void setSuppressed(boolean hidden) {
        if (suppressed == hidden) return;
        suppressed = hidden;
        sessionControls.setSuppressed(hidden);
        if (hidden) {
            ballDrag.cancelHold();
            main.removeCallbacks(tuck);
            cancelSnap();
            dismissPanel(false);
        }
        updateBall();
        wakeBall();
    }

    boolean isDockPressed() {
        return ballDrag.isPressed();
    }

    boolean prepareGesture(int x1, int y1, int x2, int y2) {
        if (ballHost == null) return false;
        int[] screen = new int[2];
        ballHost.getLocationOnScreen(screen);
        // Cover both the laid-out window and the position requested by a pending layout.
        int left = Math.min(screen[0], ballParams.x);
        int top = Math.min(screen[1], ballParams.y);
        int right = Math.max(screen[0], ballParams.x) + ballWidth;
        int bottom = Math.max(screen[1], ballParams.y) + ballHeight;
        if (!FloatingButtonTouchStateMachine.gestureMayCrossWindow(x1, y1, x2, y2, left, top, right, bottom)
                && (snap == null || !snap.isRunning())) return false;
        setDockTouchThrough(true);
        return true;
    }

    void restoreDockTouch() {
        setDockTouchThrough(false);
    }

    private void setDockTouchThrough(boolean enabled) {
        int mask = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        int flags = enabled ? ballParams.flags | mask : ballParams.flags & ~mask;
        if (flags == ballParams.flags) return;
        ballParams.flags = flags;
        if (ballHost != null) window.updateViewLayout(ballHost, ballParams);
    }

    private void openMenu() {
        if (!canOpen()) return;
        taskRunning = false;
        LinearLayout menu = card();
        menu.setPadding(dp(8), dp(8), dp(8), dp(8));
        panel = menu;
        buildActions();

        Rect safe = safeBounds();
        int width = Math.min(dp(268), safe.width());
        panelParams = overlayParams(width, -2, false);
        positionMenu(safe);
        if (attachPanel()) observeTask();
    }

    private void buildActions() {
        panel.removeAllViews();
        LinearLayout first = actionRow();
        addAction(first, FloatingIcon.Kind.MICROPHONE, label("语音", "Voice"), GLASS_ICON, this::openVoiceSession);
        addAction(first, FloatingIcon.Kind.KEYBOARD, label("打字", "Type"), GLASS_ICON, () -> openComposer(true));
        addAction(first, FloatingIcon.Kind.NEW_CHAT, label("新对话", "New chat"), GLASS_ICON, this::startNewChat);
        addAction(first, FloatingIcon.Kind.SETTINGS, label("设置", "Settings"), GLASS_ICON, this::openSettings);
        addAction(first, FloatingIcon.Kind.OPEN, label("打开 AgentOS", "Open AgentOS"), GLASS_ICON, this::openAgentOs);
        boolean voiceActive = VoiceSessionService.isRunning();
        if (taskRunning || voiceActive) {
            LinearLayout second = actionRow();
            second.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            addAction(second, FloatingIcon.Kind.STOP,
                    taskRunning ? label("停止", "Stop") : label("退出语音", "End voice"),
                    GLASS_STOP, () -> {
                clearVoiceLaunchProbe();
                VoiceSessionService.end(context);
                if (taskRunning) submit("stop", "");
                else dismissPanel(true);
            });
        }
    }

    private LinearLayout actionRow() {
        LinearLayout row = row();
        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private void addAction(LinearLayout row, FloatingIcon.Kind kind, String label, int color, Runnable action) {
        LinearLayout tile = new LinearLayout(context);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setFocusable(true);
        tile.setContentDescription(label);
        GradientDrawable glass = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                kind == FloatingIcon.Kind.STOP ? new int[]{0xbff9eef3, 0xb0e8cddd}
                        : kind == FloatingIcon.Kind.MICROPHONE
                        ? new int[]{0xedf5fcff, 0xd2dcecf7}
                        : new int[]{0xe5fcfcff, 0xc9e3eaf6});
        glass.setCornerRadius(dp(15));
        glass.setStroke(dp(1), 0xc4ffffff);
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(0x507f9fca), glass, null));
        tile.setOnClickListener(view -> action.run());
        pressFeedback(tile);

        ImageView icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setImageDrawable(icon(kind, color, 23));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout.LayoutParams params = kind == FloatingIcon.Kind.STOP
                ? new LinearLayout.LayoutParams(dp(46), dp(45)) : new LinearLayout.LayoutParams(0, dp(47), 1);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        row.addView(tile, params);
        if (ValueAnimator.areAnimatorsEnabled()) {
            int index = (panel.getChildCount() - 1) * 2 + row.getChildCount() - 1;
            tile.setTranslationY(dp(9));
            tile.setAlpha(0f);
            tile.animate().alpha(1f).translationY(0f).setStartDelay(45L + index * 45L)
                    .setDuration(245).setInterpolator(new DecelerateInterpolator(1.6f))
                    .withEndAction(() -> tile.animate().setStartDelay(0)).start();
        }
    }

    private void observeTask() {
        LinearLayout menu = panel;
        if (menu == null || prompt != null || closed) return;
        writer.execute(() -> {
            Boolean running = null;
            try {
                running = stopAvailable(files.read().status);
            } catch (IOException ignored) {
                // The daemon may replace the snapshot as we read.
            }
            Boolean next = running;
            main.post(() -> {
                if (panel != menu || closed) return;
                if (next != null && next != taskRunning) {
                    taskRunning = next;
                    buildActions();
                    positionMenu(safeBounds());
                    window.updateViewLayout(menu, panelParams);
                }
                main.postDelayed(observeTask, 500);
            });
        });
    }

    private boolean stopAvailable(String status) {
        return status.equals("RUNNING task") || status.equals("RUNNING login");
    }

    private void positionMenu(Rect safe) {
        panel.measure(View.MeasureSpec.makeMeasureSpec(panelParams.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(safe.height(), View.MeasureSpec.AT_MOST));
        int height = panel.getMeasuredHeight();
        int gap = dp(9);
        int left = ballParams.x - panelParams.width - gap;
        int right = ballParams.x + ballWidth + gap;
        int x;
        int y = ballParams.y + (ballHeight - height) / 2;
        if (right + panelParams.width <= safe.right) {
            x = right;
        } else if (left >= safe.left) {
            x = left;
        } else {
            x = ballParams.x + (ballWidth - panelParams.width) / 2;
            int below = ballParams.y + ballHeight + gap;
            y = below + height <= safe.bottom ? below : ballParams.y - height - gap;
        }
        panelParams.x = clamp(x, safe.left, safe.right - panelParams.width);
        panelParams.y = clamp(y, safe.top, safe.bottom - height);
    }

    private void openComposer(boolean keyboard) {
        if (!canOpen()) return;
        dismissPanel(false);
        panel = card();
        panel.setPadding(dp(12), dp(7), dp(12), dp(11));
        panel.setFocusableInTouchMode(true);

        LinearLayout header = row();
        header.addView(label(label("任务草稿", "Task draft"), 15, GLASS_INK), new LinearLayout.LayoutParams(0, -2, 1));
        ImageView close = new ImageView(context);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setImageDrawable(icon(FloatingIcon.Kind.CLOSE, GLASS_ICON, 20));
        close.setBackground(glassSurface(false, 13));
        close.setContentDescription(label("关闭浮窗", "Close panel"));
        close.setFocusable(true);
        close.setOnClickListener(view -> dismissPanel(true));
        pressFeedback(close);
        header.addView(close, new LinearLayout.LayoutParams(dp(40), dp(40)));
        panel.addView(header, new LinearLayout.LayoutParams(-1, -2));

        speechStatus = label("", 13, GLASS_ACCENT);
        speechStatus.setPadding(dp(2), dp(3), dp(2), dp(6));
        speechStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        speechStatus.setVisibility(View.GONE);
        panel.addView(speechStatus, new LinearLayout.LayoutParams(-1, -2));

        prompt = new EditText(context);
        prompt.setTextColor(GLASS_INK);
        prompt.setHintTextColor(GLASS_MUTED);
        prompt.setTextSize(15);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        GradientDrawable inputSurface = new GradientDrawable();
        inputSurface.setColor(0xd9ffffff);
        inputSurface.setStroke(dp(1), 0xc4d3e1f5);
        inputSurface.setCornerRadius(dp(14));
        prompt.setBackground(inputSurface);
        prompt.setPadding(dp(11), dp(10), dp(11), dp(10));
        prompt.setGravity(Gravity.TOP | Gravity.START);
        prompt.setMinLines(2);
        prompt.setMaxLines(4);
        prompt.setHint(label("输入内嵌系统任务…", "Enter a Guest task…"));
        prompt.setText(draft);
        prompt.setSelection(prompt.length());
        LinearLayout.LayoutParams promptParams = new LinearLayout.LayoutParams(-1, -2);
        promptParams.topMargin = dp(4);
        panel.addView(prompt, promptParams);

        LinearLayout actions = row();
        voiceButton = glassButton(label("语音", "Voice"), false, GLASS_INK);
        voiceButton.setOnClickListener(view -> {
            if (voice == null) startVoice();
            else voice.stopListening();
        });
        actions.addView(voiceButton, new LinearLayout.LayoutParams(-2, dp(42)));
        actions.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1));
        sendButton = glassButton(label("发送", "Send"), true, GLASS_ON_PRIMARY);
        sendButton.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                icon(FloatingIcon.Kind.SEND, GLASS_ON_PRIMARY, 16), null);
        sendButton.setCompoundDrawablePadding(dp(4));
        sendButton.setOnClickListener(view -> {
            String text = prompt.getText().toString();
            if (text.trim().isEmpty()) prompt.setError(label("请输入任务", "Enter a task"));
            else submit("steer", text);
        });
        actions.addView(sendButton, new LinearLayout.LayoutParams(dp(82), dp(44)));
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, -2);
        bar.topMargin = dp(8);
        panel.addView(actions, bar);

        Rect safe = safeBounds();
        int width = Math.min(dp(320), safe.width());
        panelParams = overlayParams(width, -2, true);
        panelParams.x = safe.left + (safe.width() - width) / 2;
        panelParams.y = safe.top + dp(12);
        panelParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | (keyboard ? WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                : WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if (keyboard) prompt.requestFocus();
        if (!attachPanel()) return;
        if (keyboard) {
            focusKeyboard(prompt);
        } else {
            panel.requestFocus();
        }
    }

    private void focusKeyboard(EditText editor) {
        if (editor.hasWindowFocus()) {
            editor.post(() -> showKeyboard(editor));
            return;
        }
        editor.getViewTreeObserver().addOnWindowFocusChangeListener(new ViewTreeObserver.OnWindowFocusChangeListener() {
            @Override public void onWindowFocusChanged(boolean focused) {
                if (!focused) return;
                editor.getViewTreeObserver().removeOnWindowFocusChangeListener(this);
                editor.post(() -> showKeyboard(editor));
            }
        });
    }

    private void showKeyboard(EditText editor) {
        if (prompt != editor || !editor.isAttachedToWindow() || !editor.hasWindowFocus()) return;
        editor.requestFocus();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = editor.getWindowInsetsController();
            if (controller != null) {
                controller.show(WindowInsets.Type.ime());
                main.postDelayed(() -> {
                    if (prompt != editor || !editor.hasWindowFocus()) return;
                    WindowInsets insets = editor.getRootWindowInsets();
                    if (insets == null || !insets.isVisible(WindowInsets.Type.ime())) {
                        requestIme(editor);
                    }
                }, 180);
                return;
            }
        }
        requestIme(editor);
    }

    private void requestIme(EditText editor) {
        context.getSystemService(InputMethodManager.class).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
    }

    private boolean attachPanel() {
        finishClosingPanel();
        try {
            if (panelParams.width > 0) {
                panel.setPivotX(ballParams.x < panelParams.x ? 0 : panelParams.width);
            }
            panel.setPivotY(dp(18));
            panel.setAlpha(0);
            panel.setScaleX(0.74f);
            panel.setScaleY(0.78f);
            window.addView(panel, panelParams);
            panel.animate().alpha(1).scaleX(1).scaleY(1).setDuration(240)
                    .setInterpolator(new DecelerateInterpolator()).start();
            updateBall();
            wakeBall();
            return true;
        } catch (WindowManager.BadTokenException | SecurityException denied) {
            panel = null;
            clearComposer();
            notifyUser(label("无法显示浮窗", "Could not show the floating panel"));
            return false;
        }
    }

    private void dismissPanel(boolean animated) {
        main.removeCallbacks(observeTask);
        finishClosingPanel();
        if (voice != null) {
            voice.close();
            voice = null;
        }
        if (panel == null) return;
        if (prompt != null) {
            draft = prompt.getText().toString();
            if (prompt.getWindowToken() != null) {
                context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(prompt.getWindowToken(), 0);
            }
        }

        LinearLayout old = panel;
        panel = null;
        clearComposer();
        old.animate().cancel();
        if (animated) {
            closingPanel = old;
            old.animate().alpha(0).scaleX(0.92f).scaleY(0.92f).setDuration(120)
                    .withEndAction(() -> {
                        if (closingPanel == old) finishClosingPanel();
                    }).start();
        } else {
            window.removeViewImmediate(old);
        }
        updateBall();
        wakeBall();
    }

    private void clearComposer() {
        prompt = null;
        speechStatus = null;
        voiceButton = null;
        sendButton = null;
    }

    private void finishClosingPanel() {
        LinearLayout old = closingPanel;
        if (old == null) return;
        closingPanel = null;
        old.animate().cancel();
        window.removeViewImmediate(old);
    }

    private void startVoice() {
        if (!canOpen() || voice != null) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestMicrophone();
            return;
        }
        if (prompt == null) openComposer(false);
        if (prompt == null) return;
        if (prompt.getWindowToken() != null) {
            context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(prompt.getWindowToken(), 0);
        }
        setSpeechStatus(label("正在准备麦克风…", "Preparing microphone…"));
        voiceButton.setText(label("结束录音", "Finish recording"));
        sendButton.setEnabled(false);
        voice = new FloatingVoice(context, new FloatingVoice.Listener() {
            @Override public void onListening() { setSpeechStatus(label("正在聆听…", "Listening…")); }
            @Override public void onTranscribing() {
                if (voiceButton != null) voiceButton.setEnabled(false);
                setSpeechStatus(label("正在转换为文字…", "Transcribing…"));
            }
            @Override public void onResult(String text) {
                finishVoice();
                appendDraft(text);
                setSpeechStatus(label("可编辑后发送", "Review and edit before sending"));
            }
            @Override public void onFailure(int error) {
                finishVoice();
                setSpeechStatus(speechError(error));
            }
        });
        voice.start();
    }

    private void requestMicrophone() {
        dismissPanel(false);
        permissionActivityOpen = true;
        updateBall();
        ResultReceiver receiver = new ResultReceiver(main) {
            @Override protected void onReceiveResult(int code, Bundle data) {
                if (closed) return;
                permissionActivityOpen = false;
                updateBall();
                wakeBall();
                String text = data.getString(VoiceCaptureActivity.TEXT_EXTRA, "");
                if (code == VoiceCaptureActivity.RECOGNIZED) {
                    appendDraft(text);
                    openComposer(false);
                    setSpeechStatus(label("可编辑后发送", "Review and edit before sending"));
                } else if (code == VoiceCaptureActivity.FAILED) {
                    openComposer(false);
                    setSpeechStatus(text);
                }
            }
        };
        Intent intent = new Intent(context, VoiceCaptureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        intent.putExtra(VoiceCaptureActivity.RECEIVER_EXTRA, receiver);
        intent.putExtra(VoiceCaptureActivity.ENGLISH_EXTRA, english());
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            permissionActivityOpen = false;
            updateBall();
            wakeBall();
            notifyUser(label("无法打开麦克风授权", "Could not open microphone permission"));
        }
    }

    private void finishVoice() {
        voice = null;
        if (voiceButton != null) {
            voiceButton.setText(label("语音", "Voice"));
            voiceButton.setEnabled(true);
            sendButton.setEnabled(true);
        }
    }

    private void appendDraft(String text) {
        String previous = prompt == null ? draft : prompt.getText().toString();
        draft = previous.trim().isEmpty() ? text : previous + "\n" + text;
        if (prompt != null) {
            prompt.setText(draft);
            prompt.setSelection(prompt.length());
        }
    }

    private void setSpeechStatus(String message) {
        if (speechStatus == null) return;
        speechStatus.setText(message);
        speechStatus.setVisibility(View.VISIBLE);
    }

    private String speechError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
            case SpeechRecognizer.ERROR_NO_MATCH: return label("没有识别到语音", "No speech was recognized");
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return label("普通话语音识别不可用", "Mandarin speech recognition is unavailable");
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return label("内嵌系统无法访问麦克风", "The Guest cannot access the microphone");
            default: return label("语音识别失败，请重试", "Speech recognition failed. Try again.");
        }
    }

    private void startNewChat() {
        clearVoiceLaunchProbe();
        draft = "";
        submit("newchat", "");
    }

    private void openAgentOs() {
        dismissPanel(false);
        Intent intent = new Intent(context, ConsoleActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            notifyUser(label("无法打开 AgentOS", "Could not open AgentOS"));
        }
    }

    private void openSettings() {
        dismissPanel(false);
        Intent intent = new Intent(context, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            notifyUser(label("无法打开 AgentOS 设置", "Could not open AgentOS Settings"));
        }
    }

    static void resetSavedPosition(Context context) {
        context.getSharedPreferences("floating_console", Context.MODE_PRIVATE)
                .edit()
                .remove("x")
                .remove("y")
                .apply();
        FloatingConsole active = activeInstance;
        if (active != null) {
            active.main.post(active::resetPositionLive);
        }
    }

    private void resetPositionLive() {
        if (closed || ballHost == null) return;
        cancelSnap();
        tucked = false;
        Rect safe = safeBounds();
        restX = clamp(safe.right - ballWidth, safe.left, safe.right - ballWidth);
        ballParams.x = restX;
        ballParams.y = clamp(safe.top + dp(156), safe.top, safe.bottom - ballHeight);
        window.updateViewLayout(ballHost, ballParams);
        showTelemetry();
        wakeBall();
    }

    void openVoiceSession() {
        openVoiceSession(false, false);
    }

    enum VoiceLaunchPlan {
        SWITCH_TO_PTT,
        ALREADY_PTT,
        RESUME_OR_UNMUTE_ACTIVE,
        REQUEST_MICROPHONE_PERMISSION,
        REQUEST_NOTIFICATION_PERMISSION,
        START_SERVICE_DIRECT
    }

    static VoiceLaunchPlan resolveVoiceLaunch(boolean running, boolean alreadyPtt, boolean forcePushToTalk,
                                              boolean recordAudioGranted, boolean needsNotificationPrompt) {
        if (running) {
            if (forcePushToTalk && !alreadyPtt) return VoiceLaunchPlan.SWITCH_TO_PTT;
            if (alreadyPtt) return VoiceLaunchPlan.ALREADY_PTT;
            return VoiceLaunchPlan.RESUME_OR_UNMUTE_ACTIVE;
        }
        if (!recordAudioGranted) return VoiceLaunchPlan.REQUEST_MICROPHONE_PERMISSION;
        if (needsNotificationPrompt) return VoiceLaunchPlan.REQUEST_NOTIFICATION_PERMISSION;
        return VoiceLaunchPlan.START_SERVICE_DIRECT;
    }

    private void openVoiceSession(boolean forcePushToTalk, boolean firstHold) {
        dismissPanel(false);
        boolean recordAudioGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        boolean needsNotificationPrompt = Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
                && !context.getSharedPreferences("VoiceSessionActivity", Context.MODE_PRIVATE)
                .getBoolean("notification_prompted", false);
        VoiceLaunchPlan plan = resolveVoiceLaunch(
                VoiceSessionService.isRunning(),
                VoiceSessionService.isPushToTalkMode(),
                forcePushToTalk,
                recordAudioGranted,
                needsNotificationPrompt);
        switch (plan) {
            case SWITCH_TO_PTT:
                if (!startPushToTalk(firstHold)) {
                    notifyUser(label("已切换为按住说话模式 · 按住悬浮球开麦", "Switched to Push-to-Talk · Hold ball to speak"));
                }
                return;
            case ALREADY_PTT:
                if (!firstHold || !startPushToTalk(true)) {
                    notifyUser(label("当前为按住说话模式 · 按住悬浮球开麦", "Push-to-Talk active · Hold ball to speak"));
                }
                return;
            case RESUME_OR_UNMUTE_ACTIVE:
                if (VoiceSessionService.isMuted()) VoiceSessionService.toggleMute(context);
                return;
            case REQUEST_MICROPHONE_PERMISSION:
                if (forcePushToTalk) {
                    notifyUser(label("请先授权麦克风，授权后将自动开启按住说话模式",
                            "Grant microphone access to start Push-to-Talk"));
                }
                launchVoicePermissionActivity(forcePushToTalk);
                return;
            case REQUEST_NOTIFICATION_PERMISSION:
                launchVoicePermissionActivity(forcePushToTalk);
                return;
            case START_SERVICE_DIRECT:
            default:
                break;
        }
        if (voiceLaunchProbe != null) return;
        voiceLaunchProbe = () -> {
            String detail = VoiceSessionService.statusMessage();
            if (closed || suppressed) {
                clearVoiceLaunchProbe();
            } else if (VoiceSessionService.isRunning()) {
                if (forcePushToTalk && VoiceSessionService.isPushToTalkMode()) {
                    clearVoiceLaunchProbe();
                    if (!VoiceSessionService.isPushToTalkHolding()) {
                        notifyUser(label("已开启按住说话模式 · 按住悬浮球开麦", "Push-to-Talk active · Hold ball to speak"));
                    }
                } else if (!detail.startsWith("正在连接语音识别服务")) {
                    // Once the recognizer is listening, later completion or a manual end cannot trigger a fallback.
                    clearVoiceLaunchProbe();
                }
            } else {
                clearVoiceLaunchProbe();
                if (detail.contains("麦克风") && (detail.contains("权限") || detail.contains("授权"))) {
                    launchVoiceTrampoline(forcePushToTalk);
                }
            }
        };
        VoiceSessionService.addListener(voiceLaunchProbe);
        try {
            if (forcePushToTalk) startPushToTalk(firstHold);
            else VoiceSessionService.begin(context);
            main.postDelayed(voiceLaunchExpiry, 3800);
        } catch (SecurityException | IllegalStateException ignored) {
            ballDrag.cancelPttHoldOnly();
            clearVoiceLaunchProbe();
            launchVoiceTrampoline(forcePushToTalk);
        }
    }

    private boolean startPushToTalk(boolean firstHold) {
        boolean cloud = VoiceSessionService.isRunning()
                ? VoiceSessionService.isRealtimeActive() : RealtimeAudio.enabled(context);
        if (firstHold && cloud && ballDrag.beginPttFromLongPress()) {
            VoiceSessionService.beginPushToTalkHolding(context);
            return true;
        }
        VoiceSessionService.beginPushToTalk(context);
        return false;
    }

    private void launchVoicePermissionActivity(boolean forcePushToTalk) {
        Intent intent = new Intent(context, VoiceSessionActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        intent.putExtra(VoiceSessionActivity.EXTRA_START, true);
        if (forcePushToTalk) intent.putExtra(VoiceSessionActivity.EXTRA_PTT, true);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            notifyUser(label("无法打开语音会话", "Could not open the voice session"));
        }
    }

    private void clearVoiceLaunchProbe() {
        main.removeCallbacks(voiceLaunchExpiry);
        if (voiceLaunchProbe != null) {
            VoiceSessionService.removeListener(voiceLaunchProbe);
            voiceLaunchProbe = null;
        }
    }

    private void launchVoiceTrampoline(boolean pushToTalk) {
        if (closed || suppressed) return;
        Intent intent = new Intent(context, VoiceSessionTrampoline.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (pushToTalk) intent.putExtra(VoiceSessionTrampoline.EXTRA_PTT, true);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            notifyUser(label("无法从桌面启动收音", "Could not start listening from the Guest desktop"));
        }
    }

    private void showVoiceRing() {
        boolean active = VoiceSessionService.isRunning();
        boolean pttMode = VoiceSessionService.isPushToTalkMode();
        boolean micOpen = active && !VoiceSessionService.isMuted() && (!VoiceSessionService.isSpeaking() || VoiceSessionService.audioLevel() >= 0);
        int rms = VoiceSessionService.audioLevel();
        glass.setVoiceState(active, pttMode, micOpen, rms);
        if (!pttMode) ballDrag.cancelPttHoldOnly();
        else if (tucked) revealDock(true);
        if (ball != null) showTelemetry();
        if (voiceDockReserved == active) return;
        voiceDockReserved = active;
        if (ballHost != null) {
            Rect safe = safeBounds();
            int y = clamp(ballParams.y, safe.top, safe.bottom - ballHeight);
            if (y != ballParams.y) {
                ballParams.y = y;
                window.updateViewLayout(ballHost, ballParams);
            }
        }
        if (!ballDrag.isPressed()) wakeBall();
    }

    private void submit(String command, String value) {
        if (sending) return;
        LinearLayout source = panel;
        sending = true;
        writer.execute(() -> {
            String error = "";
            try {
                if (command.equals("stop") && !stopAvailable(files.read().status)) {
                    error = label("当前没有正在运行的任务", "No task is currently running");
                } else if (!files.submit(command, value)) {
                    error = label("上一条请求仍在等待", "The previous request is waiting");
                }
            } catch (IOException problem) {
                error = label("无法写入请求", "Could not write the request");
            }
            String message = error;
            main.post(() -> {
                sending = false;
                if (closed) return;
                if (message.isEmpty()) {
                    boolean task = command.equals("steer");
                    if (panel == source && (!task || prompt == null || prompt.getText().toString().equals(value))) {
                        dismissPanel(true);
                    }
                    if (task && draft.equals(value)) draft = "";
                    if (command.equals("newchat")) {
                        draft = "";
                        notifyUser(label("新对话已开启", "New chat ready"));
                    } else {
                        notifyUser(label("已提交", "Submitted"));
                    }
                } else notifyUser(message);
            });
        });
    }

    private boolean canOpen() {
        return !closed && !permissionActivityOpen && !suppressed && !ConsoleActivity.isForeground() && !SettingsActivity.isForeground();
    }

    private boolean canLongPressToEnterPtt() {
        return canOpen() && ballHost != null && ballHost.getVisibility() == View.VISIBLE;
    }

    private boolean canHoldToListen() {
        if (!canLongPressToEnterPtt() || tucked) return false;
        Rect safe = safeBounds();
        return ballParams.x >= safe.left && ballParams.x + ballWidth <= safe.right;
    }

    private void updateBall() {
        if (ball == null) return;
        boolean visible = !closed && !suppressed && !permissionActivityOpen && prompt == null;
        if (!visible && ballDrag.isPressed()) ballDrag.cancelHold();
        boolean changed = ballHost.getVisibility() != (visible ? View.VISIBLE : View.GONE);
        ballHost.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (changed || !visible) {
            main.removeCallbacks(observeDock);
            if (visible) main.post(observeDock);
        }
        ball.setSelected(panel != null);
        showTelemetry();
    }

    private void observeDock() {
        if (closed || readingDock || ballHost == null || ballHost.getVisibility() != View.VISIBLE) return;
        readingDock = true;
        writer.execute(() -> {
            DockStatus current = readDock();
            main.post(() -> {
                readingDock = false;
                if (closed || ballHost == null || ballHost.getVisibility() != View.VISIBLE) return;
                if (!current.sameAs(telemetry)) {
                    telemetry = current;
                    showTelemetry();
                }
                main.postDelayed(observeDock, 1000);
            });
        });
    }

    private DockStatus readDock() {
        String model = "";
        String speed = "default";
        float ratio = -1;
        String percent = "";
        try {
            JSONObject values = new JSONObject(new String(Files.readAllBytes(contextFile.toPath()), StandardCharsets.UTF_8));
            Object activeModel = values.opt("model");
            if (activeModel instanceof String) model = ((String) activeModel).trim();
            long used = integer(values.opt("used"));
            // The configured window includes the reserve excluded by Codex's usage events.
            long limit = 300_000L;
            if (used >= 0 && integer(values.opt("limit")) > 0) {
                ratio = Math.min(1f, (float) ((double) used / limit));
                percent = used > limit ? "100%+" : Math.round(ratio * 100) + "%";
            }
        } catch (IOException | JSONException ignored) {
            // A missing or unreadable snapshot means the context amount is unknown.
        }
        try {
            ModelCatalog catalog = ModelCatalog.read(modelsFile);
            speed = catalog.speed;
            if (model.isEmpty()) {
                ModelCatalog.Model fallback = catalog.selected.equals(ModelCatalog.AUTO)
                        ? catalog.defaultModel() : catalog.selectedModel();
                model = fallback == null ? catalog.selected : fallback.name;
            } else {
                for (ModelCatalog.Model item : catalog.models) {
                    if (item.id.equals(model)) {
                        model = item.name;
                        break;
                    }
                }
            }
        } catch (IOException ignored) { }
        return new DockStatus(model, percent, ratio, speed);
    }

    private long integer(Object value) {
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    private void showTelemetry() {
        String model = telemetry.model.isEmpty() || telemetry.model.equals(ModelCatalog.AUTO)
                ? label("自动", "Auto") : telemetry.model;
        String shortName = model.replaceFirst("(?i)-latest$", "");
        if (shortName.length() > 10) shortName = shortName.replaceFirst("(?i)^gpt[- ]", "");
        dockModel.setText(shortName);
        dockPercent.setText(telemetry.percent.isEmpty() ? "—" : telemetry.percent);
        boolean ultrafast = "ultrafast".equals(telemetry.speed);
        boolean accelerated = "priority".equals(telemetry.speed) || ultrafast;
        dockSpeed.setVisibility(accelerated ? View.VISIBLE : View.GONE);
        if (accelerated) {
            dockSpeed.setImageDrawable(new FloatingIcon(FloatingIcon.Kind.BOLT,
                    ultrafast ? GLASS_ULTRAFAST : GLASS_ACCENT, dp(8)));
        }
        dockSpeed.setContentDescription(ultrafast
                ? label("极速模型速度", "Ultrafast model speed")
                : label("快速模型速度", "Fast model speed"));
        glass.setLevel(telemetry.ratio);
        String action = VoiceSessionService.isPushToTalkMode()
                ? (VoiceSessionService.isPushToTalkHolding()
                        ? label("按住说话中，松开静音", "Push-to-Talk speaking, release to mute")
                        : label("按住说话模式已静音，按住浮球开麦，轻点打开菜单", "Push-to-Talk muted, hold ball to speak, tap for menu"))
                : tucked ? label("展开 AgentOS 浮球", "Reveal AgentOS floating control")
                : panel != null ? label("关闭 AgentOS 浮窗", "Close AgentOS floating panel")
                : label("打开 AgentOS 浮窗，长按开启按住说话对话模式", "Open AgentOS floating panel. Long-press to start Push-to-Talk mode.");
        String contextUsage = telemetry.percent.isEmpty() ? label("上下文未知", "Context unknown")
                : label("上下文 ", "Context ") + telemetry.percent;
        String speed = "ultrafast".equals(telemetry.speed) ? label("极速", "Ultrafast")
                : "priority".equals(telemetry.speed) ? label("快速", "Fast") : "";
        ball.setContentDescription(action + " · " + model + " · " + contextUsage
                + (speed.isEmpty() ? "" : " · " + speed));
    }

    private static final class DockStatus {
        final String model;
        final String percent;
        final float ratio;
        final String speed;
        DockStatus(String model, String percent, float ratio, String speed) {
            this.model = model;
            this.percent = percent;
            this.ratio = ratio;
            this.speed = speed;
        }

        boolean sameAs(DockStatus other) {
            return model.equals(other.model) && percent.equals(other.percent)
                    && speed.equals(other.speed) && Float.compare(ratio, other.ratio) == 0;
        }
    }

    private void wakeBall() {
        main.removeCallbacks(idle);
        main.removeCallbacks(tuck);
        if (ballHost == null || ballHost.getVisibility() != View.VISIBLE) return;
        ball.animate().alpha(panel == null ? BALL_AWAKE_ALPHA : 1f)
                .scaleX(1).scaleY(1).setDuration(120).start();
        if (panel == null) {
            main.postDelayed(idle, FADE_DELAY_MS);
            if (!tucked) main.postDelayed(tuck, TUCK_DELAY_MS);
        }
    }

    private void fadeBall() {
        if (ballHost != null && ballHost.getVisibility() == View.VISIBLE && panel == null) {
            ball.animate().alpha(VoiceSessionService.isRunning() ? BALL_AWAKE_ALPHA : BALL_IDLE_ALPHA)
                    .setDuration(360).start();
        }
    }

    private void snapBall() {
        Rect safe = safeBounds();
        int edge = dockingEdge(safe, ballParams.x);
        restX = edge == 0 ? ballParams.x : edge < 0 ? safe.left : safe.right - ballWidth;
        position.edit().putInt("x", restX).putInt("y", ballParams.y).apply();
        slideDock(restX, true);
    }

    private int dockingEdge(Rect safe, int x) {
        if (Math.abs(x - safe.left) <= dp(12)) return -1;
        if (Math.abs(x - (safe.right - ballWidth)) <= dp(12)) return 1;
        return 0;
    }

    private void tuckDock() {
        if (closed || suppressed || tucked || panel != null || ballDrag.isPressed() || VoiceSessionService.isPushToTalkMode()
                || ballHost == null || ballHost.getVisibility() != View.VISIBLE) return;
        Rect safe = safeBounds();
        int edge = dockingEdge(safe, restX);
        if (edge == 0) return;
        restX = edge < 0 ? safe.left : safe.right - ballWidth;
        tucked = true;
        int target = edge < 0 ? restX - ballWidth / 2 - dp(7) : restX + ballWidth / 2 + dp(7);
        slideDock(target, true);
        showTelemetry();
    }

    private void revealDock(boolean animate) {
        if (!tucked) return;
        tucked = false;
        slideDock(restX, animate);
        showTelemetry();
    }

    private void slideDock(int target, boolean animate) {
        cancelSnap();
        if (target == ballParams.x) return;
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            ballParams.x = target;
            window.updateViewLayout(ballHost, ballParams);
            return;
        }
        snap = ValueAnimator.ofInt(ballParams.x, target);
        snap.setDuration(270);
        snap.setInterpolator(new DecelerateInterpolator(1.7f));
        snap.addUpdateListener(animation -> {
            if (ball == null || suppressed) return;
            ballParams.x = (int) animation.getAnimatedValue();
            window.updateViewLayout(ballHost, ballParams);
        });
        snap.start();
    }

    private void cancelSnap() {
        if (snap == null) return;
        snap.cancel();
        snap = null;
    }

    private final class BallDrag implements View.OnTouchListener {
        private final FloatingButtonTouchStateMachine state;
        private final Runnable hold = this::onLongPressHold;
        private final Runnable pttPress = this::onPttPressTimeout;
        private float originX;
        private float originY;
        private int fromX;
        private int fromY;

        BallDrag(int dragSlop, int longPressSlop) {
            this.state = new FloatingButtonTouchStateMachine(dragSlop, longPressSlop);
        }

        private void onLongPressHold() {
            if (state.onLongPressTimeout() && canLongPressToEnterPtt()) enterPushToTalkMode();
        }

        private void onPttPressTimeout() {
            if (!VoiceSessionService.isPushToTalkMode() || !canHoldToListen() || panel != null) {
                cancelPttHoldOnly();
                return;
            }
            if (state.onPttPressTimeout(SystemClock.uptimeMillis())) {
                if (ball != null) ball.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                VoiceSessionService.pressPushToTalk(context);
            }
        }

        private void enterPushToTalkMode() {
            clearVoiceLaunchProbe();
            dismissPanel(false);
            main.removeCallbacks(idle);
            main.removeCallbacks(tuck);
            if (tucked) revealDock(true);
            if (ball != null) {
                ball.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            }
            openVoiceSession(true, true);
        }

        boolean isPressed() { return state.isPressed(); }

        boolean beginPttFromLongPress() { return state.beginPttFromLongPress(); }

        void cancelPttHoldOnly() {
            main.removeCallbacks(pttPress);
            if (state.cancelPttHold()) {
                VoiceSessionService.releasePushToTalk(context, true);
            }
        }

        void cancelHold() {
            main.removeCallbacks(hold);
            main.removeCallbacks(pttPress);
            if (state.reset()) {
                VoiceSessionService.releasePushToTalk(context, true);
            }
        }

        @Override public boolean onTouch(View view, MotionEvent event) {
            long now = SystemClock.uptimeMillis();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    cancelHold();
                    cancelSnap();
                    main.removeCallbacks(idle);
                    main.removeCallbacks(tuck);
                    view.animate().alpha(1).scaleX(0.88f).scaleY(0.88f).setDuration(100).start();
                    originX = event.getRawX();
                    originY = event.getRawY();
                    fromX = ballParams.x;
                    fromY = ballParams.y;
                    boolean pttActive = VoiceSessionService.isPushToTalkMode();
                    boolean canLongPress = canLongPressToEnterPtt();
                    boolean canHold = canHoldToListen() && panel == null;
                    FloatingButtonTouchStateMachine.DownAction downAction = state.onDown(
                            originX, originY, now, canLongPress, pttActive, canHold);
                    if (downAction == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS) {
                        main.postDelayed(hold, PUSH_TO_TALK_HOLD_MS);
                    } else if (downAction == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_PTT_PRESS) {
                        main.postDelayed(pttPress, FloatingButtonTouchStateMachine.PTT_PRESS_MS);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    FloatingButtonTouchStateMachine.MoveAction moveAction = state.onMove(
                            event.getRawX(), event.getRawY(), now);
                    if (moveAction == FloatingButtonTouchStateMachine.MoveAction.NONE) return true;
                    if (moveAction == FloatingButtonTouchStateMachine.MoveAction.START_DRAG) {
                        main.removeCallbacks(hold);
                        main.removeCallbacks(pttPress);
                        dismissPanel(false);
                        main.removeCallbacks(idle);
                        main.removeCallbacks(tuck);
                        if (tucked) {
                            revealDock(false);
                            fromX = ballParams.x;
                        }
                    }
                    float dx = event.getRawX() - originX;
                    float dy = event.getRawY() - originY;
                    Rect safe = safeBounds();
                    ballParams.x = clamp(fromX + Math.round(dx), safe.left, safe.right - ballWidth);
                    ballParams.y = clamp(fromY + Math.round(dy), safe.top, safe.bottom - ballHeight);
                    window.updateViewLayout(ballHost, ballParams);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                    main.removeCallbacks(hold);
                    main.removeCallbacks(pttPress);
                    if (state.onPointerDown()) {
                        VoiceSessionService.releasePushToTalk(context, true);
                    }
                    return true;
                case MotionEvent.ACTION_UP: {
                    main.removeCallbacks(hold);
                    main.removeCallbacks(pttPress);
                    FloatingButtonTouchStateMachine.UpAction upAction = state.onUp(now);
                    switch (upAction) {
                        case PTT_RELEASE_FINISH:
                            VoiceSessionService.releasePushToTalk(context, false);
                            break;
                        case SNAP_DRAG:
                            snapBall();
                            break;
                        case TAP:
                            view.performClick();
                            break;
                        case CONSUMED_LONG_PRESS:
                        case NONE:
                        default:
                            break;
                    }
                    wakeBall();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    main.removeCallbacks(hold);
                    main.removeCallbacks(pttPress);
                    FloatingButtonTouchStateMachine.CancelAction cancelAction = state.onCancel();
                    if (cancelAction == FloatingButtonTouchStateMachine.CancelAction.PTT_CANCEL) {
                        VoiceSessionService.releasePushToTalk(context, true);
                    } else if (cancelAction == FloatingButtonTouchStateMachine.CancelAction.SNAP_DRAG) {
                        snapBall();
                    }
                    wakeBall();
                    return true;
                }
                default: return false;
            }
        }
    }

    private Rect safeBounds() {
        DisplayMetrics display = new DisplayMetrics();
        window.getDefaultDisplay().getRealMetrics(display);
        int gap = dp(7);
        int voiceSpace = voiceDockReserved ? dp(160) : 0;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Insets bars = window.getCurrentWindowMetrics().getWindowInsets().getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                return new Rect(bars.left + gap, Math.max(dp(18), bars.top + gap),
                        display.widthPixels - bars.right - gap,
                        display.heightPixels - Math.max(dp(20), bars.bottom + gap) - voiceSpace);
            } catch (UnsupportedOperationException ignored) {
                // Some display contexts only expose real size through Display.
            }
        }
        return new Rect(gap, dp(26), display.widthPixels - gap, display.heightPixels - dp(30) - voiceSpace);
    }

    private WindowManager.LayoutParams overlayParams(int width, int height, boolean focusable) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (!focusable) flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        return params;
    }

    private LinearLayout card() {
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xf4fcfdff, 0xefedf4ff, 0xf0eae6f5});
        surface.setCornerRadius(dp(22));
        surface.setStroke(dp(1), 0xeaffffff);
        content.setBackground(surface);
        content.setElevation(dp(12));
        return content;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button glassButton(String text, boolean primary, int color) {
        Button button = new Button(context);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(13);
        button.setTextColor(color);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setBackground(glassSurface(primary, 13));
        button.setPadding(dp(12), 0, dp(12), 0);
        pressFeedback(button);
        return button;
    }

    private RippleDrawable glassSurface(boolean primary, int radius) {
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                primary ? new int[]{0xff3d77e6, GLASS_ACCENT} : new int[]{0xedf5fcff, 0xd2dcecf7});
        surface.setCornerRadius(dp(radius));
        surface.setStroke(dp(1), primary ? 0x66ffffff : 0xc4ffffff);
        return new RippleDrawable(ColorStateList.valueOf(primary ? 0x48ffffff : 0x507f9fca), surface, null);
    }

    private void pressFeedback(View view) {
        view.setOnTouchListener((control, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) control.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                control.animate().scaleX(1).scaleY(1).setDuration(120).start();
            }
            return false;
        });
    }

    private FloatingIcon icon(FloatingIcon.Kind kind, int color, int size) {
        return new FloatingIcon(kind, color, dp(size));
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color);
        result.setCornerRadius(dp(radius));
        return result;
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private boolean english() {
        return context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE).getBoolean("english", false);
    }

    private String label(String chinese, String translation) {
        return english() ? translation : chinese;
    }

    private int dp(int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    private void notifyUser(String text) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
    }
}
