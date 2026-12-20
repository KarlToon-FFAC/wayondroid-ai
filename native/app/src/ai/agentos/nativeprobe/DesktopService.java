package ai.agentos.nativeprobe;

import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Foreground service hosting the manually started floating orb (DesktopOverlay) and its chat.
 * Never started implicitly. The orb is visible only while Main is not visible, no Guide session
 * is active, the screen is on and unlocked, and Main's daemon has been released (single daemon).
 */
public final class DesktopService extends Service {
    static final String ACTION_START = "ai.agentos.nativeprobe.desktop.START";
    static final String ACTION_STOP = "ai.agentos.nativeprobe.desktop.STOP";
    static final String EXTRA_MIC = "mic";
    private static final String CHANNEL = "desktop_orb";
    private static final int NOTE_ID = 7301;
    private static final long ATTACH_RETRY_DELAY_MS = 250L;
    private static final int MAX_ATTACH_RETRIES = 2;

    private static volatile DesktopService current;

    // Cross-component state (written from any thread, evaluated on the main thread).
    private static volatile boolean mainVisible;
    private static volatile boolean mainBusy;
    private static volatile boolean guideActive;
    private static volatile boolean mainDaemonFree = true;
    private static volatile Runnable mainStopper;

    private final Handler main = new Handler(Looper.getMainLooper());
    private DesktopOverlay overlay;
    private DesktopChat chat;
    private boolean shown;
    private boolean destroyed;
    private boolean micTypeActive;
    private boolean stopRequested;
    private int attachRetries;
    private boolean attachRetryQueued;
    private AppOpsManager appOps;
    private AppOpsManager.OnOpChangedListener opListener;
    private BroadcastReceiver screenReceiver;

    private final Runnable evaluateRun = this::evaluate;
    private final Runnable attachRetryRun = () -> {
        attachRetryQueued = false;
        evaluate();
    };

    // ---- static control surface ----

    static DesktopService current() { return current; }
    static boolean isRunning() { return current != null; }
    static boolean canStart(Context c) { return Settings.canDrawOverlays(c); }

    static boolean start(Context c) { return start(c, false); }

    /** @param mic request the microphone foreground type (only honoured if RECORD_AUDIO is granted). */
    static boolean start(Context c, boolean mic) {
        if (!canStart(c)) return false;
        Intent i = new Intent(c, DesktopService.class).setAction(ACTION_START).putExtra(EXTRA_MIC, mic);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, DesktopService.class));
    }

    /** Main registers how to stop its daemon (called on the main thread). */
    static void setMainStopper(Runnable r) { mainStopper = r; }

    /** Main visibility / busy report. busy = Main has a task, dictation or call in progress. */
    static void mainState(boolean visible, boolean busy) {
        mainVisible = visible;
        mainBusy = busy;
        if (visible) mainDaemonFree = false; // Main may launch its daemon at any time
        poke();
    }

    /** Main finished (or failed) stopping its daemon for the orb. */
    static void mainRuntimeStopped(boolean ok) {
        DesktopService s = current;
        if (s != null) s.stopRequested = false;
        if (ok) mainDaemonFree = true;
        poke();
    }

    /** Main activity destroyed: its runtime is closed. */
    static void mainGone() {
        mainStopper = null;
        mainVisible = false;
        mainBusy = false;
        mainDaemonFree = true;
        poke();
    }

    /** From GuideService begin/stop. */
    static void guideChanged(boolean active) {
        guideActive = active;
        poke();
    }

    /** True while the orb's own chat has a task, dictation or call in progress. */
    static boolean chatBusy() {
        DesktopService s = current;
        DesktopChat c = s == null ? null : s.chat;
        return c != null && c.busy();
    }

    /** Explicit stop of the orb's chat (task and capture). Main's "stop all" calls this. */
    static void stopChat() {
        final DesktopService s = current;
        if (s == null) return;
        s.main.post(() -> {
            if (s.chat != null) {
                try { s.chat.stop(); } catch (RuntimeException ignored) { }
            }
        });
    }

    private static void poke() {
        DesktopService s = current;
        if (s != null) {
            s.main.removeCallbacks(s.evaluateRun);
            if (Looper.myLooper() == Looper.getMainLooper()) s.evaluate();
            else s.main.post(s.evaluateRun);
        }
    }

    // ---- lifecycle ----

    @Override public void onCreate() {
        super.onCreate();
        current = this;
        registerScreenReceiver();
        watchOverlayPermission();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action) || !canStart(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean wantMic = intent != null && intent.getBooleanExtra(EXTRA_MIC, false);
        if (!enterForeground(wantMic)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (overlay == null) overlay = new DesktopOverlay(this);
        } catch (Throwable t) {
            overlay = null;
            stopSelf();
            return START_NOT_STICKY;
        }
        evaluate();
        return START_NOT_STICKY;
    }

    private boolean enterForeground(boolean wantMic) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
            }
            int piFlags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent open = PendingIntent.getActivity(this, 0,
                    new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), piFlags);
            PendingIntent end = PendingIntent.getService(this, 1,
                    new Intent(this, DesktopService.class).setAction(ACTION_STOP), piFlags);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_native)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText("悬浮球运行中")
                    .setOngoing(true)
                    .setContentIntent(open)
                    .addAction(new Notification.Action.Builder(null, "关闭", end).build());
            Notification n = b.build();
            boolean micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (wantMic && micGranted) {
                try {
                    startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                    micTypeActive = true;
                    return true;
                } catch (RuntimeException micFail) {
                    micTypeActive = false; // fall through to text-only
                }
            }
            startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            micTypeActive = false;
            return true;
        } catch (RuntimeException e) {
            micTypeActive = false;
            return false;
        }
    }

    // ---- visibility policy (main thread) ----

    private boolean lockedOrOff() {
        PowerManager pm = getSystemService(PowerManager.class);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        return (pm != null && !pm.isInteractive()) || (km != null && km.isKeyguardLocked());
    }

    private void cancelAttachRetry(boolean resetCount) {
        if (attachRetryQueued) {
            main.removeCallbacks(attachRetryRun);
            attachRetryQueued = false;
        }
        if (resetCount) attachRetries = 0;
    }

    private void failAndStop(String message) {
        shown = false;
        if (overlay != null) {
            try { overlay.close(); } catch (Throwable ignored) { }
            overlay = null;
        }
        try {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) { }
        stopSelf();
    }

    private void evaluate() {
        if (destroyed || overlay == null) {
            cancelAttachRetry(true);
            return;
        }
        if (!canStart(this)) {
            boolean failingAttach = attachRetries > 0 || attachRetryQueued;
            cancelAttachRetry(true);
            if (failingAttach) failAndStop("悬浮窗权限未开启，悬浮球已停止");
            else stopSelf();
            return;
        }
        boolean locked = lockedOrOff();
        boolean blocked = mainVisible || guideActive || locked;
        if (blocked) {
            cancelAttachRetry(true);
            stopCapture(); // mic/call/recording ends at once; text tasks keep running
            if (shown) hideOverlay(false);
            return;
        }
        if (shown && overlay.isBallAttached()) {
            cancelAttachRetry(true);
            return;
        }
        shown = false;
        // Single daemon: Main must not own one while the orb is up, and must not be mid-task.
        if (mainBusy) {
            cancelAttachRetry(true);
            return;
        }
        if (!mainDaemonFree) {
            cancelAttachRetry(true);
            Runnable stopper = mainStopper;
            if (stopper == null) {
                mainDaemonFree = true;
            } else if (!stopRequested) {
                stopRequested = true;
                try { stopper.run(); } catch (RuntimeException e) { stopRequested = false; }
            }
            return; // wait for mainRuntimeStopped()
        }
        if (attachRetryQueued) return;
        try {
            overlay.show();
            if (overlay.isBallAttached()) {
                shown = true;
                cancelAttachRetry(true);
                return;
            }
        } catch (Throwable t) {
            // Handled below via bounded retry / final failure teardown.
        }
        shown = false;
        if (!canStart(this)) {
            cancelAttachRetry(true);
            failAndStop("悬浮窗权限未开启，悬浮球已停止");
            return;
        }
        if (attachRetries < MAX_ATTACH_RETRIES) {
            attachRetries++;
            attachRetryQueued = true;
            main.postDelayed(attachRetryRun, ATTACH_RETRY_DELAY_MS);
            return;
        }
        cancelAttachRetry(true);
        failAndStop("无法显示悬浮球，请检查悬浮窗权限后重试");
    }

    private void hideOverlay(boolean stopCapture) {
        shown = false;
        if (stopCapture) stopCapture();
        try { overlay.hide(); } catch (RuntimeException ignored) { }
    }

    private void stopCapture() {
        if (chat != null) {
            try { chat.stopVoiceOnly(); } catch (RuntimeException ignored) { }
        }
    }

    private void registerScreenReceiver() {
        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) stopCapture();
                evaluate();
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try {
            registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } catch (RuntimeException e) {
            screenReceiver = null;
        }
    }

    private void watchOverlayPermission() {
        try {
            appOps = getSystemService(AppOpsManager.class);
            opListener = (op, pkg) -> main.post(() -> {
                if (!destroyed && !canStart(DesktopService.this)) stopSelf();
            });
            appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, getPackageName(), opListener);
        } catch (RuntimeException e) {
            opListener = null; // evaluate() still re-checks canDrawOverlays on every state change
        }
    }

    // ---- API used by DesktopOverlay / DesktopChat ----

    /** Mic is usable only if the service really entered foreground with the microphone type. */
    boolean micEnabled() {
        return micTypeActive && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    DesktopOverlay overlay() { return overlay; }

    DesktopChat chat() {
        if (chat == null && !destroyed) chat = new DesktopChat(this);
        return chat;
    }

    void openApp() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    void hideOrb() {
        main.post(this::stopSelf);
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (current == this) current = null;
        cancelAttachRetry(true);
        main.removeCallbacksAndMessages(null);
        if (appOps != null && opListener != null) {
            try { appOps.stopWatchingMode(opListener); } catch (RuntimeException ignored) { }
        }
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) { }
            screenReceiver = null;
        }
        if (chat != null) { try { chat.close(); } catch (RuntimeException ignored) { } chat = null; }
        if (overlay != null) { try { overlay.close(); } catch (RuntimeException ignored) { } overlay = null; }
        shown = false;
        micTypeActive = false;
        stopRequested = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
