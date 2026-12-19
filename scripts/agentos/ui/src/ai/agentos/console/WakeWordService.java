package ai.agentos.console;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/** Local wake detection hosted by the microphone foreground service. */
final class WakeWordService implements FloatingVoice.Listener {
    static final String ENABLE = "voice.wake_enable";
    static final String DISABLE = "voice.wake_disable";
    static final String PHRASE = "你好多多";
    private static final String PREFS = "agentos_wake_word";
    private static final String ENABLED = "enabled";
    private static final String CHANNEL = "agentos_wake_word";
    private static final int RESUME_NOTIFICATION = 83;
    private static final String MARKER = "wake.active";
    private static final long HEARTBEAT_MS = 1500;
    private static final Pattern SEPARATORS = Pattern.compile("[\\p{Z}\\s\\p{P}]+");
    private static int dictationCaptures;
    private final VoiceSessionService host;
    private final NotificationManager notifications;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable listen = this::startListening;
    private final Runnable heartbeat = this::publishHeartbeat;
    private boolean armed;
    private MandarinStream stream;

    WakeWordService(VoiceSessionService host) {
        this.host = host;
        notifications = host.getSystemService(NotificationManager.class);
        ensureChannel(notifications);
    }

    private static void ensureChannel(NotificationManager notifications) {
        NotificationChannel channel = new NotificationChannel(CHANNEL, "AgentOS 本地唤醒", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
    }

    static boolean enabled(Context context) {
        return preferences(context).getBoolean(ENABLED, false);
    }

    static void beginDictation() {
        dictationCaptures++;
        VoiceSessionService.pauseWakeForDictation();
    }

    static void endDictation() {
        if (dictationCaptures > 0 && --dictationCaptures == 0) {
            VoiceSessionService.resumeWakeAfterDictation();
        }
    }

    static boolean configure(Activity activity, boolean enable) {
        if (!enable) {
            preferences(activity).edit().putBoolean(ENABLED, false).apply();
            activity.getSystemService(NotificationManager.class).cancel(RESUME_NOTIFICATION);
            VoiceSessionService.disableWakeWord();
            return true;
        }
        if (!available(activity)) return false;
        boolean previous = enabled(activity);
        preferences(activity).edit().putBoolean(ENABLED, true).apply();
        try {
            activity.startForegroundService(new Intent(activity, VoiceSessionService.class).setAction(ENABLE));
            return true;
        } catch (RuntimeException failure) {
            preferences(activity).edit().putBoolean(ENABLED, previous).apply();
            return false;
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean available(Context context) {
        if (!RealtimeAudio.enabled(context)
                || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()
                && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    boolean isArmed() {
        return armed && enabled(host);
    }

    boolean arm() {
        armed = enabled(host) && available(host);
        return armed;
    }

    void resume() {
        main.removeCallbacks(listen);
        if (dictationCaptures == 0) main.postDelayed(listen, 160);
    }

    private void startListening() {
        if (!isArmed() || dictationCaptures != 0 || stream != null) return;
        if (!available(host)) {
            host.pauseWakeWordWithNotice("本地唤醒需要麦克风和通知权限");
            return;
        }
        if (RealtimeAudio.outputAudible()) {
            main.postDelayed(listen, 160);
            return;
        }
        stream = MandarinStream.forWakeWord(host, this);
        stream.start();
    }

    void pause() {
        main.removeCallbacks(listen);
        main.removeCallbacks(heartbeat);
        clearMarker(host);
        if (stream != null) {
            stream.close();
            stream = null;
        }
    }

    void disarm() {
        preferences(host).edit().putBoolean(ENABLED, false).apply();
        notifications.cancel(RESUME_NOTIFICATION);
        close();
    }

    void close() {
        armed = false;
        pause();
    }

    Notification waitingNotification() {
        PendingIntent settings = PendingIntent.getActivity(host, 91,
                new Intent(host, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return notification(host, "在本地监听「你好多多」", settings, true);
    }

    static void showResumeNotification(Context context, String detail) {
        if (!enabled(context)) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        ensureChannel(manager);
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent resume = available(context)
                ? PendingIntent.getForegroundService(context, 93,
                        new Intent(context, VoiceSessionService.class).setAction(ENABLE), flags)
                : PendingIntent.getActivity(context, 91,
                        new Intent(context, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
        try {
            manager.notify(RESUME_NOTIFICATION, notification(context, detail, resume, false));
        } catch (SecurityException ignored) {
            // Notification permission can change after the availability check.
        }
    }

    private static Notification notification(Context context, String detail, PendingIntent tap, boolean ongoing) {
        PendingIntent disable = PendingIntent.getService(context, 92,
                new Intent(context, VoiceSessionService.class).setAction(DISABLE),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("AgentOS 本地唤醒")
                .setContentText(detail)
                .setContentIntent(tap)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .addAction(new Notification.Action.Builder(null, "关闭唤醒", disable).build())
                .build();
    }

    static boolean matches(String result) {
        return PHRASE.equals(SEPARATORS.matcher(result).replaceAll(""));
    }

    @Override public void onListening() {
        notifications.cancel(RESUME_NOTIFICATION);
        publishHeartbeat();
    }

    @Override public void onTranscribing() { }

    @Override public void onResult(String text) {
        if (!isArmed()) return;
        if (!available(host)) {
            host.pauseWakeWordWithNotice("本地唤醒需要麦克风和通知权限");
            return;
        }
        if (!RealtimeAudio.outputAudible()) host.startWakeConversation();
    }

    @Override public void onFailure(int error) {
        if (!isArmed()) return;
        host.pauseWakeWordWithNotice("本地唤醒不可用。检查麦克风权限和普通话模型，点击重试");
    }

    static void clearMarker(Context context) {
        new File(context.getFilesDir(), MARKER).delete();
    }

    private void publishHeartbeat() {
        main.removeCallbacks(heartbeat);
        if (!isArmed() || stream == null) {
            clearMarker(host);
            return;
        }
        if (!available(host)) {
            host.pauseWakeWordWithNotice("本地唤醒需要麦克风和通知权限");
            return;
        }
        File marker = new File(host.getFilesDir(), MARKER);
        try {
            if (!marker.exists()) marker.createNewFile();
            marker.setLastModified(System.currentTimeMillis());
        } catch (IOException ignored) {
            // A failed write never leaves a fresh host capture entitlement.
        }
        main.postDelayed(heartbeat, HEARTBEAT_MS);
    }
}
