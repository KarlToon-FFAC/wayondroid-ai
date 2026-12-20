package ai.agentos.nativeprobe;

import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

/**
 * Guide-only conversation: overlay questions to a dedicated guide runtime, plus two mutually
 * exclusive explicit voice modes: one-shot cloud dictation and a continuous realtime call.
 * No microphone is opened without an explicit tap; no fallback between modes.
 */
final class GuideConversation {
    private static final int MAX_TEXT = 2000;
    private static final long CALL_END_WAIT_MS = 5000;
    private final GuideService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private RuntimeHost host;
    private int generation;      // identity of the current runtime session
    private boolean busy;        // a guide turn is executing
    private boolean closed;
    private final StringBuilder stream = new StringBuilder();

    private String mode = "idle"; // idle, recording, transcribing, calling
    private boolean dictatePending, callEnding;
    private int voiceToken;
    private GuideRecorder recorder;      // call streaming only
    private ClipRecorder clip;           // one-shot dictation
    private GuidePlayer player;
    private Runnable callEndTimeout;

    GuideConversation(GuideService service) { this.service = service; }

    private void status(String text) {
        GuideOverlay overlay = service.overlay();
        if (overlay != null) overlay.status(text);
    }

    private void setMode(String m) {
        mode = m;
        GuideOverlay overlay = service.overlay();
        if (overlay != null) overlay.voiceState(m);
    }

    private boolean valid() { return !closed && service.active(); }

    private RuntimeHost host() {
        if (host == null) {
            final int gen = ++generation;
            host = new RuntimeHost(service, (op, state, code, body) ->
                    main.post(() -> event(gen, op, state, code, body)), true);
        }
        return host;
    }

    // ---------------------------------------------------------------- text

    void ask(String userText) {
        if (!valid() || userText == null) return;
        String text = userText.trim();
        if (text.isEmpty()) return;
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        if ("calling".equals(mode) || callEnding) { status("通话中，请先结束通话"); return; }
        if (!"idle".equals(mode)) { status("语音输入进行中"); return; }
        if (busy) { status("上一个问题还在回答，请稍候"); return; }
        submit(text);
    }

    private void submit(String text) {
        RuntimeHost h = host();
        if (busy) { h.start("steer", text); status("已追加到当前任务"); return; }
        busy = true;
        stream.setLength(0);
        status("正在思考…");
        h.start("guide", text);
    }

    private void event(int gen, String op, String state, String code, String text) {
        if (gen != generation || !valid() || host == null) return;
        if ("private".equals(state)) return;
        switch (op) {
            case "guide": guideEvent(state, code, text); break;
            case "steer": if ("error".equals(state)) status("追加失败：" + safe(code)); break;
            case "dictate": dictateEvent(state, code, text); break;
            case "call_start": case "call_ready": case "call_audio": case "call_user": case "call_assistant":
                callEvent(op, state, code, text); break;
            case "interrupt":
                if ("error".equals(state) || "ok".equals(state) || "done".equals(state)) busy = false;
                break;
            case "stop": teardownHost(); break;
            default:
                if ("error".equals(state)) {
                    boolean was = busy || dictatePending || !"idle".equals(mode);
                    resetAfterFailure();
                    if (was || "runtime".equals(op)) status("运行环境异常：" + safe(code));
                }
        }
    }

    private void guideEvent(String state, String code, String text) {
        if ("delta".equals(state)) {
            if (!busy || text == null) return;
            stream.append(text);
            status(stream.toString());
        } else if ("info".equals(state)) {
            if ("turn_started".equals(code)) status("正在思考…");
        } else if ("ok".equals(state) || "done".equals(state)) {
            busy = false;
            String result = text != null && !text.isEmpty() ? text : stream.toString();
            status(result.isEmpty() ? "（没有回答）" : result);
            stream.setLength(0);
        } else if ("error".equals(state) || "busy".equals(state)) {
            busy = false;
            stream.setLength(0);
            status("回答失败：" + safe(code));
        }
    }

    private static String safe(String code) {
        return code != null && code.matches("[a-z0-9_]{1,86}") ? code : "unknown";
    }

    /** Runtime died or reported a generic failure: stop all audio, keep guidance. */
    private void resetAfterFailure() {
        stopAudio();
        busy = false; dictatePending = false; callEnding = false;
        stream.setLength(0);
        if (!"idle".equals(mode)) setMode("idle");
    }

    private void teardownHost() {
        generation++;
        stopAudio();
        busy = false; dictatePending = false; callEnding = false;
        if (callEndTimeout != null) { main.removeCallbacks(callEndTimeout); callEndTimeout = null; }
        stream.setLength(0);
        if (!"idle".equals(mode)) setMode("idle");
        RuntimeHost h = host;
        host = null;
        if (h != null) h.close();
    }

    // ---------------------------------------------------------- audio utils

    private boolean micAllowed() {
        if (service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("没有麦克风权限，请在设置中授权，或直接输入文字");
            return false;
        }
        return true;
    }

    /** Immediately releases mic and playback. */
    private void stopAudio() {
        voiceToken++;
        GuideRecorder r = recorder; recorder = null;
        if (r != null) r.cancel();
        ClipRecorder c = clip; clip = null;
        if (c != null) c.cancel();
        GuidePlayer p = player; player = null;
        if (p != null) p.stop();
    }

    // ------------------------------------------------------------ dictation

    void toggleDictation() {
        if (!valid()) return;
        switch (mode) {
            case "recording": {
                ClipRecorder c = clip;
                if (c != null) { status("正在转写…"); c.finish(); }
                return;
            }
            case "transcribing":
                voiceToken++;               // ignore the late transcript
                if (host != null) host.start("dictate_stop", ""); // cancel HTTPS now; dictatePending drains on reply
                setMode("idle");
                status("已取消转写");
                return;
            case "calling":
                status("通话中，请先结束通话");
                return;
            default:
        }
        if (callEnding) { status("通话正在结束，请稍候"); return; }
        if (dictatePending) { status("上一段还在转写，请稍候"); return; }
        if (busy) { status("任务执行中，不会收音；完成后再点单次语音"); return; }
        if (!micAllowed()) return;
        final int token = ++voiceToken;
        ClipRecorder c = new ClipRecorder(service,
                b64 -> dictationReady(token, b64),
                msg -> dictationFailed(token, msg));
        clip = c;
        setMode("recording");
        status("正在听…说完自动结束，再点一次提前结束");
        c.start();
    }

    private void dictationFailed(int token, String msg) {
        if (token != voiceToken || !valid() || !"recording".equals(mode)) return;
        clip = null;
        setMode("idle");
        status(msg);
    }

    private void dictationReady(int token, String b64) {
        if (token != voiceToken || !valid() || !"recording".equals(mode)) return;
        clip = null; // mic already released
        setMode("transcribing");
        status("正在转写…");
        dictatePending = true;
        host().start("dictate", b64);
    }

    private void dictateEvent(String state, String code, String text) {
        if ("info".equals(state)) return;
        dictatePending = false;
        boolean wanted = "transcribing".equals(mode);
        if (wanted) setMode("idle");
        if (!wanted) return;                 // cancelled meanwhile
        if (("ok".equals(state) || "done".equals(state)) && "transcript_ready".equals(code)
                && text != null && !text.trim().isEmpty()) {
            String t = text.trim();
            if (t.length() > MAX_TEXT) t = t.substring(0, MAX_TEXT);
            submit(t);
        } else if ("ok".equals(state) || "done".equals(state)) {
            status("没有识别到内容，请重试");
        } else {
            status("转写失败：" + safe(code));
        }
    }

    // ----------------------------------------------------------------- call

    void toggleCall() {
        if (!valid()) return;
        switch (mode) {
            case "calling": endCall(); return;
            case "recording": case "transcribing": status("请先完成单次语音"); return;
            default:
        }
        if (callEnding) { status("通话正在结束，请稍候"); return; }
        if (dictatePending) { status("上一段还在转写，请稍候"); return; }
        if (busy) { status("任务执行中，请等任务完成再开始通话"); return; }
        if (!micAllowed()) return;
        setMode("calling");
        status("正在连接通话…");
        stream.setLength(0);
        host().start("call_start", "");
    }

    private void callEvent(String op, String state, String code, String text) {
        if (callEnding) {
            if ("call_start".equals(op) && ("ok".equals(state) || "error".equals(state) || "done".equals(state))) finishCallEnd();
            return;
        }
        if (!"calling".equals(mode)) return;
        if ("call_start".equals(op) && ("ok".equals(state) || "done".equals(state))) {
            stopAudio(); setMode("idle"); status("通话已结束"); return;
        }
        if ("error".equals(state)) {
            stopAudio(); setMode("idle"); status("通话失败：" + safe(code)); return;
        }
        if (!"info".equals(state)) return;
        switch (code) {
            case "call_ready": startCallMic(); break;
            case "call_audio":
                if (player != null && text != null) {
                    try { player.write(Base64.decode(text, Base64.DEFAULT)); } catch (IllegalArgumentException ignored) {}
                }
                break;
            case "call_user": if (text != null && !text.isEmpty()) status("你：" + text); break;
            case "call_assistant": if (text != null && !text.isEmpty()) status(text); break;
            default:
        }
    }

    private void startCallMic() {
        if (recorder != null) return;
        if (!micAllowed()) { endCall(); return; }
        final int token = ++voiceToken;
        player = new GuidePlayer();
        GuideRecorder r = new GuideRecorder(true, new GuideRecorder.Sink() {
            @Override public void chunk(byte[] pcm) {
                if (token != voiceToken || !valid() || !"calling".equals(mode) || host == null) return;
                host.start("call_audio", Base64.encodeToString(pcm, Base64.NO_WRAP));
            }
            @Override public void done(byte[] pcm, String reason) {
                if (token != voiceToken || !valid() || !"calling".equals(mode)) return;
                stopAudio(); setMode("idle"); status("麦克风中断，通话已结束");
                if (host != null) host.start("call_stop", "");
            }
        });
        recorder = r;
        if (!r.start()) {
            recorder = null;
            endCall();
            status("麦克风无法打开，通话已结束");
            return;
        }
        status("通话中，请说话");
    }

    private void endCall() {
        stopAudio();
        if (host != null) {
            host.start("call_stop", "");
            callEnding = true;
            callEndTimeout = () -> { callEndTimeout = null; if (callEnding) teardownHost(); };
            main.postDelayed(callEndTimeout, CALL_END_WAIT_MS);
        }
        setMode("idle");
        status("通话已结束");
    }

    private void finishCallEnd() {
        callEnding = false;
        if (callEndTimeout != null) { main.removeCallbacks(callEndTimeout); callEndTimeout = null; }
    }

    /** Legacy hold-to-talk entry: intentionally does nothing. */
    void listen(boolean pressed) {}

    /** Stops mic and playback immediately; guidance and any running answer continue. */
    void endVoice() {
        if (!valid() && !closed) return;
        boolean calling = "calling".equals(mode);
        if ("transcribing".equals(mode) && host != null) host.start("dictate_stop", "");
        stopAudio();
        if (calling) {
            if (host != null) {
                host.start("call_stop", "");
                callEnding = true;
                callEndTimeout = () -> { callEndTimeout = null; if (callEnding) teardownHost(); };
                main.postDelayed(callEndTimeout, CALL_END_WAIT_MS);
            }
        }
        if (!"idle".equals(mode)) setMode("idle");
    }

    void close() {
        closed = true;
        teardownHost();
    }
}
