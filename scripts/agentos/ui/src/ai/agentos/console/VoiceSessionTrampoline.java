package ai.agentos.console;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

public final class VoiceSessionTrampoline extends Activity {
    static final String EXTRA_PTT = "voice_session_ptt";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::finishSilently;
    private final Runnable serviceChanged = () -> {
        if (this.attempted) finishSilently();
    };
    private boolean attempted;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        overridePendingTransition(0, 0);
        setContentView(new View(this));
        VoiceSessionService.addListener(serviceChanged);
        main.postDelayed(timeout, 3500);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || attempted || isFinishing()) return;
        if (VoiceSessionService.isRunning()) {
            finishSilently();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            attempted = true;
            Intent permissions = new Intent(this, VoiceSessionActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            permissions.putExtra(VoiceSessionActivity.EXTRA_START, true);
            if (getIntent().getBooleanExtra(EXTRA_PTT, false)) {
                permissions.putExtra(VoiceSessionActivity.EXTRA_PTT, true);
            }
            startActivity(permissions);
            finishSilently();
            return;
        }
        attempted = true;
        try {
            if (getIntent().getBooleanExtra(EXTRA_PTT, false)) VoiceSessionService.beginPushToTalk(this);
            else VoiceSessionService.begin(this);
        } catch (SecurityException | IllegalStateException error) {
            boolean english = getSharedPreferences("ConsoleActivity", MODE_PRIVATE).getBoolean("english", false);
            Toast.makeText(this, english
                    ? "Could not start voice session. Check AgentOS microphone permission."
                    : "无法启动语音会话，请检查 AgentOS 麦克风权限。", Toast.LENGTH_LONG).show();
            finishSilently();
        }
    }

    private void finishSilently() {
        if (isFinishing()) return;
        finishAndRemoveTask();
        overridePendingTransition(0, 0);
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(timeout);
        VoiceSessionService.removeListener(serviceChanged);
        super.onDestroy();
    }
}
