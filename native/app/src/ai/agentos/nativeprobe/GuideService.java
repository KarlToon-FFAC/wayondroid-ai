package ai.agentos.nativeprobe;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONObject;

/**
 * Accessibility service for the Observe / Guide session. Standby: subscribes to no events.
 * A session exists only after the user manually confirmed one package; it is revoked on any
 * foreground / lock / expiry / sensitive / interrupt / service death. Never issues gestures.
 */
public final class GuideService extends AccessibilityService {
    private static volatile GuideService current;

    private static final long TICK_MS = 1000L;
    private static final long LAUNCH_POLL_MS = 250L;
    private static final long IDENTITY_MS = 5000L;
    private static final long SCAN_DEBOUNCE_MS = 400L;
    private static final int LOST_STRIKES = 3;
    private static final int SESSION_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean scanBusy = new AtomicBoolean();
    private HandlerThread scanThread;
    private Handler scanHandler;

    // Session state. Written on main thread only, read anywhere.
    private volatile boolean pending;
    private volatile boolean activated;
    private volatile boolean guide;
    private volatile long sessionId;
    private volatile String targetPackage = "";
    private volatile int targetWindowId = -1;
    private volatile long deadline;
    private volatile GuideCapture capture;
    private volatile GuideOverlay overlay;
    private volatile GuideConversation conversation;
    private GuideBridge bridge;
    private GuidePolicy.PackageId identity;
    private long launchDeadline;
    private long lastIdentityCheck;
    private int strikes;
    private boolean scanScheduled;
    private BroadcastReceiver screenReceiver;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!pending && !activated) return;
            onTick();
            if (pending || activated) main.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable launchPoll = new Runnable() {
        @Override public void run() {
            if (!pending) return;
            pollLaunch();
        }
    };

    private final Runnable scanRun = new Runnable() {
        @Override public void run() {
            scanScheduled = false;
            startScan();
        }
    };

    /** Nullable: the connected service instance. */
    public static GuideService current() { return current; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        current = this;
        applyEventTypes(0);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !activated) return;
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs == null ? null : pkgCs.toString();
        if (getPackageName().equals(pkg)) return; // own overlay / UI events are suppressed
        int type = event.getEventType();
        boolean fromTarget = pkg != null && pkg.equals(targetPackage);
        switch (type) {
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:
                checkForeground(true);
                if (!activated) return;
                if (fromTarget || pkg == null) pageChanged();
                break;
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
            case AccessibilityEvent.TYPE_VIEW_SCROLLED:
            case AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED:
                if (fromTarget) pageChanged();
                break;
            default:
                break;
        }
    }

    @Override
    public void onInterrupt() {
        stopSession("revoked");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        stopSession("revoked");
        if (current == this) current = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopSession("revoked");
        if (current == this) current = null;
        HandlerThread t = scanThread;
        scanThread = null; scanHandler = null;
        if (t != null) t.quitSafely();
        super.onDestroy();
    }

    // ---- public interface -------------------------------------------------------------

    /** Main thread. Launches the user-confirmed target; activation waits for its window. */
    public boolean begin(String targetPackage, boolean guide) {
        if (Looper.myLooper() != Looper.getMainLooper() || current != this) return false;
        if (pending || activated) return false;
        if (GuidePolicy.targetDenied(this, targetPackage) != null) return false;
        GuidePolicy.PackageId id;
        try {
            id = GuidePolicy.identity(this, targetPackage);
        } catch (Exception e) {
            return false;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(targetPackage);
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

        this.targetPackage = targetPackage;
        this.guide = guide;
        this.identity = id;
        this.targetWindowId = -1;
        this.strikes = 0;
        this.sessionId++;
        this.capture = new GuideCapture(this);
        this.pending = true;
        DesktopService.guideChanged(true);
        this.launchDeadline = SystemClock.elapsedRealtime() + GuidePolicy.LAUNCH_MS;
        try {
            startActivity(launch);
        } catch (Exception e) {
            stopSession("launch_failed");
            return false;
        }
        main.removeCallbacks(launchPoll);
        main.postDelayed(launchPoll, LAUNCH_POLL_MS);
        return true;
    }

    /** True from a successful begin() until the session ends (including the launch wait). */
    public boolean active() { return pending || activated; }

    public boolean guiding() { return guide && (pending || activated); }

    /** Ends the session; reason is a fixed code. Idempotent, any thread. */
    public void stopSession(String fixedReason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final String r = fixedReason;
            main.post(new Runnable() { @Override public void run() { stopSession(r); } });
            return;
        }
        if (!pending && !activated) return;
        String reason = GuidePolicy.normalizeReason(fixedReason);
        boolean wasActivated = activated;
        pending = false;
        activated = false;
        sessionId++;
        main.removeCallbacks(tick);
        main.removeCallbacks(launchPoll);
        main.removeCallbacks(scanRun);
        scanScheduled = false;
        unregisterScreenReceiver();
        applyEventTypes(0);

        GuideBridge b = bridge; bridge = null;
        GuideConversation c = conversation; conversation = null;
        GuideOverlay o = overlay; overlay = null;
        GuideCapture cap = capture; capture = null;
        try { if (b != null) b.close(); } catch (Throwable ignored) { }
        try { if (c != null) c.close(); } catch (Throwable ignored) { }
        try { if (o != null) o.close(); } catch (Throwable ignored) { }
        try { if (cap != null) cap.invalidate(); } catch (Throwable ignored) { }
        targetWindowId = -1;
        targetPackage = "";
        identity = null;
        deadline = 0L;
        guide = false;
        DesktopService.guideChanged(false);
        if (!"user".equals(reason) || wasActivated) {
            try {
                Toast.makeText(this, GuidePolicy.reasonText(reason), Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) { }
        }
    }

    /** Main thread. */
    public void ask(String userText) {
        GuideConversation c = conversation;
        if (activated && c != null) c.ask(userText);
    }

    /** Main thread. */
    public void listen(boolean pressed) {
        GuideConversation c = conversation;
        if (activated && c != null) c.listen(pressed);
    }

    public GuideOverlay overlay() { return overlay; }

    public GuideConversation conversation() { return conversation; }

    // ---- shared contract for helpers -------------------------------------------------

    /** Unique; increments on every grant and every stop. */
    long sessionId() { return sessionId; }

    int targetWindowId() { return targetWindowId; }

    String targetPackage() { return targetPackage; }

    /** Any thread: invalidates the capture map and clears ink. */
    void clearPage() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(new Runnable() { @Override public void run() { clearPage(); } });
            return;
        }
        GuideCapture cap = capture;
        GuideOverlay o = overlay;
        try { if (cap != null) cap.invalidate(); } catch (Throwable ignored) { }
        try { if (o != null && activated) o.clearInk(); } catch (Throwable ignored) { }
    }

    /** Worker thread. Validates the session before and after delegating. */
    JSONObject dispatch(String tool, JSONObject args) throws Exception {
        long sid = sessionId;
        GuideCapture cap = capture;
        if (!activated || cap == null || current != this) throw new IllegalStateException("inactive");
        if (SystemClock.elapsedRealtime() >= deadline) {
            stopSession("expired");
            throw new IllegalStateException("inactive");
        }
        JSONObject out = cap.dispatch(tool, args);
        if (!activated || sessionId != sid || current != this) throw new IllegalStateException("inactive");
        return out;
    }

    // ---- launch / activation ----------------------------------------------------------

    private void pollLaunch() {
        if (current != this) { stopSession("revoked"); return; }
        AccessibilityWindowInfo w = findTargetWindow(true);
        if (w != null) {
            int id = w.getId();
            activate(id);
            return;
        }
        if (SystemClock.elapsedRealtime() >= launchDeadline) {
            stopSession("launch_failed");
            return;
        }
        main.postDelayed(launchPoll, LAUNCH_POLL_MS);
    }

    private void activate(int windowId) {
        try {
            GuidePolicy.PackageId now = GuidePolicy.identity(this, targetPackage);
            if (!now.same(identity) || GuidePolicy.targetDenied(this, targetPackage) != null) {
                stopSession("package_changed");
                return;
            }
        } catch (Exception e) {
            stopSession("package_changed");
            return;
        }
        if (isLockedOrOff()) { stopSession(isScreenOff() ? "screen_off" : "locked"); return; }
        targetWindowId = windowId;
        deadline = SystemClock.elapsedRealtime() + GuidePolicy.SESSION_MS;
        lastIdentityCheck = SystemClock.elapsedRealtime();
        strikes = 0;
        pending = false;
        activated = true;
        sessionId++;
        registerScreenReceiver();
        applyEventTypes(SESSION_EVENTS);

        GuideOverlay o = new GuideOverlay(this);
        overlay = o;
        conversation = new GuideConversation(this);
        try {
            o.show();
            o.status(guide ? "指导中" : "观察中");
        } catch (Throwable t) {
            stopSession("launch_failed");
            return;
        }
        GuideBridge b = new GuideBridge(this);
        bridge = b;
        boolean ok;
        try { ok = b.start(); } catch (Throwable t) { ok = false; }
        if (!ok) { stopSession("bridge_failed"); return; }
        main.removeCallbacks(tick);
        main.postDelayed(tick, TICK_MS);
        scheduleScan();
    }

    // ---- policy checks ----------------------------------------------------------------

    private void onTick() {
        if (current != this) { stopSession("revoked"); return; }
        long now = SystemClock.elapsedRealtime();
        if (activated) {
            if (now >= deadline) { stopSession("expired"); return; }
            if (isScreenOff()) { stopSession("screen_off"); return; }
            if (isLockedOrOff()) { stopSession("locked"); return; }
            if (now - lastIdentityCheck >= IDENTITY_MS) {
                lastIdentityCheck = now;
                try {
                    if (!GuidePolicy.identity(this, targetPackage).same(identity)
                            || GuidePolicy.targetDenied(this, targetPackage) != null) {
                        stopSession("package_changed");
                        return;
                    }
                } catch (Exception e) {
                    stopSession("package_changed");
                    return;
                }
            }
            checkForeground(false);
        }
    }

    private boolean isScreenOff() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && !pm.isInteractive();
    }

    private boolean isLockedOrOff() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return isScreenOff() || (km != null && (km.isKeyguardLocked() || km.isDeviceLocked()));
    }

    /** Re-resolves the target window; revokes when another app is in front or target vanished. */
    private void checkForeground(boolean fromEvent) {
        if (!activated) return;
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null || windows.isEmpty()) {
            if (++strikes >= LOST_STRIKES) stopSession("foreground_lost");
            return;
        }
        String own = getPackageName();
        int foundTarget = -1;
        boolean targetActive = false;
        for (AccessibilityWindowInfo w : windows) {
            if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            String p = windowPackage(w);
            if (p == null) continue;
            boolean front = w.isActive() || w.isFocused();
            if (p.equals(targetPackage)) {
                if (foundTarget < 0 || front) foundTarget = w.getId();
                if (front) targetActive = true;
            } else if (front) {
                stopSession(p.equals(own) ? "foreground_lost" : "foreground_lost");
                return;
            }
        }
        if (foundTarget < 0) {
            if (++strikes >= LOST_STRIKES) stopSession("foreground_lost");
            return;
        }
        if (!targetActive) {
            AccessibilityWindowInfo tw = null;
            for (AccessibilityWindowInfo w : windows) if (w != null && w.getId() == foundTarget) tw = w;
            if (tw != null && ownPanelOver(this, windows, tw)) {
                strikes = 0;
                if (foundTarget != targetWindowId) { targetWindowId = foundTarget; clearPage(); scheduleScan(); }
                return;
            }
            if (++strikes >= LOST_STRIKES) stopSession("foreground_lost");
            return;
        }
        strikes = 0;
        if (foundTarget != targetWindowId) {
            targetWindowId = foundTarget;
            clearPage();
            scheduleScan();
        }
    }

    /**
     * Narrow exception: the target lost focus only because this app's own accessibility overlay
     * is focused/active. Target must still be the topmost application window on its display and
     * no foreign window may be active/focused (keyboards allowed).
     */
    static boolean ownPanelOver(GuideService svc, List<AccessibilityWindowInfo> windows,
                                AccessibilityWindowInfo target) {
        if (svc == null || windows == null || target == null) return false;
        String own = svc.getPackageName();
        boolean ownFront = false;
        boolean topChecked = false;
        int display = target.getDisplayId();
        for (AccessibilityWindowInfo w : windows) { // z-order, topmost first
            if (w == null || w.getDisplayId() != display) continue;
            int type = w.getType();
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION && !topChecked) {
                topChecked = true;
                if (w.getId() != target.getId()) return false;
            }
            boolean front = w.isActive() || w.isFocused();
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                String p = windowPackage(w);
                if (own.equals(p)) { if (front) ownFront = true; continue; }
                if (front) return false;
                continue;
            }
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            if (w.getId() == target.getId()) continue;
            if (front) return false;
        }
        return ownFront && topChecked;
    }

    private AccessibilityWindowInfo findTargetWindow(boolean requireFront) {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null) return null;
        for (AccessibilityWindowInfo w : windows) {
            if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            if (requireFront && !(w.isActive() || w.isFocused())) continue;
            if (targetPackage.equals(windowPackage(w))) return w;
        }
        return null;
    }

    private static String windowPackage(AccessibilityWindowInfo w) {
        AccessibilityNodeInfo root = null;
        try {
            root = w.getRoot();
            CharSequence cs = root == null ? null : root.getPackageName();
            return cs == null ? null : cs.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private void pageChanged() {
        clearPage();
        scheduleScan();
    }

    private void scheduleScan() {
        if (!activated || scanScheduled) return;
        scanScheduled = true;
        main.postDelayed(scanRun, SCAN_DEBOUNCE_MS);
    }

    private void startScan() {
        if (!activated || !scanBusy.compareAndSet(false, true)) {
            if (activated) scheduleScan();
            return;
        }
        final long sid = sessionId;
        final int winId = targetWindowId;
        if (scanHandler == null) {
            scanThread = new HandlerThread("guide-scan");
            scanThread.start();
            scanHandler = new Handler(scanThread.getLooper());
        }
        scanHandler.post(new Runnable() {
            @Override public void run() {
                String reason = null;
                try {
                    reason = scanWindow(winId);
                } catch (Throwable ignored) {
                    reason = null;
                } finally {
                    scanBusy.set(false);
                }
                if (reason != null) {
                    final String r = reason;
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (activated && sessionId == sid) stopSession(r);
                        }
                    });
                }
            }
        });
    }

    /** Worker thread. Returns a stop reason, or null when the page is acceptable. */
    private String scanWindow(int winId) {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null) return null;
        for (AccessibilityWindowInfo w : windows) {
            if (w == null || w.getId() != winId) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) return null;
            Rect b = new Rect();
            w.getBoundsInScreen(b);
            if (b.width() <= 0 || b.height() <= 0) return null;
            GuidePolicy.Scan sc = GuidePolicy.scan(root, b, b.width(), b.height(), false, w.getTitle());
            return (sc.sensitive || sc.truncated || sc.timeout) ? "sensitive" : null;
        }
        return null;
    }

    // ---- plumbing ---------------------------------------------------------------------

    private void applyEventTypes(int types) {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            info.eventTypes = types;
            info.notificationTimeout = 100;
            setServiceInfo(info);
        } catch (Throwable ignored) { }
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (i != null && Intent.ACTION_SCREEN_OFF.equals(i.getAction())) stopSession("screen_off");
            }
        };
        try {
            registerReceiver(screenReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            screenReceiver = null;
        }
    }

    private void unregisterScreenReceiver() {
        BroadcastReceiver r = screenReceiver;
        screenReceiver = null;
        if (r == null) return;
        try { unregisterReceiver(r); } catch (Throwable ignored) { }
    }
}
