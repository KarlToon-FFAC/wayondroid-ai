package ai.agentos.nativeprobe;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import java.util.function.Consumer;

/**
 * Standalone continuous call for the regular chat screen (no accessibility). Main thread only.
 * Uses the supplied RuntimeHost (never closes it). Mic opens only after call_ready and only
 * after the user explicitly calls start(); stops on stop/close/terminal event/activity loss.
 */
final class MainVoiceCall {
    private static final long END_WAIT_MS = 5000;
    private enum State { IDLE, STARTING, CALLING, ENDING }
    private final Activity activity;
    private final RuntimeHost host;
    private final Consumer<String> onStatus;
    private final Runnable onDone;
    private final Handler main = new Handler(Looper.getMainLooper());
    private State state = State.IDLE;
    private int token;
    private GuideRecorder recorder;
    private GuidePlayer player;
    private Runnable endTimeout;

    MainVoiceCall(Activity activity, RuntimeHost host, Consumer<String> onStatus, Runnable onDone) {
        this.activity = activity; this.host = host; this.onStatus = onStatus; this.onDone = onDone;
    }

    boolean active() { return state != State.IDLE; }

    private boolean gone() { return activity.isFinishing() || activity.isDestroyed(); }

    private void status(String s) { onStatus.accept(s); }

    void start() {
        if (state != State.IDLE) return;                 // no duplicate sessions
        if (gone()) return;
        if (activity.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("没有麦克风权限，请先授权");
            return;
        }
        state = State.STARTING;
        token++;
        status("正在连接通话…");
        host.start("call_start", "");
    }

    /** User ends the call: audio stops now; done fires when the runtime confirms (or after a timeout). */
    void stop() {
        if (state == State.IDLE || state == State.ENDING) return;
        stopAudio();
        state = State.ENDING;
        host.start("call_stop", "");
        endTimeout = () -> { endTimeout = null; finish("通话已结束"); };
        main.postDelayed(endTimeout, END_WAIT_MS);
    }

    /** Activity/UI teardown: stop everything, leave the host open, no done callback. */
    void close() {
        boolean was = state != State.IDLE;
        stopAudio();
        cancelTimeout();
        state = State.IDLE;
        if (was) host.start("call_stop", "");
    }

    void event(String op, String st, String code, String text) {
        if (state == State.IDLE) return;
        if (gone()) { stop(); return; }
        if (st == null || op == null) return;
        if ("private".equals(st)) return;
        if (state == State.ENDING) {
            if (("call_start".equals(op) || "runtime".equals(op) || "stop".equals(op))
                    && ("ok".equals(st) || "done".equals(st) || "error".equals(st))) finish("通话已结束");
            return;
        }
        boolean terminal = ("call_start".equals(op) && !"info".equals(st))
                || (("runtime".equals(op) || "stop".equals(op)) && ("error".equals(st) || "ok".equals(st)));
        if (terminal) {
            stopAudio();
            boolean failed = "error".equals(st) || "busy".equals(st);
            finish(failed ? "通话失败：" + safe(code) : "通话已结束");
            return;
        }
        if (!"info".equals(st)) return;
        switch (op.equals("call_start") ? code : op) {
            case "call_ready": if (state == State.STARTING) startMic(); break;
            case "call_audio":
                if (state == State.CALLING && player != null && text != null) {
                    try { player.write(Base64.decode(text, Base64.DEFAULT)); } catch (IllegalArgumentException ignored) {}
                }
                break;
            case "call_user": if (text != null && !text.isEmpty()) status("你：" + text); break;
            case "call_assistant": if (text != null && !text.isEmpty()) status(text); break;
            default:
        }
    }

    private void startMic() {
        final int mine = token;
        if (activity.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("没有麦克风权限，请先授权");
            stop();
            return;
        }
        player = new GuidePlayer();
        GuideRecorder r = new GuideRecorder(true, new GuideRecorder.Sink() {
            @Override public void chunk(byte[] pcm) {
                if (mine != token || state != State.CALLING || gone()) return;
                host.start("call_audio", Base64.encodeToString(pcm, Base64.NO_WRAP));
            }
            @Override public void done(byte[] pcm, String reason) {
                if (mine != token || state != State.CALLING) return;
                status("麦克风中断，通话已结束");
                stop();
            }
        });
        recorder = r;
        state = State.CALLING;
        if (!r.start()) {
            recorder = null;
            status("麦克风无法打开，通话已结束");
            stop();
            return;
        }
        status("通话中，请说话");
    }

    private void stopAudio() {
        token++;
        GuideRecorder r = recorder; recorder = null;
        if (r != null) r.cancel();
        GuidePlayer p = player; player = null;
        if (p != null) p.stop();
    }

    private void cancelTimeout() {
        if (endTimeout != null) { main.removeCallbacks(endTimeout); endTimeout = null; }
    }

    private void finish(String message) {
        stopAudio();
        cancelTimeout();
        boolean was = state != State.IDLE;
        state = State.IDLE;
        if (!was) return;
        status(message);
        onDone.run();
    }

    private static String safe(String code) {
        return code != null && code.matches("[a-z0-9_]{1,86}") ? code : "unknown";
    }
}
