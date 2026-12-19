package com.hexadecinull.vineos.voice;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

/** Keeps Android's microphone entitlement only for an explicitly armed session.
 * The existing AAudio implementation opens input on guest capture demand. */
public final class MicrophoneSession extends Service {
    private static final String CHANNEL = "guest_voice";
    private static final int ID = 7423;
    private static final String END = "com.hexadecinull.vineos.voice.END";
    private static final long HANDOFF_GRACE_MS = 3500;
    private static volatile boolean running;
    private long lastActiveAt;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable watch = new Runnable() {
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (VoiceBridge.active(MicrophoneSession.this)) {
                lastActiveAt = now;
            } else if (now - lastActiveAt >= HANDOFF_GRACE_MS) {
                stopSelf();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    public static boolean isRunning() { return running; }

    public static void arm(Context ctx) {
        ctx.startForegroundService(new Intent(ctx, MicrophoneSession.class));
    }
    public static void end(Context ctx) {
        ctx.stopService(new Intent(ctx, MicrophoneSession.class));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !VoiceBridge.active(this) || END.equals(intent.getAction())
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "内嵌系统语音",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, ID,
                new Intent(this, MicrophoneSession.class).setAction(END),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Wayondroid · 后台麦克风")
                .setContentText("内嵌系统可在后台收音，点此关闭后台通道")
                .setContentIntent(stop).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "关闭通道", stop).build()).build();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(ID, notification);
            }
            running = true;
            lastActiveAt = SystemClock.elapsedRealtime();
            handler.removeCallbacks(watch);
            handler.post(watch);
        } catch (SecurityException | IllegalStateException ex) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(watch);
        running = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
