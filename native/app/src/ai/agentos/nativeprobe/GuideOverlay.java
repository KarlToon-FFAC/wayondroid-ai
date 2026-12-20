package ai.agentos.nativeprobe;

import android.Manifest;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Accessibility-owned overlays for Observe and Guide sessions.
 * All public/package methods must be invoked on the main thread.
 * Never simulates input, never logs user/screen content, and marks every window FLAG_SECURE.
 */
public final class GuideOverlay {
    static final int MAX_MARKS = 16;
    static final int MAX_DIMENSION = 32768;
    static final int MAX_COORD_ABS = 65535;
    static final int MAX_TEXT_CODEPOINTS = 120;
    static final int MAX_RAW_TEXT_CHARS = 2048;
    static final int MAX_QUESTION_BYTES = 8192;
    static final int MAX_STATUS_CHARS = 16384;
    static final int MAX_APPROVAL_CODEPOINTS = 1024;
    static final long APPROVAL_TIMEOUT_MS = 25_000L;
    private static final long IDLE_DIM_DELAY_MS = 2_800L;
    private static final float BALL_IDLE_ALPHA = 0.86f;

    // Translucent cyan dark-glass palette.
    private static final int GLASS_PANEL = 0xe3081a24;
    private static final int GLASS_CARD = 0xed071822;
    private static final int GLASS_INNER = 0xaa0e2937;
    private static final int GLASS_BORDER = 0x733cd6ec;
    private static final int GLASS_BORDER_STRONG = 0xb34de6f8;
    private static final int CYAN = 0xff38d4ec;
    private static final int CYAN_INK = 0xf224dcf5;
    private static final int CYAN_SOFT = 0x2e38d4ec;
    private static final int CYAN_PILL = 0xff0d596b;
    private static final int TEXT_PRIMARY = 0xfff0fbff;
    private static final int TEXT_MUTED = 0xff9ec2d0;
    private static final int TEXT_DISABLED = 0xff5f7f8c;
    private static final int RECORDING = 0xff2ce09b;
    private static final int RECORDING_SOFT = 0x382ce09b;
    private static final int AMBER = 0xfff5b84b;
    private static final int AMBER_SOFT = 0x33f5b84b;
    private static final int DANGER_SOFT = 0x33ff6b6b;
    private static final int DANGER_BORDER = 0x73ff6b6b;
    private static final int DANGER_TEXT = 0xffffa1a1;
    private static final int OBSERVE_DOT = 0xff8bb8c9;

    private final GuideService service;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int touchSlop;

    private boolean showing;
    private boolean panelExpanded;
    private boolean panelAtTop;
    private String voiceMode = "idle";
    private boolean unreadReply;
    private boolean ballPositioned;
    private int ballX;
    private int ballY;
    private int sessionGen;
    private String lastStatus = "";
    private List<InkMark> activeMarks = Collections.emptyList();

    private BallView ballView;
    private WindowManager.LayoutParams ballParams;
    private boolean ballAttached;

    private FrameLayout panelRoot;
    private WindowManager.LayoutParams panelParams;
    private boolean panelAttached;
    private TextView panelTitleView;
    private TextView panelModeView;
    private TextView dockToggleView;
    private TextView hintView;
    private BoundedScrollView replyScroll;
    private TextView replyView;
    private EditText questionInput;
    private Button sendButton;
    private Button dictateButton;
    private Button callButton;
    private Button cancelVoiceButton;
    private Button clearInkButton;

    private InkView inkView;
    private WindowManager.LayoutParams inkParams;
    private boolean inkAttached;

    private FrameLayout approvalRoot;
    private WindowManager.LayoutParams approvalParams;
    private boolean approvalAttached;
    private TextView approvalCountdownView;
    private PendingApproval currentApproval;

    private final Runnable dimBallRunnable = () -> {
        if (ballAttached && ballView != null && "idle".equals(voiceMode) && currentApproval == null && !unreadReply) {
            ballView.setAlpha(BALL_IDLE_ALPHA);
        }
    };

    public GuideOverlay(GuideService service) {
        if (service == null) throw new IllegalArgumentException("GuideService required");
        this.service = service;
        this.windows = service.getSystemService(WindowManager.class);
        this.touchSlop = ViewConfiguration.get(service).getScaledTouchSlop();
    }

    public void show() {
        ensureMainThread();
        if (windows == null) return;
        if (!showing) {
            showing = true;
            sessionGen++;
            unreadReply = false;
            panelExpanded = false;
            if (lastStatus.isEmpty()) {
                lastStatus = defaultIdleText();
            }
        }
        if (panelExpanded) {
            attachInkLayerHiddenIfNeeded();
            refreshPanelState();
            attachPanelIfNeeded();
        } else {
            attachInkLayerHiddenIfNeeded();
            attachBallIfNeeded();
            refreshBallState();
        }
    }

    public void close() {
        ensureMainThread();
        sessionGen++;
        showing = false;
        panelExpanded = false;
        unreadReply = false;
        voiceMode = "idle";
        main.removeCallbacks(dimBallRunnable);

        PendingApproval pending = currentApproval;
        currentApproval = null;
        if (pending != null) {
            if (pending.timeoutTask != null) main.removeCallbacks(pending.timeoutTask);
            if (pending.tickTask != null) main.removeCallbacks(pending.tickTask);
        }

        detachApproval();
        detachPanel();
        detachBall();
        activeMarks = Collections.emptyList();
        if (inkView != null) {
            inkView.setScene(Collections.emptyList(), null);
        }
        detachInk();
        lastStatus = "";
        ballPositioned = false;

        if (pending != null && !pending.settled) {
            pending.settled = true;
            pending.callback.accept(Boolean.FALSE);
        }
    }

    public void voiceState(String mode) {
        ensureMainThread();
        String next = normalizeVoiceMode(mode);
        voiceMode = next;
        refreshPanelState();
        refreshBallState();
    }

    public void status(String text) {
        ensureMainThread();
        String clean = sanitizeDisplayText(text, MAX_STATUS_CHARS);
        lastStatus = clean;
        if (panelAttached && replyView != null) {
            clearInlineHint();
            replyView.setText(clean.isEmpty() ? defaultIdleText() : clean);
            scrollReplyToBottom();
        } else if (showing && !clean.isEmpty()) {
            unreadReply = true;
            refreshBallState();
        }
    }

    public void clearInk() {
        ensureMainThread();
        activeMarks = Collections.emptyList();
        if (inkView != null) {
            inkView.setScene(Collections.emptyList(), null);
            inkView.setVisibility(View.GONE);
        }
        if (inkAttached && inkParams != null && inkView != null) {
            inkParams.width = 0;
            inkParams.height = 0;
            safeUpdate(inkView, inkParams);
        }
        refreshInkButton();
    }

    public boolean draw(JSONObject args, int imageWidth, int imageHeight, Rect windowBounds) {
        ensureMainThread();
        if (windows == null || !service.active()) return false;
        if (windowBounds == null) {
            // Empty items still clear even when bounds are unavailable.
            if (isEmptyItemsCommand(args)) {
                clearInk();
                return true;
            }
            return false;
        }
        ParsedDraw parsed = parseDrawArgs(args, imageWidth, imageHeight,
                windowBounds.left, windowBounds.top, windowBounds.right, windowBounds.bottom);
        if (parsed == null) return false;
        if (parsed.marks.isEmpty()) {
            clearInk();
            return true;
        }
        if (inkView == null) {
            inkView = new InkView(service);
        }
        Rect boundsCopy = new Rect(windowBounds);
        if (!showInkLayer()) {
            return false;
        }
        activeMarks = parsed.marks;
        inkView.setScene(activeMarks, boundsCopy);
        refreshInkButton();
        return true;
    }

    public void approval(String summary, Consumer<Boolean> callback) {
        ensureMainThread();
        if (callback == null) return;
        if (windows == null || !service.active()) {
            callback.accept(Boolean.FALSE);
            return;
        }
        if (currentApproval != null) {
            settleApproval(currentApproval, false);
        }
        String safeSummary = sanitizeApprovalSummary(summary);
        int gen = sessionGen;
        long deadline = SystemClock.elapsedRealtime() + APPROVAL_TIMEOUT_MS;
        PendingApproval pending = new PendingApproval(callback, deadline, gen);
        pending.timeoutTask = () -> settleApproval(pending, false);
        pending.tickTask = new Runnable() {
            @Override public void run() {
                if (pending.settled || currentApproval != pending || gen != sessionGen) return;
                long remainingMs = Math.max(0L, pending.deadlineMs - SystemClock.elapsedRealtime());
                int sec = (int) Math.ceil(remainingMs / 1000.0);
                if (approvalCountdownView != null) {
                    approvalCountdownView.setText(sec + "s");
                }
                if (remainingMs > 0L) {
                    main.postDelayed(this, Math.min(1000L, remainingMs));
                }
            }
        };
        currentApproval = pending;
        if (!showApprovalWindow(pending, safeSummary)) {
            settleApproval(pending, false);
            return;
        }
        main.postDelayed(pending.timeoutTask, APPROVAL_TIMEOUT_MS);
        main.postDelayed(pending.tickTask, 1000L);
        refreshBallState();
        refreshPanelState();
    }

    private void ensureMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("GuideOverlay must be called on the main thread");
        }
    }

    private boolean hasMicPermission() {
        return service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private String defaultIdleText() {
        return service.guiding() ? "指导模式已就绪，可输入问题，或点击单次语音／持续通话。" : "观察模式已就绪。";
    }

    private void scheduleBallDim() {
        main.removeCallbacks(dimBallRunnable);
        if (ballAttached && ballView != null && "idle".equals(voiceMode) && currentApproval == null && !unreadReply) {
            main.postDelayed(dimBallRunnable, IDLE_DIM_DELAY_MS);
        }
    }

    private void wakeBall() {
        main.removeCallbacks(dimBallRunnable);
        if (ballView != null) ballView.setAlpha(1f);
    }

    // ---- Floating Ball ----

    private void ensureBall() {
        if (ballView != null && ballParams != null) return;
        ballView = new BallView(service);
        ballView.setOnClickListener(v -> {
            if (!showing || !service.active()) return;
            expandPanel();
        });
        ballView.setOnTouchListener(new BallTouchListener());
        int size = dp(56);
        ballParams = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT);
        ballParams.gravity = Gravity.TOP | Gravity.LEFT;
        ballParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        ballParams.setFitInsetsTypes(0);
        ballParams.setTitle("AgentOS Guide Ball");
    }

    private void attachBallIfNeeded() {
        if (ballAttached || windows == null) return;
        ensureBall();
        Rect bounds = currentDisplayBounds();
        Rect safe = safeInsets();
        int size = ballParams.width;
        if (!ballPositioned) {
            ballX = bounds.right - safe.right - size - dp(10);
            ballY = bounds.top + safe.top + Math.round((bounds.height() - safe.top - safe.bottom) * 0.36f);
            ballPositioned = true;
        }
        clampBallPosition(bounds, safe);
        ballParams.x = ballX;
        ballParams.y = ballY;
        try {
            windows.addView(ballView, ballParams);
            ballAttached = true;
            refreshBallState();
            scheduleBallDim();
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException ignored) {
            ballAttached = false;
        }
    }

    private void detachBall() {
        main.removeCallbacks(dimBallRunnable);
        if (!ballAttached || ballView == null || windows == null) {
            ballAttached = false;
            return;
        }
        ballAttached = false;
        safeRemove(ballView);
    }

    private void clampBallPosition(Rect bounds, Rect safe) {
        int size = ballParams.width;
        int margin = dp(6);
        int minX = bounds.left + safe.left + margin;
        int maxX = Math.max(minX, bounds.right - safe.right - size - margin);
        int minY = bounds.top + safe.top + margin;
        int maxY = Math.max(minY, bounds.bottom - safe.bottom - size - margin);
        ballX = clamp(ballX, minX, maxX);
        ballY = clamp(ballY, minY, maxY);
    }

    private void refreshBallState() {
        if (ballView == null) return;
        boolean guiding = service.guiding();
        boolean pendingApproval = currentApproval != null;
        boolean voiceBusy = !"idle".equals(voiceMode);
        ballView.setVisualState(guiding, voiceMode, pendingApproval, unreadReply);
        StringBuilder desc = new StringBuilder("AgentOS ");
        desc.append(guiding ? "指导悬浮球" : "观察悬浮球");
        if (pendingApproval) desc.append("，有待确认提示");
        else if ("recording".equals(voiceMode)) desc.append("，正在单次收音");
        else if ("transcribing".equals(voiceMode)) desc.append("，正在云端转写");
        else if ("calling".equals(voiceMode)) desc.append("，正在持续通话");
        else if (unreadReply) desc.append("，有新回复");
        desc.append("，双击展开面板，拖动可移动位置");
        ballView.setContentDescription(desc.toString());
        if (pendingApproval || voiceBusy || unreadReply) {
            wakeBall();
        } else {
            scheduleBallDim();
        }
    }

    private final class BallTouchListener implements View.OnTouchListener {
        private int pointerId = MotionEvent.INVALID_POINTER_ID;
        private float startRawX;
        private float startRawY;
        private int startWinX;
        private int startWinY;
        private boolean dragging;
        private Rect bounds = new Rect();
        private Rect safe = new Rect();

        @Override public boolean onTouch(View v, MotionEvent event) {
            if (!ballAttached || ballParams == null || windows == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pointerId = event.getPointerId(0);
                    startRawX = event.getRawX(0);
                    startRawY = event.getRawY(0);
                    startWinX = ballParams.x;
                    startWinY = ballParams.y;
                    dragging = false;
                    bounds = currentDisplayBounds();
                    safe = safeInsets();
                    wakeBall();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int idx = event.findPointerIndex(pointerId);
                    if (idx < 0) return false;
                    float dx = event.getRawX(idx) - startRawX;
                    float dy = event.getRawY(idx) - startRawY;
                    if (!dragging && Math.hypot(dx, dy) >= touchSlop) {
                        dragging = true;
                    }
                    if (dragging) {
                        ballX = startWinX + Math.round(dx);
                        ballY = startWinY + Math.round(dy);
                        clampBallPosition(bounds, safe);
                        ballParams.x = ballX;
                        ballParams.y = ballY;
                        safeUpdate(ballView, ballParams);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    int idx = event.findPointerIndex(pointerId);
                    pointerId = MotionEvent.INVALID_POINTER_ID;
                    boolean wasDragging = dragging;
                    dragging = false;
                    if (idx >= 0 && !wasDragging) {
                        v.performClick();
                    } else {
                        scheduleBallDim();
                    }
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int upIdx = event.getActionIndex();
                    if (event.getPointerId(upIdx) == pointerId) {
                        pointerId = MotionEvent.INVALID_POINTER_ID;
                        dragging = false;
                        scheduleBallDim();
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    pointerId = MotionEvent.INVALID_POINTER_ID;
                    dragging = false;
                    scheduleBallDim();
                    return true;
                default:
                    return false;
            }
        }
    }

    // ---- Control & Conversation Panel ----

    private void expandPanel() {
        panelExpanded = true;
        unreadReply = false;
        detachBall();
        ensurePanel();
        refreshPanelState();
        attachPanelIfNeeded();
        if (currentApproval != null) {
            repositionApproval();
        }
    }

    private void collapsePanel() {
        hideSoftKeyboard();
        panelExpanded = false;
        detachPanel();
        if (showing && service.active()) {
            attachBallIfNeeded();
            refreshBallState();
        }
        if (currentApproval != null) {
            repositionApproval();
        }
    }

    private void ensurePanel() {
        if (panelRoot != null && panelParams != null) return;
        panelRoot = new FrameLayout(service) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                        && event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                    collapsePanel();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        panelRoot.setAccessibilityPaneTitle("AgentOS 指导面板");

        LinearLayout card = new LinearLayout(service);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(glassShape(GLASS_PANEL, GLASS_BORDER, 20, 1));
        card.setElevation(dp(10));
        card.setForceDarkAllowed(false);

        // Header row
        LinearLayout header = new LinearLayout(service);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View dot = new View(service);
        dot.setBackground(ovalShape(CYAN));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(7);
        header.addView(dot, dotLp);

        panelTitleView = new TextView(service);
        panelTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        panelTitleView.setTextColor(TEXT_PRIMARY);
        panelTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panelTitleView.setAccessibilityHeading(true);
        header.addView(panelTitleView, new LinearLayout.LayoutParams(-2, -2));

        panelModeView = new TextView(service);
        panelModeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        panelModeView.setTextColor(TEXT_MUTED);
        panelModeView.setPadding(dp(7), dp(2), dp(7), dp(2));
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(0, -2, 1f);
        modeLp.leftMargin = dp(6);
        header.addView(panelModeView, modeLp);

        dockToggleView = makeHeaderChip("置顶", "将面板移至顶部", v -> {
            panelAtTop = !panelAtTop;
            applyPanelPosition();
            refreshDockToggle();
            if (currentApproval != null) {
                repositionApproval();
            }
        });
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(-2, dp(34));
        dockLp.rightMargin = dp(6);
        header.addView(dockToggleView, dockLp);

        TextView collapseBtn = makeHeaderChip("收起", "收起面板回到悬浮球", v -> collapsePanel());
        LinearLayout.LayoutParams collapseLp = new LinearLayout.LayoutParams(-2, dp(34));
        collapseLp.rightMargin = dp(6);
        header.addView(collapseBtn, collapseLp);

        TextView stopBtn = new TextView(service);
        stopBtn.setText("停止");
        stopBtn.setContentDescription("停止当前会话并关闭悬浮窗");
        stopBtn.setGravity(Gravity.CENTER);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        stopBtn.setTextColor(DANGER_TEXT);
        stopBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        stopBtn.setPadding(dp(11), 0, dp(11), 0);
        stopBtn.setBackground(glassShape(DANGER_SOFT, DANGER_BORDER, 10, 1));
        stopBtn.setFilterTouchesWhenObscured(true);
        stopBtn.setClickable(true);
        stopBtn.setFocusable(true);
        stopBtn.setOnClickListener(v -> {
            GuideConversation conv = service.conversation();
            if (conv != null) conv.endVoice();
            service.stopSession("user_stopped");
        });
        header.addView(stopBtn, new LinearLayout.LayoutParams(-2, dp(34)));

        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Status / reply area
        replyScroll = new BoundedScrollView(service, computeReplyMaxHeight());
        replyScroll.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 12, 1));
        replyScroll.setPadding(dp(10), dp(8), dp(10), dp(8));
        replyScroll.setVerticalScrollBarEnabled(true);
        replyView = new TextView(service);
        replyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        replyView.setTextColor(TEXT_PRIMARY);
        replyView.setLineSpacing(dpF(2.5f), 1f);
        replyView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        replyView.setText(lastStatus.isEmpty() ? defaultIdleText() : lastStatus);
        replyScroll.addView(replyView, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams replyLp = new LinearLayout.LayoutParams(-1, -2);
        replyLp.topMargin = dp(8);
        card.addView(replyScroll, replyLp);

        // Discreet inline notice so validation/mic hints never overwrite assistant replies.
        hintView = new TextView(service);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hintView.setTextColor(AMBER);
        hintView.setVisibility(View.GONE);
        hintView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-1, -2);
        hintLp.topMargin = dp(6);
        card.addView(hintView, hintLp);

        // Text question input row
        LinearLayout inputRow = new LinearLayout(service);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);

        questionInput = new EditText(service);
        questionInput.setHint("输入问题…");
        questionInput.setHintTextColor(TEXT_DISABLED);
        questionInput.setTextColor(TEXT_PRIMARY);
        questionInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        questionInput.setPadding(dp(11), dp(8), dp(11), dp(8));
        questionInput.setMinHeight(dp(44));
        questionInput.setMaxLines(3);
        questionInput.setHorizontallyScrolling(false);
        questionInput.setSaveEnabled(false);
        questionInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        questionInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        questionInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        questionInput.setBackground(glassShape(GLASS_INNER, 0x4d3cd6ec, 12, 1));
        questionInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitQuestion();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, -2, 1f);
        inputLp.rightMargin = dp(7);
        inputRow.addView(questionInput, inputLp);

        sendButton = makeActionButton("发送", CYAN_PILL, GLASS_BORDER_STRONG, TEXT_PRIMARY);
        sendButton.setContentDescription("发送问题");
        sendButton.setOnClickListener(v -> submitQuestion());
        inputRow.addView(sendButton, new LinearLayout.LayoutParams(dp(60), dp(44)));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.topMargin = dp(8);
        card.addView(inputRow, rowLp);

        // Mutually exclusive voice controls (Guide mode only) + optional abort / clear ink chips
        LinearLayout voiceRow = new LinearLayout(service);
        voiceRow.setOrientation(LinearLayout.HORIZONTAL);
        voiceRow.setGravity(Gravity.CENTER_VERTICAL);

        dictateButton = makeActionButton("单次语音", CYAN_SOFT, GLASS_BORDER, TEXT_PRIMARY);
        dictateButton.setSingleLine(true);
        dictateButton.setEllipsize(TextUtils.TruncateAt.END);
        dictateButton.setFilterTouchesWhenObscured(true);
        dictateButton.setOnClickListener(v -> {
            if (!showing || !service.active() || !service.guiding()) return;
            clearInlineHint();
            GuideConversation conv = service.conversation();
            if (conv != null) conv.toggleDictation();
        });
        LinearLayout.LayoutParams dictateLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        dictateLp.rightMargin = dp(6);
        voiceRow.addView(dictateButton, dictateLp);

        callButton = makeActionButton("持续通话", CYAN_SOFT, GLASS_BORDER, TEXT_PRIMARY);
        callButton.setSingleLine(true);
        callButton.setEllipsize(TextUtils.TruncateAt.END);
        callButton.setFilterTouchesWhenObscured(true);
        callButton.setOnClickListener(v -> {
            if (!showing || !service.active() || !service.guiding()) return;
            clearInlineHint();
            GuideConversation conv = service.conversation();
            if (conv != null) conv.toggleCall();
        });
        voiceRow.addView(callButton, new LinearLayout.LayoutParams(0, dp(46), 1f));

        cancelVoiceButton = makeActionButton("取消", DANGER_SOFT, DANGER_BORDER, DANGER_TEXT);
        cancelVoiceButton.setSingleLine(true);
        cancelVoiceButton.setContentDescription("立即停止收音且不上传");
        cancelVoiceButton.setFilterTouchesWhenObscured(true);
        cancelVoiceButton.setVisibility(View.GONE);
        cancelVoiceButton.setOnClickListener(v -> {
            if (!service.active()) return;
            GuideConversation conv = service.conversation();
            if (conv != null) conv.endVoice();
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(dp(50), dp(46));
        cancelLp.leftMargin = dp(6);
        voiceRow.addView(cancelVoiceButton, cancelLp);

        clearInkButton = makeActionButton("清标", GLASS_INNER, 0x553cd6ec, TEXT_MUTED);
        clearInkButton.setSingleLine(true);
        clearInkButton.setContentDescription("清除屏幕标注");
        clearInkButton.setOnClickListener(v -> clearInk());
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(dp(50), dp(46));
        clearLp.leftMargin = dp(6);
        voiceRow.addView(clearInkButton, clearLp);

        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(-1, -2);
        voiceLp.topMargin = dp(7);
        card.addView(voiceRow, voiceLp);

        panelRoot.addView(card, new FrameLayout.LayoutParams(-1, -2));

        panelParams = new WindowManager.LayoutParams(
                computePanelWidth(), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT);
        panelParams.setFitInsetsTypes(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        panelParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED;
        panelParams.setTitle("AgentOS Guide Panel");
        applyPanelPosition();
    }

    private void attachPanelIfNeeded() {
        if (windows == null) return;
        ensurePanel();
        panelParams.width = computePanelWidth();
        if (replyScroll != null) {
            replyScroll.setMaxHeightPx(computeReplyMaxHeight());
        }
        applyPanelPosition();
        if (panelAttached) {
            safeUpdate(panelRoot, panelParams);
            return;
        }
        try {
            windows.addView(panelRoot, panelParams);
            panelAttached = true;
            refreshPanelState();
            scrollReplyToBottom();
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException ignored) {
            panelAttached = false;
        }
    }

    private void detachPanel() {
        if (!panelAttached || panelRoot == null || windows == null) {
            panelAttached = false;
            return;
        }
        panelAttached = false;
        safeRemove(panelRoot);
    }

    private void applyPanelPosition() {
        if (panelParams == null) return;
        panelParams.gravity = (panelAtTop ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL;
        panelParams.y = dp(12);
        if (panelAttached && panelRoot != null) {
            safeUpdate(panelRoot, panelParams);
        }
    }

    private void refreshDockToggle() {
        if (dockToggleView == null) return;
        dockToggleView.setText(panelAtTop ? "置底" : "置顶");
        dockToggleView.setContentDescription(panelAtTop ? "将面板移至底部" : "将面板移至顶部");
    }

    private void refreshPanelState() {
        if (panelRoot == null) return;
        boolean active = service.active();
        boolean guiding = service.guiding();
        if (panelTitleView != null) {
            panelTitleView.setText(guiding ? "指导" : "观察");
        }
        if (panelModeView != null) {
            if (currentApproval != null) {
                panelModeView.setText("· 待确认");
                panelModeView.setTextColor(AMBER);
            } else if ("recording".equals(voiceMode)) {
                panelModeView.setText("· 收音中");
                panelModeView.setTextColor(RECORDING);
            } else if ("transcribing".equals(voiceMode)) {
                panelModeView.setText("· 转写中");
                panelModeView.setTextColor(AMBER);
            } else if ("calling".equals(voiceMode)) {
                panelModeView.setText("· 通话中");
                panelModeView.setTextColor(RECORDING);
            } else if (guiding) {
                panelModeView.setText("· 仅提示");
                panelModeView.setTextColor(TEXT_MUTED);
            } else {
                panelModeView.setText("· 只读观察");
                panelModeView.setTextColor(OBSERVE_DOT);
            }
        }
        refreshDockToggle();
        if (replyView != null) {
            replyView.setText(lastStatus.isEmpty() ? defaultIdleText() : lastStatus);
        }
        boolean textEnabled = active && "idle".equals(voiceMode);
        if (questionInput != null) {
            questionInput.setEnabled(textEnabled);
        }
        if (sendButton != null) {
            sendButton.setEnabled(textEnabled);
            sendButton.setAlpha(textEnabled ? 1f : 0.45f);
        }
        refreshVoiceButtons();
        refreshInkButton();
    }

    private void refreshVoiceButtons() {
        if (dictateButton == null || callButton == null) return;
        boolean active = service.active();
        boolean guiding = service.guiding();
        boolean hasPerm = guiding && hasMicPermission();

        if (!active || !guiding) {
            dictateButton.setEnabled(false);
            dictateButton.setAlpha(0.5f);
            dictateButton.setText("单次语音");
            dictateButton.setTextColor(TEXT_DISABLED);
            dictateButton.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 13, 1));
            dictateButton.setContentDescription("观察模式不支持单次语音");

            callButton.setEnabled(false);
            callButton.setAlpha(0.5f);
            callButton.setText("持续通话");
            callButton.setTextColor(TEXT_DISABLED);
            callButton.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 13, 1));
            callButton.setContentDescription("观察模式不支持持续通话");
        } else if ("recording".equals(voiceMode)) {
            dictateButton.setEnabled(true);
            dictateButton.setAlpha(1f);
            dictateButton.setText("● 结束收音");
            dictateButton.setTextColor(TEXT_PRIMARY);
            dictateButton.setBackground(glassShape(RECORDING_SOFT, RECORDING, 13, 2));
            dictateButton.setContentDescription("正在单次收音，点击立即结束收音并上传转写");

            callButton.setEnabled(false);
            callButton.setAlpha(0.4f);
            callButton.setText("持续通话");
            callButton.setTextColor(TEXT_DISABLED);
            callButton.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 13, 1));
            callButton.setContentDescription("单次语音进行中，不能同时开启持续通话");
        } else if ("transcribing".equals(voiceMode)) {
            dictateButton.setEnabled(true);
            dictateButton.setAlpha(1f);
            dictateButton.setText("取消转写");
            dictateButton.setTextColor(AMBER);
            dictateButton.setBackground(glassShape(AMBER_SOFT, 0x99f5b84b, 13, 1));
            dictateButton.setContentDescription("正在云端转写，点击取消本次转写");

            callButton.setEnabled(false);
            callButton.setAlpha(0.4f);
            callButton.setText("持续通话");
            callButton.setTextColor(TEXT_DISABLED);
            callButton.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 13, 1));
            callButton.setContentDescription("正在转写中，不能同时开启持续通话");
        } else if ("calling".equals(voiceMode)) {
            dictateButton.setEnabled(false);
            dictateButton.setAlpha(0.4f);
            dictateButton.setText("单次语音");
            dictateButton.setTextColor(TEXT_DISABLED);
            dictateButton.setBackground(glassShape(GLASS_INNER, 0x333cd6ec, 13, 1));
            dictateButton.setContentDescription("持续通话中，请先结束通话");

            callButton.setEnabled(true);
            callButton.setAlpha(1f);
            callButton.setText("■ 结束通话");
            callButton.setTextColor(DANGER_TEXT);
            callButton.setBackground(glassShape(DANGER_SOFT, DANGER_BORDER, 13, 1.5f));
            callButton.setContentDescription("正在持续通话，点击立即结束通话");
        } else {
            int idleBorder = hasPerm ? GLASS_BORDER : 0x66f5b84b;
            int idleText = hasPerm ? TEXT_PRIMARY : AMBER;
            int idleFill = hasPerm ? CYAN_SOFT : AMBER_SOFT;

            dictateButton.setEnabled(true);
            dictateButton.setAlpha(1f);
            dictateButton.setText("单次语音");
            dictateButton.setTextColor(idleText);
            dictateButton.setBackground(glassShape(idleFill, idleBorder, 13, 1));
            dictateButton.setContentDescription(hasPerm
                    ? "单次语音，点击开始说话，停顿或再点结束并转写提交"
                    : "单次语音，尚未授予麦克风权限");

            callButton.setEnabled(true);
            callButton.setAlpha(1f);
            callButton.setText("持续通话");
            callButton.setTextColor(idleText);
            callButton.setBackground(glassShape(idleFill, idleBorder, 13, 1));
            callButton.setContentDescription(hasPerm
                    ? "持续通话，点击开启实时双向语音"
                    : "持续通话，尚未授予麦克风权限");
        }

        if (cancelVoiceButton != null) {
            cancelVoiceButton.setVisibility(active && guiding && "recording".equals(voiceMode)
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshInkButton() {
        if (clearInkButton == null) return;
        boolean hasInk = !activeMarks.isEmpty();
        clearInkButton.setVisibility(hasInk ? View.VISIBLE : View.GONE);
    }

    private void showInlineHint(String text) {
        if (hintView == null) return;
        hintView.setText(text);
        hintView.setVisibility(View.VISIBLE);
    }

    private void clearInlineHint() {
        if (hintView == null) return;
        hintView.setText("");
        hintView.setVisibility(View.GONE);
    }

    private void submitQuestion() {
        if (!showing || !service.active() || questionInput == null || !"idle".equals(voiceMode)) return;
        String raw = questionInput.getText().toString().trim();
        if (raw.isEmpty() || raw.getBytes(StandardCharsets.UTF_8).length > MAX_QUESTION_BYTES) {
            showInlineHint("请输入 1 至 8192 字节的问题。");
            return;
        }
        clearInlineHint();
        questionInput.setText("");
        hideSoftKeyboard();
        service.ask(raw);
    }

    private void hideSoftKeyboard() {
        if (questionInput == null) return;
        questionInput.clearFocus();
        InputMethodManager imm = service.getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(questionInput.getWindowToken(), 0);
        }
    }

    private void scrollReplyToBottom() {
        if (replyScroll == null) return;
        replyScroll.post(() -> {
            if (replyScroll != null) replyScroll.fullScroll(View.FOCUS_DOWN);
        });
    }

    static String normalizeVoiceMode(String mode) {
        if ("recording".equals(mode) || "transcribing".equals(mode) || "calling".equals(mode)) {
            return mode;
        }
        return "idle";
    }

    // ---- One-Time Approval Card ----

    private boolean showApprovalWindow(PendingApproval pending, String summary) {
        FrameLayout root = new FrameLayout(service) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                        && event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                    settleApproval(pending, false);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        root.setAccessibilityPaneTitle("AgentOS 单次确认");

        LinearLayout card = new LinearLayout(service);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(glassShape(GLASS_CARD, 0x99f5b84b, 20, 1));
        card.setElevation(dp(14));
        card.setForceDarkAllowed(false);

        LinearLayout header = new LinearLayout(service);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View dot = new View(service);
        dot.setBackground(ovalShape(AMBER));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dotLp.rightMargin = dp(8);
        header.addView(dot, dotLp);

        TextView title = new TextView(service);
        title.setText("单次确认");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTextColor(TEXT_PRIMARY);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        approvalCountdownView = new TextView(service);
        approvalCountdownView.setText((APPROVAL_TIMEOUT_MS / 1000L) + "s");
        approvalCountdownView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        approvalCountdownView.setTextColor(AMBER);
        approvalCountdownView.setPadding(dp(8), dp(2), dp(8), dp(2));
        approvalCountdownView.setBackground(glassShape(AMBER_SOFT, 0x55f5b84b, 8, 1));
        approvalCountdownView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(approvalCountdownView, new LinearLayout.LayoutParams(-2, -2));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        BoundedScrollView detailScroll = new BoundedScrollView(service, dp(132));
        detailScroll.setBackground(glassShape(GLASS_INNER, 0x403cd6ec, 12, 1));
        detailScroll.setPadding(dp(11), dp(9), dp(11), dp(9));
        TextView detailText = new TextView(service);
        detailText.setText(summary);
        detailText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        detailText.setTextColor(TEXT_PRIMARY);
        detailText.setLineSpacing(dp(2), 1f);
        detailScroll.addView(detailText, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(-1, -2);
        detailLp.topMargin = dp(10);
        card.addView(detailScroll, detailLp);

        TextView note = new TextView(service);
        note.setText("仅作本次信息确认，不授予系统权限或执行操作。超时自动拒绝。");
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        note.setTextColor(TEXT_MUTED);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(-1, -2);
        noteLp.topMargin = dp(8);
        card.addView(note, noteLp);

        LinearLayout actions = new LinearLayout(service);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        Button deny = makeActionButton("拒绝", DANGER_SOFT, DANGER_BORDER, DANGER_TEXT);
        deny.setFilterTouchesWhenObscured(true);
        deny.setOnClickListener(v -> settleApproval(pending, false));
        LinearLayout.LayoutParams denyLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        denyLp.rightMargin = dp(8);
        actions.addView(deny, denyLp);

        Button confirm = makeActionButton("确认一次", CYAN_PILL, GLASS_BORDER_STRONG, TEXT_PRIMARY);
        confirm.setFilterTouchesWhenObscured(true);
        confirm.setOnClickListener(v -> settleApproval(pending, true));
        actions.addView(confirm, new LinearLayout.LayoutParams(0, dp(48), 1f));

        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-1, -2);
        actionsLp.topMargin = dp(11);
        card.addView(actions, actionsLp);

        root.addView(card, new FrameLayout.LayoutParams(-1, -2));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                Math.min(dp(340), Math.max(dp(240), currentDisplayBounds().width() - dp(28))),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT);
        lp.setFitInsetsTypes(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        lp.setTitle("AgentOS Guide Approval");
        applyApprovalGravity(lp);

        try {
            windows.addView(root, lp);
            approvalRoot = root;
            approvalParams = lp;
            approvalAttached = true;
            return true;
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException ignored) {
            approvalCountdownView = null;
            return false;
        }
    }

    private void applyApprovalGravity(WindowManager.LayoutParams lp) {
        boolean placeBottom = panelAttached && panelAtTop;
        lp.gravity = (placeBottom ? Gravity.BOTTOM : Gravity.TOP) | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(14);
    }

    private void repositionApproval() {
        if (!approvalAttached || approvalRoot == null || approvalParams == null) return;
        applyApprovalGravity(approvalParams);
        safeUpdate(approvalRoot, approvalParams);
    }

    private void settleApproval(PendingApproval pending, boolean approved) {
        if (pending == null || pending.settled) return;
        pending.settled = true;
        if (pending.timeoutTask != null) main.removeCallbacks(pending.timeoutTask);
        if (pending.tickTask != null) main.removeCallbacks(pending.tickTask);
        if (currentApproval == pending) {
            currentApproval = null;
            detachApproval();
            refreshBallState();
            refreshPanelState();
        }
        pending.callback.accept(Boolean.valueOf(approved));
    }

    private void detachApproval() {
        approvalCountdownView = null;
        if (!approvalAttached || approvalRoot == null || windows == null) {
            approvalAttached = false;
            approvalRoot = null;
            approvalParams = null;
            return;
        }
        FrameLayout old = approvalRoot;
        approvalAttached = false;
        approvalRoot = null;
        approvalParams = null;
        safeRemove(old);
    }

    // ---- Ink Annotation Overlay ----
    // Kept underneath ball/panel/approval at 0x0 GONE when cleared so live draw() never disrupts PTT or IME.

    private void ensureInkWindowParams() {
        if (inkView == null) {
            inkView = new InkView(service);
        }
        if (inkParams == null) {
            inkParams = new WindowManager.LayoutParams(
                    0, 0,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | WindowManager.LayoutParams.FLAG_SECURE,
                    PixelFormat.TRANSLUCENT);
            inkParams.gravity = Gravity.TOP | Gravity.LEFT;
            inkParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            inkParams.setFitInsetsTypes(0);
            inkParams.setTitle("AgentOS Guide Ink");
        }
    }

    private void attachInkLayerHiddenIfNeeded() {
        if (inkAttached || windows == null) return;
        ensureInkWindowParams();
        inkView.setVisibility(View.GONE);
        inkParams.width = 0;
        inkParams.height = 0;
        try {
            windows.addView(inkView, inkParams);
            inkAttached = true;
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException ignored) {
            inkAttached = false;
        }
    }

    private boolean showInkLayer() {
        if (windows == null) return false;
        ensureInkWindowParams();
        inkParams.width = WindowManager.LayoutParams.MATCH_PARENT;
        inkParams.height = WindowManager.LayoutParams.MATCH_PARENT;
        inkView.setVisibility(View.VISIBLE);
        if (!inkAttached) {
            try {
                windows.addView(inkView, inkParams);
                inkAttached = true;
            } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException ignored) {
                inkAttached = false;
                return false;
            }
        } else {
            return safeUpdate(inkView, inkParams);
        }
        return true;
    }

    private void detachInk() {
        if (!inkAttached || inkView == null || windows == null) {
            inkAttached = false;
            return;
        }
        inkAttached = false;
        safeRemove(inkView);
    }

    // ---- Shared Helpers ----

    private TextView makeHeaderChip(String label, String contentDesc, View.OnClickListener listener) {
        TextView tv = new TextView(service);
        tv.setText(label);
        tv.setContentDescription(contentDesc);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(TEXT_MUTED);
        tv.setPadding(dp(10), 0, dp(10), 0);
        tv.setBackground(glassShape(GLASS_INNER, 0x503cd6ec, 10, 1));
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(listener);
        return tv;
    }

    private Button makeActionButton(String label, int fillColor, int borderColor, int textColor) {
        Button b = new Button(service);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        b.setTextColor(textColor);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setElevation(0);
        b.setStateListAnimator(null);
        b.setBackground(glassShape(fillColor, borderColor, 13, 1));
        return b;
    }

    private GradientDrawable glassShape(int fillColor, int strokeColor, float radiusDp, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dpF(radiusDp));
        d.setStroke(Math.max(1, Math.round(dpF(strokeDp))), strokeColor);
        return d;
    }

    private GradientDrawable ovalShape(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
    }

    private Rect currentDisplayBounds() {
        WindowMetrics metrics = windows.getCurrentWindowMetrics();
        return new Rect(metrics.getBounds());
    }

    private Rect safeInsets() {
        WindowMetrics metrics = windows.getCurrentWindowMetrics();
        android.graphics.Insets i = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        return new Rect(i.left, i.top, i.right, i.bottom);
    }

    private int computePanelWidth() {
        Rect bounds = currentDisplayBounds();
        Rect safe = safeInsets();
        int available = Math.max(dp(240), bounds.width() - safe.left - safe.right - dp(24));
        return Math.min(dp(344), available);
    }

    private int computeReplyMaxHeight() {
        Rect bounds = currentDisplayBounds();
        Rect safe = safeInsets();
        int usable = Math.max(dp(320), bounds.height() - safe.top - safe.bottom);
        return Math.min(dp(168), Math.max(dp(92), Math.round(usable * 0.22f)));
    }

    private void safeRemove(View v) {
        try {
            windows.removeViewImmediate(v);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // Window token may already be removed after service revocation.
        }
    }

    private boolean safeUpdate(View v, WindowManager.LayoutParams lp) {
        try {
            windows.updateViewLayout(v, lp);
            return true;
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // Window token may already be removed after service revocation.
            return false;
        }
    }

    private int dp(int n) {
        return Math.round(n * service.getResources().getDisplayMetrics().density);
    }

    private float dpF(float n) {
        return n * service.getResources().getDisplayMetrics().density;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ---- Pure Validation & Coordinate Mapping Helpers ----

    private static boolean isEmptyItemsCommand(JSONObject args) {
        if (args == null || args.length() != 1 || !args.has("items")) return false;
        Object raw = args.opt("items");
        return raw instanceof JSONArray && ((JSONArray) raw).length() == 0;
    }

    static ParsedDraw parseDrawArgs(JSONObject args, int imageWidth, int imageHeight,
                                    int winLeft, int winTop, int winRight, int winBottom) {
        if (args == null || args.length() != 1 || !args.has("items")) return null;
        Object rawItems = args.opt("items");
        if (!(rawItems instanceof JSONArray)) return null;
        JSONArray items = (JSONArray) rawItems;
        int count = items.length();
        if (count == 0) {
            return new ParsedDraw(Collections.emptyList());
        }
        if (count > MAX_MARKS) return null;
        if (imageWidth <= 0 || imageHeight <= 0 || imageWidth > MAX_DIMENSION || imageHeight > MAX_DIMENSION) {
            return null;
        }
        int winW = winRight - winLeft;
        int winH = winBottom - winTop;
        if (winW <= 0 || winH <= 0 || winW > MAX_DIMENSION || winH > MAX_DIMENSION) {
            return null;
        }
        if (Math.abs(winLeft) > MAX_COORD_ABS || Math.abs(winTop) > MAX_COORD_ABS
                || Math.abs(winRight) > MAX_COORD_ABS || Math.abs(winBottom) > MAX_COORD_ABS) {
            return null;
        }

        double scaleX = (double) winW / (double) imageWidth;
        double scaleY = (double) winH / (double) imageHeight;
        List<InkMark> marks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Object rawItem = items.opt(i);
            if (!(rawItem instanceof JSONObject)) return null;
            JSONObject item = (JSONObject) rawItem;
            Object rawType = item.opt("type");
            if (!(rawType instanceof String)) return null;
            String type = (String) rawType;
            switch (type) {
                case "circle": {
                    if (!onlyAllowedKeys(item, "type", "x", "y", "radius")) return null;
                    Double x = boundedDouble(item, "x", 0.0, imageWidth);
                    Double y = boundedDouble(item, "y", 0.0, imageHeight);
                    if (x == null || y == null) return null;
                    double radius;
                    if (item.has("radius")) {
                        Double r = boundedDouble(item, "radius", 2.0, Math.max(imageWidth, imageHeight));
                        if (r == null) return null;
                        radius = r.doubleValue();
                    } else {
                        radius = Math.max(12.0, Math.min(imageWidth, imageHeight) * 0.045);
                    }
                    float sx = (float) (winLeft + x.doubleValue() * scaleX);
                    float sy = (float) (winTop + y.doubleValue() * scaleY);
                    float rx = (float) (radius * scaleX);
                    float ry = (float) (radius * scaleY);
                    marks.add(new InkMark(InkMark.CIRCLE, sx, sy, rx, ry, ""));
                    break;
                }
                case "line": {
                    if (!onlyAllowedKeys(item, "type", "x", "y", "x2", "y2")) return null;
                    Double x = boundedDouble(item, "x", 0.0, imageWidth);
                    Double y = boundedDouble(item, "y", 0.0, imageHeight);
                    Double x2 = boundedDouble(item, "x2", 0.0, imageWidth);
                    Double y2 = boundedDouble(item, "y2", 0.0, imageHeight);
                    if (x == null || y == null || x2 == null || y2 == null) return null;
                    if (Math.hypot(x2.doubleValue() - x.doubleValue(), y2.doubleValue() - y.doubleValue()) < 1.0) {
                        return null;
                    }
                    float sx1 = (float) (winLeft + x.doubleValue() * scaleX);
                    float sy1 = (float) (winTop + y.doubleValue() * scaleY);
                    float sx2 = (float) (winLeft + x2.doubleValue() * scaleX);
                    float sy2 = (float) (winTop + y2.doubleValue() * scaleY);
                    marks.add(new InkMark(InkMark.LINE, sx1, sy1, sx2, sy2, ""));
                    break;
                }
                case "text": {
                    if (!onlyAllowedKeys(item, "type", "x", "y", "text")) return null;
                    Double x = boundedDouble(item, "x", 0.0, imageWidth);
                    Double y = boundedDouble(item, "y", 0.0, imageHeight);
                    Object rawText = item.opt("text");
                    if (x == null || y == null || !(rawText instanceof String)) return null;
                    String text = sanitizeAnnotationText((String) rawText);
                    if (text == null) return null;
                    float sx = (float) (winLeft + x.doubleValue() * scaleX);
                    float sy = (float) (winTop + y.doubleValue() * scaleY);
                    marks.add(new InkMark(InkMark.TEXT, sx, sy, 0f, 0f, text));
                    break;
                }
                default:
                    return null;
            }
        }
        return new ParsedDraw(marks);
    }

    private static boolean onlyAllowedKeys(JSONObject obj, String... allowed) {
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean ok = false;
            for (String candidate : allowed) {
                if (candidate.equals(key)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) return false;
        }
        return true;
    }

    private static Double boundedDouble(JSONObject obj, String key, double min, double max) {
        if (!obj.has(key)) return null;
        Object raw = obj.opt(key);
        if (!(raw instanceof Number)) return null;
        double value = ((Number) raw).doubleValue();
        if (!Double.isFinite(value) || value < min || value > max) return null;
        return Double.valueOf(value);
    }

    static String sanitizeAnnotationText(String raw) {
        if (raw == null || raw.length() > MAX_RAW_TEXT_CHARS) return null;
        String stripped = raw
                .replaceAll("[\\u202A-\\u202E\\u2066-\\u2069]", "")
                .replaceAll("[\\p{Cc}\\s]+", " ")
                .trim();
        if (stripped.isEmpty()) return null;
        if (stripped.codePointCount(0, stripped.length()) > MAX_TEXT_CODEPOINTS) return null;
        return stripped;
    }

    private static String sanitizeDisplayText(String raw, int maxChars) {
        if (raw == null) return "";
        String clean = raw.replace("\0", "").replaceAll("[\\u202A-\\u202E\\u2066-\\u2069]", "").trim();
        if (clean.length() > maxChars) {
            return clean.substring(0, maxChars) + "…";
        }
        return clean;
    }

    private static String sanitizeApprovalSummary(String raw) {
        String clean = sanitizeDisplayText(raw, MAX_APPROVAL_CODEPOINTS * 2);
        if (clean.isEmpty()) return "请确认本次提示。";
        int codePoints = clean.codePointCount(0, clean.length());
        if (codePoints > MAX_APPROVAL_CODEPOINTS) {
            int end = clean.offsetByCodePoints(0, MAX_APPROVAL_CODEPOINTS);
            return clean.substring(0, end) + "…";
        }
        return clean;
    }

    // ---- Inner Types ----

    private static final class PendingApproval {
        final Consumer<Boolean> callback;
        final long deadlineMs;
        final int gen;
        boolean settled;
        Runnable timeoutTask;
        Runnable tickTask;

        PendingApproval(Consumer<Boolean> callback, long deadlineMs, int gen) {
            this.callback = callback;
            this.deadlineMs = deadlineMs;
            this.gen = gen;
        }
    }

    static final class ParsedDraw {
        final List<InkMark> marks;

        ParsedDraw(List<InkMark> marks) {
            this.marks = marks;
        }
    }

    static final class InkMark {
        static final int CIRCLE = 1;
        static final int LINE = 2;
        static final int TEXT = 3;

        final int kind;
        final float x;
        final float y;
        final float p1; // rx for circle, x2 for line
        final float p2; // ry for circle, y2 for line
        final String text;

        InkMark(int kind, float x, float y, float p1, float p2, String text) {
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.p1 = p1;
            this.p2 = p2;
            this.text = text;
        }
    }

    private static final class BoundedScrollView extends ScrollView {
        private int maxHeightPx;

        BoundedScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        void setMaxHeightPx(int px) {
            if (maxHeightPx != px) {
                maxHeightPx = px;
                requestLayout();
            }
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int limited = heightMeasureSpec;
            if (maxHeightPx > 0) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                if (mode == MeasureSpec.UNSPECIFIED || size > maxHeightPx) {
                    limited = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST);
                }
            }
            super.onMeasure(widthMeasureSpec, limited);
        }
    }

    /** Discreet translucent cyan dark-glass floating ball with accessible state indicator. */
    private static final class BallView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path spark = new Path();
        private final RectF arcBounds = new RectF();
        private final float density;
        private final Runnable pulseTask = new Runnable() {
            @Override public void run() {
                pulseScheduled = false;
                if (shouldPulse() && isAttachedToWindow()) {
                    invalidate();
                }
            }
        };
        private boolean guiding = true;
        private String voiceMode = "idle";
        private boolean pendingApproval;
        private boolean unread;
        private boolean pulseScheduled;
        private RadialGradient fillShader;
        private float cachedRadius = -1f;

        BallView(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            setClickable(true);
            setFocusable(true);
            setForceDarkAllowed(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            setAccessibilityDelegate(new AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK, "展开面板"));
                }
            });
        }

        void setVisualState(boolean guiding, String voiceMode, boolean pendingApproval, boolean unread) {
            this.guiding = guiding;
            this.voiceMode = normalizeVoiceMode(voiceMode);
            this.pendingApproval = pendingApproval;
            this.unread = unread;
            if (!shouldPulse()) {
                removeCallbacks(pulseTask);
                pulseScheduled = false;
            }
            invalidate();
        }

        private boolean isMicLive() {
            return "recording".equals(voiceMode) || "calling".equals(voiceMode);
        }

        private boolean shouldPulse() {
            return (isMicLive() || pendingApproval) && ValueAnimator.areAnimatorsEnabled();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(pulseTask);
            pulseScheduled = false;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float radius = Math.min(getWidth(), getHeight()) * 0.5f - dp(4f);
            if (radius <= 0f) return;

            if (Float.compare(cachedRadius, radius) != 0) {
                cachedRadius = radius;
                fillShader = new RadialGradient(
                        cx - radius * 0.32f, cy - radius * 0.34f, radius * 1.48f,
                        new int[]{0xd1184c5f, 0xd80b2836, 0xe0051620},
                        new float[]{0f, 0.52f, 1f},
                        Shader.TileMode.CLAMP);
                float arm = radius * 0.42f;
                float inner = radius * 0.14f;
                spark.reset();
                spark.moveTo(cx, cy - arm);
                spark.quadTo(cx + inner * 0.65f, cy - inner * 0.65f, cx + arm, cy);
                spark.quadTo(cx + inner * 0.65f, cy + inner * 0.65f, cx, cy + arm);
                spark.quadTo(cx - inner * 0.65f, cy + inner * 0.65f, cx - arm, cy);
                spark.quadTo(cx - inner * 0.65f, cy - inner * 0.65f, cx, cy - arm);
                spark.close();
            }

            boolean pulsing = shouldPulse();
            boolean micLive = isMicLive();
            boolean transcribing = "transcribing".equals(voiceMode);
            float pulse = pulsing
                    ? (float) (0.5 + 0.5 * Math.sin(SystemClock.uptimeMillis() % 1400L * Math.PI / 700.0))
                    : 0f;

            // Subtle outer glow
            int glowColor = micLive ? RECORDING : (pendingApproval || transcribing) ? AMBER : CYAN;
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(pulsing ? 2.8f + pulse * 1.6f : 2.0f));
            paint.setColor(withAlpha(glowColor, pulsing ? Math.round(70 + 70 * pulse) : 38));
            canvas.drawCircle(cx, cy, radius + dp(1.4f), paint);

            // Translucent cyan dark-glass core
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(fillShader);
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setShader(null);

            // Crisp cyan glass rim
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.25f));
            int rimColor = micLive ? RECORDING : (pendingApproval || transcribing) ? AMBER : guiding ? GLASS_BORDER_STRONG : 0x998bb8c9;
            paint.setColor(rimColor);
            canvas.drawCircle(cx, cy, radius - dp(0.6f), paint);

            // Top-left specular glass arc
            float inset = radius * 0.14f;
            arcBounds.set(cx - radius + inset, cy - radius + inset, cx + radius - inset, cy + radius - inset);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(dp(1.4f));
            paint.setColor(0x66c9f7ff);
            canvas.drawArc(arcBounds, 202f, 76f, false, paint);

            // Center emblem: subtle ring in Observe, luminous cyan spark in Guide
            if (guiding) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(withAlpha(micLive ? RECORDING : transcribing ? AMBER : CYAN, 76));
                canvas.drawCircle(cx, cy, radius * 0.34f, paint);
                paint.setColor(micLive ? 0xffd7fff0 : transcribing ? 0xffffedc2 : 0xffdcf9ff);
                canvas.drawPath(spark, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(1.7f));
                paint.setColor(0xd9b8e6f2);
                canvas.drawCircle(cx, cy, radius * 0.28f, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(OBSERVE_DOT);
                canvas.drawCircle(cx, cy, radius * 0.10f, paint);
            }

            // Corner status badge dot
            if (micLive || transcribing || pendingApproval || unread) {
                float dx = cx + radius * 0.68f;
                float dy = cy - radius * 0.68f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xe6061722);
                canvas.drawCircle(dx, dy, dp(5.2f), paint);
                paint.setColor(micLive ? RECORDING : (pendingApproval || transcribing) ? AMBER : CYAN);
                canvas.drawCircle(dx, dy, dp(3.7f), paint);
            }

            if (pulsing && !pulseScheduled) {
                pulseScheduled = true;
                postDelayed(pulseTask, 64L);
            }
        }

        private static int withAlpha(int color, int alpha) {
            return (color & 0x00ffffff) | (Math.max(0, Math.min(255, alpha)) << 24);
        }

        private float dp(float value) {
            return value * density;
        }
    }

    /** Non-touchable transparent clipped hand-drawn ink overlay in exact screen coords. */
    private static final class InkView extends View {
        private static final int HALO = 0xe805151f;
        private static final int LABEL_BG = 0xd4061a26;
        private static final int LABEL_BORDER = 0xb338d4ec;
        private static final int LABEL_TEXT = 0xfff0fcff;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final RectF labelRect = new RectF();
        private final int[] origin = new int[2];
        private final float density;
        private final List<Path> ribbons = new ArrayList<>();
        private List<InkMark> marks = Collections.emptyList();
        private Rect clipBounds;

        InkView(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setFocusable(false);
            setClickable(false);
            setForceDarkAllowed(false);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            textPaint.setTextSize(dp(16.5f));
            textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            textPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setScene(List<InkMark> marks, Rect windowBounds) {
            this.marks = marks == null ? Collections.emptyList() : marks;
            this.clipBounds = windowBounds == null ? null : new Rect(windowBounds);
            ribbons.clear();
            for (InkMark mark : this.marks) {
                if (mark.kind == InkMark.CIRCLE) {
                    float rx = Math.max(dp(4f), mark.p1);
                    float ry = Math.max(dp(4f), mark.p2);
                    ribbons.add(HandInk.ribbon(HandInk.ellipse(mark.x, mark.y, rx, ry, density), dp(3.1f)));
                } else if (mark.kind == InkMark.LINE) {
                    ribbons.add(HandInk.ribbon(HandInk.line(mark.x, mark.y, mark.p1, mark.p2, density), dp(3.1f)));
                } else {
                    ribbons.add(null);
                }
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (marks.isEmpty() || clipBounds == null || clipBounds.isEmpty()) return;
            getLocationOnScreen(origin);
            int clipL = Math.max(0, clipBounds.left - origin[0]);
            int clipT = Math.max(0, clipBounds.top - origin[1]);
            int clipR = Math.min(getWidth(), clipBounds.right - origin[0]);
            int clipB = Math.min(getHeight(), clipBounds.bottom - origin[1]);
            if (clipR <= clipL || clipB <= clipT) return;

            canvas.save();
            canvas.clipRect(clipL, clipT, clipR, clipB);
            canvas.translate(-origin[0], -origin[1]);

            for (int i = 0; i < marks.size(); i++) {
                Path path = ribbons.get(i);
                if (path != null) {
                    drawRibbon(canvas, path, CYAN_INK, dp(2.4f));
                }
            }
            for (InkMark mark : marks) {
                if (mark.kind == InkMark.TEXT) {
                    drawChineseLabel(canvas, mark);
                }
            }
            canvas.restore();
        }

        private void drawRibbon(Canvas canvas, Path path, int inkColor, float haloWidth) {
            paint.setStyle(Paint.Style.FILL_AND_STROKE);
            paint.setStrokeWidth(haloWidth);
            paint.setColor(HALO);
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(inkColor);
            canvas.drawPath(path, paint);
        }

        private void drawChineseLabel(Canvas canvas, InkMark mark) {
            float margin = dp(6f);
            float padX = dp(9f);
            float padY = dp(5f);
            int maxTextWidth = (int) Math.min(dp(256f), Math.max(1f, clipBounds.width() - (margin + padX) * 2f));
            textPaint.setStyle(Paint.Style.FILL);
            int textWidth = Math.min(maxTextWidth,
                    Math.max(1, (int) Math.ceil(textPaint.measureText(mark.text) + dp(1f))));
            StaticLayout layout = StaticLayout.Builder.obtain(
                    mark.text, 0, mark.text.length(), textPaint, textWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(true)
                    .setMaxLines(6)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();

            float boxW = textWidth + padX * 2f;
            float boxH = layout.getHeight() + padY * 2f + dp(2f);
            float minX = clipBounds.left + margin;
            float maxX = Math.max(minX, clipBounds.right - margin - boxW);
            float minY = clipBounds.top + margin;
            float maxY = Math.max(minY, clipBounds.bottom - margin - boxH);
            float left = Math.max(minX, Math.min(mark.x, maxX));
            float top = Math.max(minY, Math.min(mark.y, maxY));

            canvas.save();
            canvas.translate(left, top);
            canvas.rotate(-1.0f, boxW * 0.5f, boxH * 0.5f);

            labelRect.set(0f, 0f, boxW, boxH);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(LABEL_BG);
            canvas.drawRoundRect(labelRect, dp(10f), dp(10f), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.2f));
            paint.setColor(LABEL_BORDER);
            canvas.drawRoundRect(labelRect, dp(10f), dp(10f), paint);

            canvas.translate(padX, padY);
            textPaint.setStyle(Paint.Style.FILL);
            textPaint.setColor(LABEL_TEXT);
            layout.draw(canvas);
            if (layout.getLineCount() == 1 && textWidth > dp(16f)) {
                float base = layout.getLineBottom(0) + dp(1f);
                float[] underline = HandInk.line(0f, base, textWidth, base - dp(0.6f), density);
                drawRibbon(canvas, HandInk.ribbon(underline, dp(1.5f)), CYAN_INK, dp(1.0f));
            }
            canvas.restore();
        }

        private float dp(float value) {
            return value * density;
        }
    }

    /** Generates slightly irregular hand-drawn ink strokes and merges them into one solid ribbon path. */
    private static final class HandInk {
        private static final float TAU = (float) (Math.PI * 2.0);

        private HandInk() {}

        static float[] ellipse(float cx, float cy, float rx, float ry, float density) {
            float avgR = 0.5f * (rx + ry);
            float overlap = Math.min(0.28f, 7f * density / Math.max(1f, avgR));
            float sweep = TAU + overlap;
            int steps = Math.max(32, Math.min(160, (int) Math.ceil(avgR * sweep / Math.max(1f, 5f * density))));
            float wobbleX = Math.min(2.6f * density, rx * 0.07f);
            float wobbleY = Math.min(2.6f * density, ry * 0.07f);
            float[] stroke = new float[(steps + 1) * 3];
            for (int i = 0; i <= steps; i++) {
                float t = (float) i / steps;
                float turned = sweep * t;
                float angle = -1.12f + turned;
                float wobble = 0.52f * sin(2f * angle + 0.7f)
                        + 0.30f * sin(3f * angle - 0.5f)
                        + 0.18f * sin(5f * angle + 1.2f);
                float lift = smoothStep((turned - TAU + overlap) / (2f * overlap));
                float mod = wobble + 0.55f * lift;
                float px = cx + (rx + wobbleX * mod) * (float) Math.cos(angle);
                float py = cy + (ry + wobbleY * mod) * sin(angle);
                put(stroke, i, px, py, pressure(turned * avgR, sweep * avgR, density));
            }
            return stroke;
        }

        static float[] line(float x1, float y1, float x2, float y2, float density) {
            float dx = x2 - x1;
            float dy = y2 - y1;
            float length = (float) Math.hypot(dx, dy);
            if (length < 0.01f) return new float[]{x1, y1, 0.9f};
            int steps = Math.max(4, Math.min(24, (int) Math.ceil(length / Math.max(1f, 7f * density))));
            float bow = Math.min(length * 0.045f, 2.3f * density);
            float phase = 0.7f;
            float[] stroke = new float[(steps + 1) * 3];
            put(stroke, 0, x1, y1, pressure(0f, length, density));
            for (int i = 1; i < steps; i++) {
                float t = 0.5f * (1f - (float) Math.cos(Math.PI * i / steps));
                float offset = bow * 4f * t * (1f - t) * (0.84f + 0.16f * sin(TAU * t + phase));
                float px = x1 + dx * t - dy * offset / length;
                float py = y1 + dy * t + dx * offset / length;
                put(stroke, i, px, py, pressure(length * t, length, density));
            }
            put(stroke, steps, x2, y2, pressure(length, length, density));
            return stroke;
        }

        static Path ribbon(float[] stroke, float width) {
            Path path = new Path();
            for (int i = 0; i < stroke.length; i += 3) {
                float x = stroke[i];
                float y = stroke[i + 1];
                float r = width * 0.5f * stroke[i + 2];
                path.addCircle(x, y, r, Path.Direction.CW);
                if (i == 0) continue;
                float px = stroke[i - 3];
                float py = stroke[i - 2];
                float pr = width * 0.5f * stroke[i - 1];
                float dx = x - px;
                float dy = y - py;
                float len = (float) Math.hypot(dx, dy);
                if (len < 0.01f) continue;
                float nx = -dy / len;
                float ny = dx / len;
                path.moveTo(px - nx * pr, py - ny * pr);
                path.lineTo(x - nx * r, y - ny * r);
                path.lineTo(x + nx * r, y + ny * r);
                path.lineTo(px + nx * pr, py + ny * pr);
                path.close();
            }
            return path;
        }

        private static float pressure(float distance, float length, float density) {
            float safeLen = Math.max(1f, length);
            float t = distance / safeLen;
            float wave = 1.0f + 0.11f * sin(TAU * t - 0.8f) + 0.06f * sin(2.3f * TAU * t + 0.5f);
            float start = smoothStep(distance / Math.min(11f * density, safeLen * 0.24f));
            float end = smoothStep((safeLen - distance) / Math.min(14f * density, safeLen * 0.28f));
            return wave * (0.58f + 0.42f * start) * (0.48f + 0.52f * end);
        }

        private static float smoothStep(float t) {
            float c = Math.max(0f, Math.min(1f, t));
            return c * c * (3f - 2f * c);
        }

        private static float sin(float angle) {
            return (float) Math.sin(angle);
        }

        private static void put(float[] stroke, int index, float x, float y, float w) {
            int offset = index * 3;
            stroke[offset] = x;
            stroke[offset + 1] = y;
            stroke[offset + 2] = w;
        }
    }
}
