package ai.agentos.nativeprobe;

import android.animation.ValueAnimator;
import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * TYPE_APPLICATION_OVERLAY floating console hosting {@link DesktopBall} and dispatching
 * explicit user gestures to {@link DesktopChat}. No autonomous reading, control, or audio.
 * All public methods are main-thread contract methods.
 */
public final class DesktopOverlay {
    private static final String PREFS_NAME = "desktop_orb";
    private static final String KEY_FX = "fx";
    private static final String KEY_FY = "fy";

    private static final int BALL_SIZE_DP = 52;
    private static final int EDGE_SNAP_DP = 16;
    private static final int SAFE_MARGIN_DP = 6;
    private static final float AWAKE_ALPHA = 0.94f;
    private static final float IDLE_ALPHA = 0.58f;
    private static final long FADE_DELAY_MS = 4000L;
    private static final long TUCK_DELAY_MS = 2300L;
    private static final long LONG_PRESS_MS = 360L;

    private final DesktopService service;
    private final WindowManager windows;
    private final SharedPreferences prefs;
    private final DesktopHud hud;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int ballSize;
    private final int edgeSnapPx;
    private final int touchSlop;
    private final int longPressSlop;
    private final BallTouchHandler ballTouch;

    private final Runnable fadeTask = this::fadeBall;
    private final Runnable tuckTask = this::tuckBall;
    private final ComponentCallbacks configCallback = new ComponentCallbacks() {
        @Override public void onConfigurationChanged(Configuration newConfig) {
            main.post(DesktopOverlay.this::handleConfigChanged);
        }

        @Override public void onLowMemory() {
        }
    };

    private boolean shown;
    private boolean closed;
    private boolean configRegistered;
    private String mode = "idle";
    private int usagePercent = -1;
    private String draft = "";

    private FrameLayout ballHost;
    private DesktopBall ballView;
    private WindowManager.LayoutParams ballParams;
    private boolean ballAttached;
    private boolean tucked;
    private int restX;
    private ValueAnimator snapAnimator;

    private LinearLayout panel;
    private LinearLayout closingPanel;
    private WindowManager.LayoutParams panelParams;
    private boolean panelAttached;
    private boolean composerOpen;
    private long outsideDismissAtMs;

    // Menu references for live state updates without rebuilding window.
    private View headerDot;
    private TextView headerState;
    private TextView headerUsage;
    private TileViews micTile;
    private TileViews callTile;
    private TileViews stopTile;

    // Composer references (focusable ONLY while composerOpen is true).
    private EditText composerInput;
    private TextView composerStatus;

    public DesktopOverlay(DesktopService svc) {
        if (svc == null) throw new IllegalArgumentException("DesktopService required");
        this.service = svc;
        this.windows = svc.getSystemService(WindowManager.class);
        this.prefs = svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.hud = new DesktopHud(svc, windows);
        this.ballSize = dp(BALL_SIZE_DP);
        this.edgeSnapPx = dp(EDGE_SNAP_DP);
        this.touchSlop = Math.max(1, ViewConfiguration.get(svc).getScaledTouchSlop());
        this.longPressSlop = Math.max(Math.round(touchSlop * 1.5f), dp(18));
        this.ballTouch = new BallTouchHandler();
    }

    public boolean isBallAttached() {
        return ballAttached;
    }

    public void show() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::show);
            return;
        }
        if (closed || windows == null) {
            shown = false;
            return;
        }
        attachBall();
        if (!ballAttached) {
            shown = false;
            hud.setVisible(false);
            unregisterConfigCallback();
            return;
        }
        shown = true;
        registerConfigCallback();
        syncBallVisuals();
        hud.setMode(mode);
        hud.setVisible(true);
        wakeBall();
    }

    public void hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::hide);
            return;
        }
        shown = false;
        main.removeCallbacks(fadeTask);
        main.removeCallbacks(tuckTask);
        cancelSnap();
        // Cancel hold before detaching; re-entrant state updates see shown == false.
        ballTouch.cancelAndReleaseHold();
        dismissPanel(false);
        hud.setVisible(false);
        detachBall();
        unregisterConfigCallback();
    }

    public void close() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::close);
            return;
        }
        if (closed) return;
        closed = true;
        draft = "";
        hide();
        hud.close();
        ballView = null;
        ballHost = null;
    }

    public void subtitle(String role, String text) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final String r = role;
            final String t = text;
            main.post(() -> subtitle(r, t));
            return;
        }
        if (closed) return;
        hud.setSubtitle(role, text);
        if (composerOpen && composerStatus != null && "status".equals(DesktopHud.normalizeRole(role))) {
            String clean = DesktopHud.collapseSingleLine(text);
            if (!clean.isEmpty()) {
                composerStatus.setText(clean);
                composerStatus.setTextColor(DesktopHud.GLASS_ACCENT);
                composerStatus.setVisibility(View.VISIBLE);
            }
        }
    }

    public void state(String nextMode) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final String m = nextMode;
            main.post(() -> state(m));
            return;
        }
        if (closed) return;
        String clean = DesktopHud.normalizeMode(nextMode);
        boolean changed = !clean.equals(mode);
        mode = clean;
        if (ballView != null) {
            ballView.state(mode);
        }
        hud.setMode(mode);
        if (shown) {
            if (!"idle".equals(mode) && tucked) {
                revealBall(true);
            }
            if (panelAttached && !composerOpen) {
                refreshMenuState();
            }
            updateBallAccessibility();
            if (changed) wakeBall();
        }
    }

    public void usage(int percent) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final int p = percent;
            main.post(() -> usage(p));
            return;
        }
        if (closed) return;
        int clamped = percent < 0 ? -1 : Math.min(100, percent);
        usagePercent = clamped;
        if (ballView != null) {
            ballView.usage(usagePercent);
        }
        if (panelAttached && !composerOpen) {
            refreshHeaderUsage();
        }
        updateBallAccessibility();
    }

    private void attachBall() {
        if (ballAttached && ballHost != null && ballHost.isAttachedToWindow()) {
            return;
        }
        if (ballHost == null) {
            FrameLayout host = new FrameLayout(service);
            host.setClipChildren(false);
            host.setFocusable(false);
            host.setClickable(true);
            host.setOnTouchListener(ballTouch);
            host.setOnClickListener(v -> onBallTap());

            DesktopBall orb = new DesktopBall(service);
            orb.setClickable(false);
            orb.setFocusable(false);
            orb.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            host.addView(orb, new FrameLayout.LayoutParams(ballSize, ballSize, Gravity.CENTER));

            ballHost = host;
            ballView = orb;
        }

        if (ballParams == null) {
            ballParams = new WindowManager.LayoutParams(
                    ballSize, ballSize,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            ballParams.gravity = Gravity.TOP | Gravity.LEFT;
            ballParams.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            ballParams.setFitInsetsTypes(0);
        }

        applySavedPosition();
        ballHost.setAlpha(AWAKE_ALPHA);
        ballHost.setScaleX(1f);
        ballHost.setScaleY(1f);
        try {
            windows.addView(ballHost, ballParams);
            ballAttached = true;
        } catch (WindowManager.BadTokenException | SecurityException | IllegalArgumentException err) {
            ballAttached = false;
            hud.setSubtitle("status", "无法显示悬浮球，请检查悬浮窗权限");
        }
    }

    private void detachBall() {
        if (!ballAttached || ballHost == null) {
            ballAttached = false;
            return;
        }
        ballHost.animate().cancel();
        try {
            windows.removeViewImmediate(ballHost);
        } catch (IllegalArgumentException ignored) {
            // Already removed during teardown.
        }
        ballAttached = false;
        tucked = false;
    }

    private void syncBallVisuals() {
        if (ballView == null) return;
        ballView.state(mode);
        ballView.usage(usagePercent);
        updateBallAccessibility();
    }

    private void updateBallAccessibility() {
        if (ballHost == null) return;
        String usageText = usagePercent >= 0 ? "上下文 " + usagePercent + "%" : "上下文未知";
        String actionText;
        if (tucked) {
            actionText = "展开悬浮球";
        } else if (panelAttached) {
            actionText = "关闭悬浮面板";
        } else {
            actionText = "轻点打开面板，长按按住说话";
        }
        ballHost.setContentDescription("AgentOS 悬浮球 · " + DesktopHud.modeLabel(mode)
                + " · " + usageText + " · " + actionText);
    }

    private void applySavedPosition() {
        Rect safe = safeBounds();
        int rangeX = Math.max(1, safe.width() - ballSize);
        int rangeY = Math.max(1, safe.height() - ballSize);
        float fx = clampFloat(prefs.getFloat(KEY_FX, 1f), 0f, 1f);
        float fy = clampFloat(prefs.getFloat(KEY_FY, 0.34f), 0f, 1f);
        restX = clamp(safe.left + Math.round(fx * rangeX), safe.left, safe.right - ballSize);
        int y = clamp(safe.top + Math.round(fy * rangeY), safe.top, safe.bottom - ballSize);
        int edge = dockingEdge(safe, restX);
        if (edge < 0) restX = safe.left;
        else if (edge > 0) restX = safe.right - ballSize;
        tucked = false;
        ballParams.x = restX;
        ballParams.y = y;
    }

    private void persistPosition(int x, int y) {
        Rect safe = safeBounds();
        int rangeX = Math.max(1, safe.width() - ballSize);
        int rangeY = Math.max(1, safe.height() - ballSize);
        float fx = clampFloat((float) (x - safe.left) / rangeX, 0f, 1f);
        float fy = clampFloat((float) (y - safe.top) / rangeY, 0f, 1f);
        prefs.edit().putFloat(KEY_FX, fx).putFloat(KEY_FY, fy).apply();
    }

    private void handleConfigChanged() {
        if (closed || !shown) return;
        hud.onConfigurationChanged();
        if (ballAttached && ballHost != null && ballParams != null) {
            cancelSnap();
            applySavedPosition();
            safeUpdate(ballHost, ballParams);
        }
        if (panelAttached && panel != null && panelParams != null) {
            if (composerOpen) {
                positionComposer(safeBounds());
            } else {
                positionMenu(safeBounds());
            }
            safeUpdate(panel, panelParams);
        }
        wakeBall();
    }

    private void onBallTap() {
        if (closed || !shown) return;
        if (tucked) {
            revealBall(true);
            wakeBall();
            return;
        }
        if (panelAttached) {
            dismissPanel(true);
        } else {
            openMenu();
        }
    }

    private void wakeBall() {
        main.removeCallbacks(fadeTask);
        main.removeCallbacks(tuckTask);
        if (!shown || !ballAttached || ballHost == null) return;
        boolean keepBright = panelAttached || !"idle".equals(mode);
        ballHost.animate().alpha(keepBright ? 1f : AWAKE_ALPHA)
                .scaleX(1f).scaleY(1f).setDuration(120L).start();
        if (!panelAttached && "idle".equals(mode)) {
            main.postDelayed(fadeTask, FADE_DELAY_MS);
            if (!tucked) {
                main.postDelayed(tuckTask, TUCK_DELAY_MS);
            }
        }
    }

    private void fadeBall() {
        if (!shown || !ballAttached || ballHost == null || panelAttached || !"idle".equals(mode)) {
            return;
        }
        ballHost.animate().alpha(IDLE_ALPHA).setDuration(360L).start();
    }

    private void snapAfterDrag() {
        if (!ballAttached || ballParams == null) return;
        Rect safe = safeBounds();
        int edge = dockingEdge(safe, ballParams.x);
        restX = edge == 0 ? clamp(ballParams.x, safe.left, safe.right - ballSize)
                : edge < 0 ? safe.left : safe.right - ballSize;
        ballParams.y = clamp(ballParams.y, safe.top, safe.bottom - ballSize);
        persistPosition(restX, ballParams.y);
        slideBallX(restX, true);
    }

    private int dockingEdge(Rect safe, int x) {
        if (Math.abs(x - safe.left) <= edgeSnapPx) return -1;
        if (Math.abs(x - (safe.right - ballSize)) <= edgeSnapPx) return 1;
        return 0;
    }

    private void tuckBall() {
        if (!shown || closed || tucked || panelAttached || ballTouch.isPressed()
                || !"idle".equals(mode) || !ballAttached || ballParams == null) {
            return;
        }
        Rect safe = safeBounds();
        int edge = dockingEdge(safe, restX);
        if (edge == 0) return;
        restX = edge < 0 ? safe.left : safe.right - ballSize;
        tucked = true;
        int targetX = edge < 0 ? restX - ballSize / 2 : restX + ballSize / 2;
        slideBallX(targetX, true);
        updateBallAccessibility();
    }

    private void revealBall(boolean animate) {
        if (!tucked) return;
        tucked = false;
        slideBallX(restX, animate);
        updateBallAccessibility();
    }

    private void slideBallX(int targetX, boolean animate) {
        cancelSnap();
        if (!ballAttached || ballHost == null || ballParams == null) return;
        if (targetX == ballParams.x) return;
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            ballParams.x = targetX;
            safeUpdate(ballHost, ballParams);
            return;
        }
        snapAnimator = ValueAnimator.ofInt(ballParams.x, targetX);
        snapAnimator.setDuration(250L);
        snapAnimator.setInterpolator(new DecelerateInterpolator(1.7f));
        snapAnimator.addUpdateListener(anim -> {
            if (!ballAttached || !shown || ballHost == null || ballParams == null) return;
            ballParams.x = (Integer) anim.getAnimatedValue();
            safeUpdate(ballHost, ballParams);
        });
        snapAnimator.start();
    }

    private void cancelSnap() {
        if (snapAnimator != null) {
            snapAnimator.cancel();
            snapAnimator = null;
        }
    }

    private void openMenu() {
        if (closed || !shown || windows == null) return;
        dismissPanel(false);
        composerOpen = false;

        LinearLayout card = glassCard(18);
        card.setPadding(dp(8), dp(7), dp(8), dp(8));
        card.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                outsideDismissAtMs = SystemClock.uptimeMillis();
                dismissPanel(true);
                return true;
            }
            return false;
        });

        // Header row: status dot + concise state + optional usage + close button.
        LinearLayout header = new LinearLayout(service);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, 0, dp(4));

        headerDot = new View(service);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(6);
        header.addView(headerDot, dotLp);

        headerState = label("", 12f, DesktopHud.GLASS_INK);
        headerState.setSingleLine(true);
        header.addView(headerState, new LinearLayout.LayoutParams(-2, -2));

        headerUsage = label("", 10.5f, DesktopHud.GLASS_MUTED);
        headerUsage.setSingleLine(true);
        headerUsage.setPadding(dp(5), dp(1), dp(5), dp(1));
        headerUsage.setBackground(DesktopHud.pillDrawable(0x88dce8f8, 0x80ffffff, dp(8)));
        LinearLayout.LayoutParams usageLp = new LinearLayout.LayoutParams(-2, -2);
        usageLp.leftMargin = dp(5);
        header.addView(headerUsage, usageLp);

        header.addView(new View(service), new LinearLayout.LayoutParams(0, 1, 1f));

        ImageView closeBtn = new ImageView(service);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER);
        closeBtn.setImageDrawable(new DesktopHud.IconDrawable(
                DesktopHud.IconDrawable.Kind.CLOSE, DesktopHud.GLASS_ICON, dp(15)));
        closeBtn.setBackground(tileBackground(0x88f4f8ff, 0x70dde8f6, 11));
        closeBtn.setContentDescription("关闭面板");
        closeBtn.setTooltipText("关闭面板");
        closeBtn.setFocusable(true);
        closeBtn.setOnClickListener(v -> dismissPanel(true));
        attachPressFeedback(closeBtn);
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Row 1: Single mic dictation | Independent live call | Keyboard composer.
        LinearLayout row1 = new LinearLayout(service);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        micTile = addTile(row1, DesktopHud.IconDrawable.Kind.MIC, "单次语音输入",
                DesktopHud.GLASS_ICON, this::onDictationClicked);
        callTile = addTile(row1, DesktopHud.IconDrawable.Kind.CALL, "独立持续通话",
                DesktopHud.GLASS_CALL, this::onCallClicked);
        addTile(row1, DesktopHud.IconDrawable.Kind.KEYBOARD, "键盘输入并发送",
                DesktopHud.GLASS_ICON, this::openComposer);
        card.addView(row1, new LinearLayout.LayoutParams(-1, -2));

        // Row 2: Open AgentOS / Settings | Emergency stop | Hide orb.
        LinearLayout row2 = new LinearLayout(service);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        addTile(row2, DesktopHud.IconDrawable.Kind.SETTINGS, "打开 AgentOS 与设置",
                DesktopHud.GLASS_ICON, this::onOpenAppClicked);
        stopTile = addTile(row2, DesktopHud.IconDrawable.Kind.STOP, "紧急停止当前任务或语音",
                DesktopHud.GLASS_STOP, this::onStopClicked);
        addTile(row2, DesktopHud.IconDrawable.Kind.HIDE, "隐藏并关闭悬浮球",
                DesktopHud.GLASS_MUTED, this::onHideOrbClicked);
        card.addView(row2, new LinearLayout.LayoutParams(-1, -2));

        panel = card;
        refreshMenuState();
        animateMenuTiles();

        Rect safe = safeBounds();
        int width = Math.min(dp(208), safe.width());
        panelParams = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        panelParams.gravity = Gravity.TOP | Gravity.LEFT;
        panelParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        positionMenu(safe);
        attachPanel();
    }

    private TileViews addTile(LinearLayout row, DesktopHud.IconDrawable.Kind kind,
                              String contentDesc, int color, Runnable action) {
        LinearLayout tile = new LinearLayout(service);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setFocusable(true);
        tile.setMinimumHeight(dp(46));
        tile.setPadding(dp(4), dp(4), dp(4), dp(4));
        tile.setContentDescription(contentDesc);
        tile.setTooltipText(contentDesc);
        tile.setBackground(tileBackground(0xeef8fbff, 0xd4e2eefc, 14));
        tile.setOnClickListener(v -> action.run());
        attachPressFeedback(tile);

        ImageView icon = new ImageView(service);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setImageDrawable(new DesktopHud.IconDrawable(kind, color, dp(22)));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(28)));

        LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        tileLp.setMargins(dp(3), dp(3), dp(3), dp(3));
        row.addView(tile, tileLp);
        return new TileViews(tile, icon);
    }

    private void animateMenuTiles() {
        if (!ValueAnimator.areAnimatorsEnabled() || panel == null) return;
        int index = 0;
        for (int r = 1; r < panel.getChildCount(); r++) {
            View child = panel.getChildAt(r);
            if (!(child instanceof LinearLayout)) continue;
            LinearLayout row = (LinearLayout) child;
            for (int c = 0; c < row.getChildCount(); c++) {
                View tile = row.getChildAt(c);
                float targetAlpha = tile.getAlpha();
                tile.setAlpha(0f);
                tile.setTranslationY(dp(7));
                tile.animate().alpha(targetAlpha).translationY(0f)
                        .setStartDelay(24L + index * 22L)
                        .setDuration(190L)
                        .setInterpolator(new DecelerateInterpolator(1.6f))
                        .withEndAction(() -> tile.animate().setStartDelay(0L)).start();
                index++;
            }
        }
    }

    private void refreshMenuState() {
        if (headerDot == null || headerState == null) return;
        headerState.setText(DesktopHud.modeLabel(mode));
        headerDot.setBackground(DesktopHud.pillDrawable(stateDotColor(mode), 0, dp(4)));
        refreshHeaderUsage();

        boolean micActive = "recording".equals(mode) || "transcribing".equals(mode);
        boolean micAllowed = service.micEnabled();
        if (micTile != null) {
            if (micActive) {
                String label = "transcribing".equals(mode) ? "单次语音转写中" : "结束单次语音";
                micTile.tile.setBackground(tileBackground(0xecf0fdf8, 0xd8b8f0db, 14, 0xff34d399));
                micTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.MIC, DesktopHud.GLASS_RECORD, dp(22)));
                micTile.tile.setContentDescription(label);
                micTile.tile.setTooltipText(label);
                micTile.tile.setAlpha(1f);
            } else {
                String label = micAllowed ? "单次语音输入" : "单次语音输入（未授权麦克风）";
                micTile.tile.setBackground(tileBackground(0xeef8fbff, 0xd4e2eefc, 14));
                int color = micAllowed ? DesktopHud.GLASS_ICON : DesktopHud.GLASS_MUTED;
                micTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.MIC, color, dp(22)));
                micTile.tile.setContentDescription(label);
                micTile.tile.setTooltipText(label);
                micTile.tile.setAlpha(micAllowed ? 1f : 0.68f);
            }
        }

        boolean callActive = "calling".equals(mode);
        if (callTile != null) {
            if (callActive) {
                String label = "挂断持续通话";
                callTile.tile.setBackground(tileBackground(0xede6f6ff, 0xd6b9e2fb, 14, 0xff0ea5e9));
                callTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.CALL, DesktopHud.GLASS_CALL, dp(22)));
                callTile.tile.setContentDescription(label);
                callTile.tile.setTooltipText(label);
                callTile.tile.setAlpha(1f);
            } else {
                String label = micAllowed ? "独立持续通话" : "独立持续通话（未授权麦克风）";
                callTile.tile.setBackground(tileBackground(0xeef8fbff, 0xd4e2eefc, 14));
                int color = micAllowed ? DesktopHud.GLASS_CALL : DesktopHud.GLASS_MUTED;
                callTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.CALL, color, dp(22)));
                callTile.tile.setContentDescription(label);
                callTile.tile.setTooltipText(label);
                callTile.tile.setAlpha(micAllowed ? 1f : 0.68f);
            }
        }

        DesktopChat chat = service.chat();
        boolean active = !"idle".equals(mode) || (chat != null && chat.busy());
        if (stopTile != null) {
            if (active) {
                stopTile.tile.setBackground(tileBackground(0xedfff1f4, 0xddf8ccd7, 14, 0xffe11d48));
                stopTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.STOP, DesktopHud.GLASS_STOP, dp(22)));
                stopTile.tile.setAlpha(1f);
            } else {
                stopTile.tile.setBackground(tileBackground(0xeef8fbff, 0xd4e2eefc, 14));
                stopTile.icon.setImageDrawable(new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.STOP, DesktopHud.GLASS_STOP, dp(22)));
                stopTile.tile.setAlpha(0.76f);
            }
        }
    }

    private void refreshHeaderUsage() {
        if (headerUsage == null) return;
        if (usagePercent >= 0) {
            headerUsage.setText(usagePercent + "%");
            headerUsage.setVisibility(View.VISIBLE);
        } else {
            headerUsage.setVisibility(View.GONE);
        }
    }

    private void onDictationClicked() {
        if (!service.micEnabled()) {
            subtitle("status", "未开启麦克风，请在 AgentOS 中授权并重开悬浮球");
            return;
        }
        DesktopChat chat = service.chat();
        if (chat == null) return;
        dismissPanel(true);
        chat.toggleDictation();
    }

    private void onCallClicked() {
        if (!service.micEnabled()) {
            subtitle("status", "未开启麦克风，请在 AgentOS 中授权并重开悬浮球");
            return;
        }
        DesktopChat chat = service.chat();
        if (chat == null) return;
        dismissPanel(true);
        chat.toggleCall();
    }

    private void onOpenAppClicked() {
        dismissPanel(false);
        service.openApp();
    }

    private void onStopClicked() {
        DesktopChat chat = service.chat();
        dismissPanel(true);
        if (chat != null) {
            chat.stop();
        }
    }

    private void onHideOrbClicked() {
        dismissPanel(false);
        service.hideOrb();
    }

    private void openComposer() {
        if (closed || !shown || windows == null) return;
        dismissPanel(false);
        composerOpen = true;

        LinearLayout card = new LinearLayout(service) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                        && event.getAction() == KeyEvent.ACTION_UP) {
                    dismissPanel(true);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassBackground(20));
        card.setElevation(dp(12));
        card.setPadding(dp(12), dp(8), dp(12), dp(12));
        card.setFocusableInTouchMode(true);
        card.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                outsideDismissAtMs = SystemClock.uptimeMillis();
                dismissPanel(true);
                return true;
            }
            return false;
        });

        LinearLayout header = new LinearLayout(service);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(label("直接发送对话", 14.5f, DesktopHud.GLASS_INK),
                new LinearLayout.LayoutParams(0, -2, 1f));

        ImageView closeBtn = new ImageView(service);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER);
        closeBtn.setImageDrawable(new DesktopHud.IconDrawable(
                DesktopHud.IconDrawable.Kind.CLOSE, DesktopHud.GLASS_ICON, dp(18)));
        closeBtn.setBackground(tileBackground(0x99f4f8ff, 0x77dde8f6, 12));
        closeBtn.setContentDescription("关闭输入框");
        closeBtn.setFocusable(true);
        closeBtn.setOnClickListener(v -> dismissPanel(true));
        attachPressFeedback(closeBtn);
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        composerStatus = label("", 12f, DesktopHud.GLASS_ACCENT);
        composerStatus.setSingleLine(true);
        composerStatus.setEllipsize(TextUtils.TruncateAt.END);
        composerStatus.setPadding(dp(2), dp(2), dp(2), dp(4));
        composerStatus.setVisibility(View.GONE);
        card.addView(composerStatus, new LinearLayout.LayoutParams(-1, -2));

        EditText editor = new EditText(service);
        editor.setTextColor(DesktopHud.GLASS_INK);
        editor.setHintTextColor(DesktopHud.GLASS_MUTED);
        editor.setTextSize(14.5f);
        editor.setHint("输入消息，直接发送给 ChatGPT…");
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editor.setSingleLine(false);
        editor.setMaxLines(4);
        editor.setMinLines(2);
        editor.setHorizontallyScrolling(false);
        editor.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setPadding(dp(11), dp(10), dp(11), dp(10));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(0xe6ffffff);
        inputBg.setStroke(dp(1), 0xc8cfe0f5);
        inputBg.setCornerRadius(dp(14));
        editor.setBackground(inputBg);
        editor.setText(draft);
        editor.setSelection(editor.length());
        editor.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitComposer();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(-1, -2);
        inputLp.topMargin = dp(4);
        card.addView(editor, inputLp);
        composerInput = editor;

        LinearLayout footer = new LinearLayout(service);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(-1, -2);
        footerLp.topMargin = dp(8);

        Button menuBtn = pillButton("面板", false, DesktopHud.GLASS_INK);
        menuBtn.setContentDescription("返回图标面板");
        menuBtn.setOnClickListener(v -> {
            draft = editor.getText().toString();
            openMenu();
        });
        footer.addView(menuBtn, new LinearLayout.LayoutParams(-2, dp(40)));
        footer.addView(new View(service), new LinearLayout.LayoutParams(0, 1, 1f));

        Button sendBtn = pillButton("发送", true, DesktopHud.GLASS_ON_PRIMARY);
        sendBtn.setContentDescription("发送消息");
        sendBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                new DesktopHud.IconDrawable(
                        DesktopHud.IconDrawable.Kind.SEND, DesktopHud.GLASS_ON_PRIMARY, dp(15)),
                null);
        sendBtn.setCompoundDrawablePadding(dp(4));
        sendBtn.setOnClickListener(v -> submitComposer());
        footer.addView(sendBtn, new LinearLayout.LayoutParams(dp(84), dp(40)));
        card.addView(footer, footerLp);

        panel = card;
        Rect safe = safeBounds();
        int width = Math.min(dp(320), safe.width());
        // Focusable ONLY while composer is open.
        panelParams = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        panelParams.gravity = Gravity.TOP | Gravity.LEFT;
        panelParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        panelParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        positionComposer(safe);
        editor.requestFocus();
        if (attachPanel()) {
            requestKeyboardWhenFocused(editor);
        }
    }

    private void submitComposer() {
        if (composerInput == null) return;
        String text = composerInput.getText().toString().trim();
        if (text.isEmpty()) {
            if (composerStatus != null) {
                composerStatus.setText("请输入要发送的内容");
                composerStatus.setTextColor(DesktopHud.GLASS_STOP);
                composerStatus.setVisibility(View.VISIBLE);
            }
            return;
        }
        DesktopChat chat = service.chat();
        if (chat == null) {
            if (composerStatus != null) {
                composerStatus.setText("对话服务暂不可用");
                composerStatus.setTextColor(DesktopHud.GLASS_STOP);
                composerStatus.setVisibility(View.VISIBLE);
            }
            return;
        }
        draft = "";
        dismissPanel(true);
        chat.send(text);
    }

    private void requestKeyboardWhenFocused(EditText editor) {
        if (editor.hasWindowFocus()) {
            editor.post(() -> showIme(editor));
            return;
        }
        editor.getViewTreeObserver().addOnWindowFocusChangeListener(
                new ViewTreeObserver.OnWindowFocusChangeListener() {
                    @Override public void onWindowFocusChanged(boolean hasFocus) {
                        if (!hasFocus) return;
                        editor.getViewTreeObserver().removeOnWindowFocusChangeListener(this);
                        editor.post(() -> showIme(editor));
                    }
                });
    }

    private void showIme(EditText editor) {
        if (!composerOpen || composerInput != editor || !editor.isAttachedToWindow()) return;
        editor.requestFocus();
        WindowInsetsController controller = editor.getWindowInsetsController();
        if (controller != null) {
            controller.show(WindowInsets.Type.ime());
            main.postDelayed(() -> {
                if (!composerOpen || composerInput != editor || !editor.hasWindowFocus()) return;
                WindowInsets insets = editor.getRootWindowInsets();
                if (insets == null || !insets.isVisible(WindowInsets.Type.ime())) {
                    InputMethodManager imm = service.getSystemService(InputMethodManager.class);
                    if (imm != null) imm.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
                }
            }, 160L);
            return;
        }
        InputMethodManager imm = service.getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
    }

    private boolean attachPanel() {
        finishClosingPanel();
        if (panel == null || panelParams == null || windows == null) return false;
        if (ballParams != null && panelParams.width > 0) {
            panel.setPivotX(ballParams.x < panelParams.x ? 0f : panelParams.width);
        }
        panel.setPivotY(dp(18));
        panel.setAlpha(0f);
        panel.setScaleX(0.84f);
        panel.setScaleY(0.86f);
        try {
            windows.addView(panel, panelParams);
            panelAttached = true;
            if (ValueAnimator.areAnimatorsEnabled()) {
                panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L)
                        .setInterpolator(new DecelerateInterpolator(1.6f)).start();
            } else {
                panel.setAlpha(1f);
                panel.setScaleX(1f);
                panel.setScaleY(1f);
            }
            updateBallAccessibility();
            wakeBall();
            return true;
        } catch (WindowManager.BadTokenException | SecurityException | IllegalArgumentException err) {
            panel = null;
            panelAttached = false;
            clearPanelRefs();
            hud.setSubtitle("status", "无法显示悬浮面板");
            return false;
        }
    }

    private void dismissPanel(boolean animated) {
        finishClosingPanel();
        if (composerInput != null) {
            if (composerOpen) {
                // Preserve unsent text across accidental dismissals/hides.
                String current = composerInput.getText().toString();
                if (!current.isEmpty() || !draft.isEmpty()) draft = current;
            }
            if (composerInput.getWindowToken() != null) {
                InputMethodManager imm = service.getSystemService(InputMethodManager.class);
                if (imm != null) imm.hideSoftInputFromWindow(composerInput.getWindowToken(), 0);
            }
        }
        LinearLayout old = panel;
        panel = null;
        boolean wasAttached = panelAttached;
        panelAttached = false;
        clearPanelRefs();
        if (old == null || !wasAttached) {
            return;
        }
        old.animate().cancel();
        if (animated && ValueAnimator.areAnimatorsEnabled()) {
            closingPanel = old;
            old.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(110L)
                    .withEndAction(() -> {
                        if (closingPanel == old) finishClosingPanel();
                    }).start();
        } else {
            removeWindowSafe(old);
        }
        updateBallAccessibility();
        wakeBall();
    }

    private void finishClosingPanel() {
        LinearLayout old = closingPanel;
        if (old == null) return;
        closingPanel = null;
        old.animate().cancel();
        removeWindowSafe(old);
    }

    private void clearPanelRefs() {
        composerOpen = false;
        composerInput = null;
        composerStatus = null;
        headerDot = null;
        headerState = null;
        headerUsage = null;
        micTile = null;
        callTile = null;
        stopTile = null;
    }

    private void positionMenu(Rect safe) {
        if (panel == null || panelParams == null || ballParams == null) return;
        panel.measure(
                View.MeasureSpec.makeMeasureSpec(panelParams.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(safe.height(), View.MeasureSpec.AT_MOST));
        int h = panel.getMeasuredHeight();
        int gap = dp(10);
        int leftCandidate = ballParams.x - panelParams.width - gap;
        int rightCandidate = ballParams.x + ballSize + gap;
        int x;
        int y = ballParams.y + (ballSize - h) / 2;
        if (rightCandidate + panelParams.width <= safe.right) {
            x = rightCandidate;
        } else if (leftCandidate >= safe.left) {
            x = leftCandidate;
        } else {
            x = ballParams.x + (ballSize - panelParams.width) / 2;
            int below = ballParams.y + ballSize + gap;
            y = below + h <= safe.bottom ? below : ballParams.y - h - gap;
        }
        panelParams.x = clamp(x, safe.left, Math.max(safe.left, safe.right - panelParams.width));
        panelParams.y = clamp(y, safe.top, Math.max(safe.top, safe.bottom - h));
    }

    private void positionComposer(Rect safe) {
        if (panelParams == null) return;
        panelParams.x = safe.left + Math.max(0, (safe.width() - panelParams.width) / 2);
        panelParams.y = safe.top + dp(24);
    }

    private Rect safeBounds() {
        WindowMetrics metrics = windows.getCurrentWindowMetrics();
        Rect full = metrics.getBounds();
        Insets bars = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int margin = dp(SAFE_MARGIN_DP);
        int left = full.left + bars.left + margin;
        int top = full.top + bars.top + margin;
        int right = Math.max(left + ballSize, full.right - bars.right - margin);
        int bottom = Math.max(top + ballSize, full.bottom - bars.bottom - margin);
        return new Rect(left, top, right, bottom);
    }

    private void registerConfigCallback() {
        if (configRegistered) return;
        service.registerComponentCallbacks(configCallback);
        configRegistered = true;
    }

    private void unregisterConfigCallback() {
        if (!configRegistered) return;
        try {
            service.unregisterComponentCallbacks(configCallback);
        } catch (IllegalArgumentException ignored) {
            // Safe guard if service already tearing down.
        }
        configRegistered = false;
    }

    private void safeUpdate(View view, WindowManager.LayoutParams params) {
        if (windows == null || view == null || !view.isAttachedToWindow()) return;
        try {
            windows.updateViewLayout(view, params);
        } catch (IllegalArgumentException ignored) {
            // Detached concurrently.
        }
    }

    private void removeWindowSafe(View view) {
        if (windows == null || view == null) return;
        try {
            windows.removeViewImmediate(view);
        } catch (IllegalArgumentException ignored) {
            // Already detached.
        }
    }

    private LinearLayout glassCard(int radiusDp) {
        LinearLayout box = new LinearLayout(service);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(glassBackground(radiusDp));
        box.setElevation(dp(12));
        return box;
    }

    private GradientDrawable glassBackground(int radiusDp) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xf2f9fcff, 0xebecf3ff, 0xeee9e6f6});
        bg.setCornerRadius(dp(radiusDp));
        bg.setStroke(dp(1), 0xe6ffffff);
        return bg;
    }

    private RippleDrawable tileBackground(int top, int bottom, int radiusDp) {
        return tileBackground(top, bottom, radiusDp, 0xc4ffffff);
    }

    private RippleDrawable tileBackground(int top, int bottom, int radiusDp, int strokeColor) {
        GradientDrawable shape = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        shape.setCornerRadius(dp(radiusDp));
        shape.setStroke(dp(1), strokeColor);
        return new RippleDrawable(ColorStateList.valueOf(0x446a8ec4), shape, null);
    }

    private Button pillButton(String text, boolean primary, int textColor) {
        Button button = new Button(service);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(13f);
        button.setTextColor(textColor);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setPadding(dp(13), 0, dp(13), 0);
        button.setBackground(tileBackground(
                primary ? 0xff3b78f6 : 0xeef5faff,
                primary ? DesktopHud.GLASS_ACCENT : 0xd4dfebf9,
                13,
                primary ? 0x66ffffff : 0xc4ffffff));
        attachPressFeedback(button);
        return button;
    }

    private TextView label(String text, float sp, int color) {
        TextView view = new TextView(service);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private void attachPressFeedback(View view) {
        view.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(85L).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(115L).start();
            }
            return false;
        });
    }

    private static int stateDotColor(String mode) {
        switch (mode) {
            case "recording":
                return 0xff10b981;
            case "transcribing":
                return 0xfff59e0b;
            case "calling":
                return 0xff0ea5e9;
            case "holding":
                return 0xff22c55e;
            case "working":
                return 0xff2563eb;
            default:
                return 0xff94a3b8;
        }
    }

    private int dp(int value) {
        return Math.round(value * service.getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static float clampFloat(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    private static final class TileViews {
        final LinearLayout tile;
        final ImageView icon;

        TileViews(LinearLayout tile, ImageView icon) {
            this.tile = tile;
            this.icon = icon;
        }
    }

    /**
     * Gesture state machine owned by DesktopOverlay (never DesktopBall):
     * - Drag anywhere with normalized persistence; snap only when near left/right edge.
     * - No accidental tap after drag, long-press, or multi-touch.
     * - Long-press starts push-to-talk ONLY while pressed via chat.hold(true/false).
     */
    private final class BallTouchHandler implements View.OnTouchListener {
        private final Runnable holdTimeout = this::onLongPressTimeout;
        private boolean pressed;
        private boolean moved;
        private boolean longPressArmed;
        private boolean longPressConsumed;
        private boolean holding;
        private boolean cancelled;
        private boolean skipTapForGesture;
        private float originX;
        private float originY;
        private int fromX;
        private int fromY;

        boolean isPressed() {
            return pressed;
        }

        void cancelAndReleaseHold() {
            main.removeCallbacks(holdTimeout);
            boolean wasHolding = holding;
            pressed = false;
            moved = false;
            longPressArmed = false;
            longPressConsumed = false;
            holding = false;
            cancelled = false;
            skipTapForGesture = false;
            if (wasHolding) {
                DesktopChat chat = service.chat();
                if (chat != null) chat.hold(false);
            }
        }

        private void onLongPressTimeout() {
            if (!pressed || moved || !longPressArmed || longPressConsumed || cancelled || !shown || tucked) {
                return;
            }
            longPressArmed = false;
            longPressConsumed = true;
            if (ballHost != null) {
                ballHost.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            }
            if (!service.micEnabled()) {
                subtitle("status", "未开启麦克风，请在 AgentOS 中授权并重开悬浮球");
                return;
            }
            DesktopChat chat = service.chat();
            if (chat == null) return;
            holding = true;
            chat.hold(true);
        }

        @Override public boolean onTouch(View view, MotionEvent event) {
            if (ballParams == null || !ballAttached) return false;
            long now = SystemClock.uptimeMillis();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    cancelAndReleaseHold();
                    cancelSnap();
                    main.removeCallbacks(fadeTask);
                    main.removeCallbacks(tuckTask);
                    skipTapForGesture = panelAttached || (now - outsideDismissAtMs < 150L);
                    pressed = true;
                    originX = event.getRawX();
                    originY = event.getRawY();
                    fromX = ballParams.x;
                    fromY = ballParams.y;
                    view.animate().alpha(1f).scaleX(0.90f).scaleY(0.90f).setDuration(90L).start();
                    if (!tucked && !panelAttached) {
                        longPressArmed = true;
                        main.postDelayed(holdTimeout, LONG_PRESS_MS);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!pressed || longPressConsumed || cancelled || holding) return true;
                    float dx = event.getRawX() - originX;
                    float dy = event.getRawY() - originY;
                    if (!moved) {
                        float activeSlop = longPressArmed ? longPressSlop : touchSlop;
                        if (Math.hypot(dx, dy) < activeSlop) return true;
                        longPressArmed = false;
                        main.removeCallbacks(holdTimeout);
                        moved = true;
                        if (panelAttached) dismissPanel(false);
                        if (tucked) {
                            revealBall(false);
                            fromX = ballParams.x;
                        }
                    }
                    Rect safe = safeBounds();
                    ballParams.x = clamp(fromX + Math.round(dx), safe.left, safe.right - ballSize);
                    ballParams.y = clamp(fromY + Math.round(dy), safe.top, safe.bottom - ballSize);
                    safeUpdate(ballHost, ballParams);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                    main.removeCallbacks(holdTimeout);
                    longPressArmed = false;
                    cancelled = true;
                    if (holding) {
                        holding = false;
                        DesktopChat chat = service.chat();
                        if (chat != null) chat.hold(false);
                    }
                    return true;
                case MotionEvent.ACTION_UP: {
                    main.removeCallbacks(holdTimeout);
                    boolean wasHolding = holding;
                    boolean wasMoved = moved;
                    boolean wasConsumed = longPressConsumed || cancelled;
                    boolean skipTap = skipTapForGesture;
                    pressed = false;
                    moved = false;
                    longPressArmed = false;
                    longPressConsumed = false;
                    holding = false;
                    cancelled = false;
                    skipTapForGesture = false;
                    if (wasHolding) {
                        DesktopChat chat = service.chat();
                        if (chat != null) chat.hold(false);
                    } else if (wasConsumed) {
                        // Long-press or multi-touch consumed; never fire tap.
                    } else if (wasMoved) {
                        snapAfterDrag();
                    } else if (!skipTap) {
                        view.performClick();
                    }
                    wakeBall();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    main.removeCallbacks(holdTimeout);
                    boolean wasHolding = holding;
                    boolean wasMoved = moved;
                    boolean wasConsumed = longPressConsumed || cancelled;
                    pressed = false;
                    moved = false;
                    longPressArmed = false;
                    longPressConsumed = false;
                    holding = false;
                    cancelled = false;
                    skipTapForGesture = false;
                    if (wasHolding) {
                        DesktopChat chat = service.chat();
                        if (chat != null) chat.hold(false);
                    } else if (wasMoved && !wasConsumed) {
                        snapAfterDrag();
                    }
                    wakeBall();
                    return true;
                }
                default:
                    return false;
            }
        }
    }
}
