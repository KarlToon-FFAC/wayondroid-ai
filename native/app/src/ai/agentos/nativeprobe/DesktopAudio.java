package ai.agentos.nativeprobe;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Base64;
import java.util.function.Consumer;

/**
 * Explicit-only audio helper for DesktopChat.
 * Uses ClipRecorder for one-shot dictation and GuideRecorder/GuidePlayer for continuous calls.
 * Never opens the microphone unless explicitly started with RECORD_AUDIO permission.
 * Token guards drop all callbacks from cancelled or finished sessions.
 */
final class DesktopAudio {
    private ClipRecorder clipRecorder;
    private GuideRecorder callRecorder;
    private GuidePlayer callPlayer;
    private int dictationToken;
    private int callToken;

    boolean isDictating() {
        return clipRecorder != null;
    }

    boolean isCalling() {
        return callRecorder != null || callPlayer != null;
    }

    static boolean hasMicPermission(Context context) {
        return context != null
                && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
    }

    /** Main thread. Starts one-shot dictation; returns false if unavailable or already active. */
    boolean startDictation(Context context, Consumer<String> onReady, Consumer<String> onError) {
        if (isDictating() || isCalling()) {
            onError.accept("语音通道占用中，请先结束当前语音");
            return false;
        }
        if (!hasMicPermission(context)) {
            onError.accept("没有麦克风权限，请先授权");
            return false;
        }
        final int mine = ++dictationToken;
        ClipRecorder recorder = new ClipRecorder(
                context,
                base64Pcm -> {
                    if (mine != dictationToken) return;
                    clipRecorder = null;
                    onReady.accept(base64Pcm);
                },
                err -> {
                    if (mine != dictationToken) return;
                    clipRecorder = null;
                    onError.accept(err);
                }
        );
        clipRecorder = recorder;
        recorder.start();
        return clipRecorder == recorder;
    }

    /** Main thread. Ends one-shot dictation capture so onReady/onError runs once. */
    void finishDictation() {
        ClipRecorder r = clipRecorder;
        if (r != null) r.finish();
    }

    /** Main thread. Immediately stops one-shot dictation and suppresses callbacks. */
    void cancelDictation() {
        dictationToken++;
        ClipRecorder r = clipRecorder;
        clipRecorder = null;
        if (r != null) r.cancel();
    }

    /** Main thread. Starts duplex call capture/playback; returns false if mic cannot open. */
    boolean startCall(Context context, Consumer<byte[]> onChunk, Runnable onMicLost, Consumer<String> onError) {
        if (isDictating() || isCalling()) {
            onError.accept("语音通道占用中，请先结束当前语音");
            return false;
        }
        if (!hasMicPermission(context)) {
            onError.accept("没有麦克风权限，请先授权");
            return false;
        }
        final int mine = ++callToken;
        GuidePlayer player = new GuidePlayer();
        GuideRecorder recorder = new GuideRecorder(true, new GuideRecorder.Sink() {
            @Override public void chunk(byte[] pcm) {
                if (mine != callToken || callRecorder == null || pcm == null || pcm.length == 0) return;
                onChunk.accept(pcm);
            }
            @Override public void done(byte[] pcm, String reason) {
                if (mine != callToken || callRecorder == null) return;
                stopCall();
                onMicLost.run();
            }
        });
        callPlayer = player;
        callRecorder = recorder;
        if (!recorder.start()) {
            stopCall();
            onError.accept("麦克风无法打开，通话已结束");
            return false;
        }
        return true;
    }

    /** Main thread. Writes base64 PCM16LE 24 kHz mono audio for active call playback. */
    void playCallAudio(String base64Pcm) {
        GuidePlayer p = callPlayer;
        if (p == null || base64Pcm == null || base64Pcm.isEmpty()) return;
        try {
            p.write(Base64.decode(base64Pcm, Base64.DEFAULT));
        } catch (IllegalArgumentException ignored) {}
    }

    /** Main thread. Immediately stops call mic and playback and suppresses callbacks. */
    void stopCall() {
        callToken++;
        GuideRecorder r = callRecorder;
        callRecorder = null;
        if (r != null) r.cancel();
        GuidePlayer p = callPlayer;
        callPlayer = null;
        if (p != null) p.stop();
    }

    /** Main thread. Stops both dictation and call audio immediately. */
    void stopAll() {
        cancelDictation();
        stopCall();
    }
}
