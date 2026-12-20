package ai.agentos.nativeprobe;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Base64;
import java.util.function.Consumer;

/**
 * One-shot explicit microphone clip: 24 kHz mono PCM16LE, local amplitude silence endpoint,
 * 30 s maximum. The mic is released before onReady (base64 of the PCM) is called.
 * Callbacks run on the main thread; nothing is called after cancel(). Never records unless start().
 */
final class ClipRecorder {
    private final Context context;
    private final Consumer<String> onReady, onError;
    private GuideRecorder recorder;
    private int token;

    ClipRecorder(Context context, Consumer<String> onReady, Consumer<String> onError) {
        this.context = context.getApplicationContext() == null ? context : context.getApplicationContext();
        this.onReady = onReady;
        this.onError = onError;
    }

    /** Main thread. Ignored if already recording. */
    void start() {
        if (recorder != null) return;
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError.accept("没有麦克风权限，请先授权，或直接输入文字");
            return;
        }
        final int mine = ++token;
        GuideRecorder r = new GuideRecorder(false, new GuideRecorder.Sink() {
            @Override public void chunk(byte[] pcm) {}
            @Override public void done(byte[] pcm, String reason) {
                if (mine != token || recorder == null) return;
                recorder = null;
                if ("nospeech".equals(reason) || pcm.length == 0) onError.accept("没有听到声音，请重试");
                else if ("error".equals(reason)) onError.accept("录音失败，请重试或直接输入文字");
                else onReady.accept(Base64.encodeToString(pcm, Base64.NO_WRAP));
            }
        });
        recorder = r;
        if (!r.start()) {
            recorder = null;
            onError.accept("麦克风无法打开，请直接输入文字");
        }
    }

    /** Ends capture now; onReady (or onError) follows once. */
    void finish() {
        GuideRecorder r = recorder;
        if (r != null) r.finish();
    }

    /** Releases the mic immediately; no callback. */
    void cancel() {
        token++;
        GuideRecorder r = recorder;
        recorder = null;
        if (r != null) r.cancel();
    }
}
