package ai.agentos.console;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

public final class WakeBootReceiver extends BroadcastReceiver {
    private static final String BACKGROUND_ACTIVITY_PERMISSION =
            "android.permission.START_ACTIVITIES_FROM_BACKGROUND";

    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        WakeWordService.clearMarker(context);
        if (!WakeWordService.enabled(context) || !RealtimeAudio.enabled(context)) return;
        // Android 13's boot broadcast permits starting an FGS. A separate
        // platform grant allows the background service to use the microphone.
        boolean microphoneAtBoot = Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU
                && context.checkSelfPermission(BACKGROUND_ACTIVITY_PERMISSION) == PackageManager.PERMISSION_GRANTED;
        if (microphoneAtBoot && WakeWordService.available(context)) {
            try {
                context.startForegroundService(new Intent(context, VoiceSessionService.class)
                        .setAction(WakeWordService.ENABLE));
                return;
            } catch (IllegalStateException | SecurityException ignored) {
                // Leave the previous choice intact and offer an explicit resume.
            }
        }
        WakeWordService.showResumeNotification(context, "点击恢复本地唤醒");
    }
}
