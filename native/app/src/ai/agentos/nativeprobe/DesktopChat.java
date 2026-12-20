package ai.agentos.nativeprobe;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standalone ordinary ChatGPT session controller for the desktop floating orb.
 * Uses a dedicated regular RuntimeHost (guide=false) so it never accesses screen/guide tools
 * and shares the persisted thread-id on disk with MainActivity. Main thread only (busy() is safe
 * to read from any thread). Releases the daemon via stop when idle and stays busy until stopped.
 */
final class DesktopChat {
    private static final int MAX_TEXT_BYTES = 8192;
    private static final int MAX_REPLY_CHARS = 65_536;
    private static final long DICTATE_TIMEOUT_MS = 25_000L;
    private static final long CALL_END_TIMEOUT_MS = 5_000L;
    private static final long STOP_TIMEOUT_MS = 10_000L;
    private static final Pattern TOKEN_USAGE =
            Pattern.compile("本轮\\s+(\\d+)\\s*·\\s*累计\\s+(\\d+)\\s*·\\s*上下文上限\\s+(\\d+)");

    private enum VoiceMode { IDLE, RECORDING, TRANSCRIBING, CALLING, HOLDING }
    private enum CallPhase { NONE, STARTING, ACTIVE, ENDING }

    private final DesktopService svc;
    private final RuntimeHost runtime;
    private final DesktopAudio audio = new DesktopAudio();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final StringBuilder assistantBuffer = new StringBuilder();

    private final Runnable dictateTimeout = this::onDictateTimeout;
    private final Runnable callEndTimeout = this::onCallEndTimeout;
    private final Runnable stopTimeout = this::onStopTimeout;

    private VoiceMode voiceMode = VoiceMode.IDLE;
    private CallPhase callPhase = CallPhase.NONE;
    private boolean callIsHold;
    private boolean chatActive;
    private boolean dictateInFlight;
    private boolean hostActive;
    private boolean stopping;
    private volatile boolean closed;
    private volatile boolean busyFlag;
    private boolean sawAssistantDelta;
    private int dictationToken;
    private int activeDictateToken;
    private int callToken;

    DesktopChat(DesktopService svc) {
        this.svc = svc;
        this.runtime = new RuntimeHost(svc, (op, st, code, text) ->
                main.post(() -> onEvent(op, st, code, text)), false);
    }

    boolean busy() {
        return busyFlag;
    }

    void send(String rawText) {
        if (closed) return;
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty() || text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
            subtitle("status", "请输入 1 至 8192 字节的文本");
            return;
        }
        if (stopping) {
            subtitle("status", "正在停止上一轮进程，请稍候");
            return;
        }
        if (voiceMode == VoiceMode.CALLING || voiceMode == VoiceMode.HOLDING) {
            subtitle("status", "通话进行中，请先结束通话");
            return;
        }
        if (voiceMode == VoiceMode.RECORDING || voiceMode == VoiceMode.TRANSCRIBING) {
            subtitle("status", "语音输入进行中，请先完成或取消");
            return;
        }
        if (dictateInFlight) {
            subtitle("status", "上一条语音仍在结束，请稍候");
            return;
        }
        if (chatActive) {
            subtitle("user", text);
            subtitle("status", "已追加指令…");
            runtime.start("steer", text);
            return;
        }
        startChatTurn(text);
    }

    void toggleDictation() {
        if (closed) return;
        if (voiceMode == VoiceMode.RECORDING) {
            subtitle("status", "正在结束录音…");
            audio.finishDictation();
            return;
        }
        if (voiceMode == VoiceMode.TRANSCRIBING) {
            cancelTranscribing("已取消语音转写");
            return;
        }
        if (stopping) {
            subtitle("status", "正在停止上一轮进程，请稍候");
            return;
        }
        if (voiceMode == VoiceMode.CALLING || voiceMode == VoiceMode.HOLDING || callPhase != CallPhase.NONE) {
            subtitle("status", "通话进行中，请先结束通话");
            return;
        }
        if (dictateInFlight) {
            subtitle("status", "上一条语音仍在结束，请稍候");
            return;
        }
        if (!canUseMic()) return;
        final int mine = ++dictationToken;
        activeDictateToken = 0;
        voiceMode = VoiceMode.RECORDING;
        syncBusy();
        setState("recording");
        subtitle("status", "正在录音 · 再点结束");
        audio.startDictation(
                svc,
                base64Pcm -> onDictationReady(mine, base64Pcm),
                errMsg -> onDictationError(mine, errMsg)
        );
    }

    void toggleCall() {
        if (closed) return;
        if (callPhase != CallPhase.NONE) {
            if (callPhase == CallPhase.ENDING) return;
            endCall("正在结束通话…");
            return;
        }
        startCall(false);
    }

    void hold(boolean pressed) {
        if (closed) return;
        if (pressed) {
            if (callPhase != CallPhase.NONE || stopping || chatActive
                    || voiceMode != VoiceMode.IDLE || dictateInFlight) {
                return;
            }
            startCall(true);
            return;
        }
        if (callIsHold && callPhase != CallPhase.NONE) {
            // Immediately release mic and prevent a late call_ready from opening it.
            stopCallAudio();
            if (callPhase != CallPhase.ENDING) {
                endCall("已松开，正在结束…");
            }
        }
    }

    void stop() {
        if (closed) return;
        main.removeCallbacks(dictateTimeout);
        main.removeCallbacks(callEndTimeout);
        dictationToken++;
        activeDictateToken = 0;
        callToken++;
        audio.stopAll();
        boolean needStop = hostActive || chatActive || dictateInFlight
                || callPhase != CallPhase.NONE || stopping;
        chatActive = false;
        sawAssistantDelta = false;
        assistantBuffer.setLength(0);
        voiceMode = VoiceMode.IDLE;
        callPhase = CallPhase.NONE;
        callIsHold = false;
        if (needStop) {
            if (!stopping) {
                requestStop("正在停止…", true);
            } else {
                syncBusy();
                setState("idle");
                subtitle("status", "正在停止…");
            }
        } else {
            syncBusy();
            setState("idle");
            subtitle("status", "已待命");
        }
    }

    /** Stops microphone use (recording and calls) immediately; independent text tasks continue. */
    void stopVoiceOnly() {
        if (closed) return;
        if (callPhase != CallPhase.NONE) {
            endCall("");
        }
        if (voiceMode == VoiceMode.RECORDING) {
            main.removeCallbacks(dictateTimeout);
            dictationToken++;
            activeDictateToken = 0;
            audio.cancelDictation();
            voiceMode = VoiceMode.IDLE;
            if (!chatActive && hostActive && !stopping && !dictateInFlight) {
                requestStop("", true);
                return;
            }
            syncBusy();
            setState(chatActive ? "working" : "idle");
        }
        audio.stopCall();
    }

    void close() {
        if (closed) return;
        closed = true;
        busyFlag = false;
        main.removeCallbacks(dictateTimeout);
        main.removeCallbacks(callEndTimeout);
        main.removeCallbacks(stopTimeout);
        dictationToken++;
        activeDictateToken = 0;
        callToken++;
        audio.stopAll();
        chatActive = false;
        dictateInFlight = false;
        hostActive = false;
        stopping = false;
        voiceMode = VoiceMode.IDLE;
        callPhase = CallPhase.NONE;
        callIsHold = false;
        assistantBuffer.setLength(0);
        runtime.close();
    }

    private void startChatTurn(String text) {
        assistantBuffer.setLength(0);
        sawAssistantDelta = false;
        chatActive = true;
        hostActive = true;
        syncBusy();
        setState("working");
        subtitle("user", text);
        subtitle("status", "正在思考…");
        runtime.start("chat", text);
    }

    private void startCall(boolean holdMode) {
        if (stopping) {
            subtitle("status", "正在停止上一轮进程，请稍候");
            return;
        }
        if (chatActive) {
            subtitle("status", "对话回复中，请稍候或先停止");
            return;
        }
        if (voiceMode != VoiceMode.IDLE || callPhase != CallPhase.NONE) {
            subtitle("status", "语音输入进行中，请先完成或取消");
            return;
        }
        if (dictateInFlight) {
            subtitle("status", "上一条语音仍在结束，请稍候");
            return;
        }
        if (!canUseMic()) return;
        callIsHold = holdMode;
        callPhase = CallPhase.STARTING;
        callToken++;
        voiceMode = holdMode ? VoiceMode.HOLDING : VoiceMode.CALLING;
        hostActive = true;
        syncBusy();
        setState(holdMode ? "holding" : "calling");
        subtitle("status", holdMode ? "正在连接按住说话…" : "正在连接通话…");
        runtime.start("call_start", "");
    }

    private void startCallMic() {
        if (closed || stopping || callPhase != CallPhase.STARTING) return;
        if (!canUseMic()) {
            endCall("没有麦克风权限，通话已结束");
            return;
        }
        final int mine = callToken;
        boolean started = audio.startCall(
                svc,
                pcm -> {
                    if (closed || stopping || mine != callToken || callPhase != CallPhase.ACTIVE) return;
                    runtime.start("call_audio", Base64.encodeToString(pcm, Base64.NO_WRAP));
                },
                () -> {
                    if (closed || mine != callToken || callPhase != CallPhase.ACTIVE) return;
                    endCall("麦克风中断，通话已结束");
                },
                err -> {
                    if (closed || mine != callToken || callPhase != CallPhase.STARTING) return;
                    endCall(err == null || err.isEmpty() ? "麦克风无法打开，通话已结束" : err);
                }
        );
        if (!started) return;
        callPhase = CallPhase.ACTIVE;
        syncBusy();
        subtitle("status", callIsHold ? "请说话，松开结束" : "通话中，请说话");
    }

    private void endCall(String statusMsg) {
        stopCallAudio();
        if (callPhase == CallPhase.NONE || callPhase == CallPhase.ENDING) return;
        callPhase = CallPhase.ENDING;
        syncBusy();
        if (statusMsg != null && !statusMsg.isEmpty()) subtitle("status", statusMsg);
        runtime.start("call_stop", "");
        main.removeCallbacks(callEndTimeout);
        main.postDelayed(callEndTimeout, CALL_END_TIMEOUT_MS);
    }

    private void onCallEndTimeout() {
        if (closed || callPhase != CallPhase.ENDING) return;
        finishCall("通话已结束", true, false);
    }

    private void finishCall(String statusMsg, boolean releaseIfIdle, boolean hostAutoStopping) {
        stopCallAudio();
        main.removeCallbacks(callEndTimeout);
        boolean was = callPhase != CallPhase.NONE;
        callPhase = CallPhase.NONE;
        callIsHold = false;
        if (voiceMode == VoiceMode.CALLING || voiceMode == VoiceMode.HOLDING) {
            voiceMode = VoiceMode.IDLE;
        }
        syncBusy();
        if (!was) return;
        if (!stopping && hostActive && !chatActive && !dictateInFlight) {
            if (hostAutoStopping) {
                requestStop(statusMsg, false);
                return;
            }
            if (releaseIfIdle) {
                requestStop(statusMsg, true);
                return;
            }
        }
        if (statusMsg != null && !statusMsg.isEmpty()) subtitle("status", statusMsg);
        if (!stopping && !chatActive && voiceMode == VoiceMode.IDLE) {
            setState("idle");
        }
    }

    private void stopCallAudio() {
        callToken++;
        audio.stopCall();
    }

    private void onDictationReady(int mine, String base64Pcm) {
        if (closed || mine != dictationToken || voiceMode != VoiceMode.RECORDING) return;
        if (stopping || callPhase != CallPhase.NONE || dictateInFlight) {
            voiceMode = VoiceMode.IDLE;
            dictationToken++;
            syncBusy();
            setState(chatActive ? "working" : "idle");
            subtitle("status", "已取消录音，未提交转写");
            return;
        }
        if (base64Pcm == null || base64Pcm.isEmpty() || base64Pcm.length() > RuntimeHost.MAX_DICTATE_CHARS) {
            voiceMode = VoiceMode.IDLE;
            dictationToken++;
            if (!chatActive && !stopping && hostActive && !dictateInFlight) {
                requestStop("录音数据无效，请重试", true);
                return;
            }
            syncBusy();
            setState(chatActive ? "working" : "idle");
            subtitle("status", "录音数据无效，请重试");
            return;
        }
        voiceMode = VoiceMode.TRANSCRIBING;
        activeDictateToken = mine;
        dictateInFlight = true;
        hostActive = true;
        syncBusy();
        setState("transcribing");
        subtitle("status", "正在云端转写…");
        main.removeCallbacks(dictateTimeout);
        main.postDelayed(dictateTimeout, DICTATE_TIMEOUT_MS);
        runtime.start("dictate", base64Pcm);
    }

    private void onDictationError(int mine, String errMsg) {
        if (closed || mine != dictationToken || voiceMode != VoiceMode.RECORDING) return;
        voiceMode = VoiceMode.IDLE;
        dictationToken++;
        String msg = (errMsg == null || errMsg.trim().isEmpty()) ? "录音失败，请重试" : errMsg.trim();
        if (!chatActive && !stopping && hostActive && !dictateInFlight) {
            requestStop(msg, true);
            return;
        }
        syncBusy();
        setState(chatActive ? "working" : "idle");
        subtitle("status", msg);
    }

    private void onDictateTimeout() {
        if (closed || voiceMode != VoiceMode.TRANSCRIBING || activeDictateToken == 0) return;
        cancelTranscribing("语音转写超时");
    }

    private void cancelTranscribing(String statusMsg) {
        main.removeCallbacks(dictateTimeout);
        dictationToken++;
        activeDictateToken = 0;
        voiceMode = VoiceMode.IDLE;
        if (!chatActive && hostActive && !stopping) {
            requestStop(statusMsg, true);
            return;
        }
        if (dictateInFlight) runtime.start("dictate_stop", "");
        syncBusy();
        setState(chatActive ? "working" : "idle");
        if (statusMsg != null && !statusMsg.isEmpty()) subtitle("status", statusMsg);
    }

    private void onEvent(String op, String st, String code, String text) {
        if (closed || op == null || st == null) return;
        if ("private".equals(st)) return;

        if ("runtime".equals(op)) {
            if ("info".equals(st) && "child_started".equals(code)) {
                hostActive = true;
                syncBusy();
                return;
            }
            if ("error".equals(st) || "busy".equals(st)) {
                handleRuntimeFailure(code);
            }
            return;
        }
        if ("stop".equals(op)) {
            handleStopEvent(st);
            return;
        }
        if ("dictate_stop".equals(op)) return;
        if ("dictate".equals(op)) {
            handleDictateEvent(st, code, text);
            return;
        }
        if (op.startsWith("call_")) {
            handleCallEvent(op, st, code, text);
            return;
        }
        if ("steer".equals(op)) {
            if ("error".equals(st) || "busy".equals(st)) {
                subtitle("status", formatSteerError(code));
            }
            return;
        }
        if ("chat".equals(op)) {
            handleChatEvent(st, code, text);
        }
    }

    private void handleRuntimeFailure(String code) {
        main.removeCallbacks(dictateTimeout);
        main.removeCallbacks(callEndTimeout);
        dictateInFlight = false;
        chatActive = false;
        sawAssistantDelta = false;
        if (callPhase != CallPhase.NONE) {
            stopCallAudio();
            callPhase = CallPhase.NONE;
            callIsHold = false;
        }
        if (voiceMode != VoiceMode.IDLE) {
            dictationToken++;
            activeDictateToken = 0;
            audio.cancelDictation();
            voiceMode = VoiceMode.IDLE;
        }
        // RuntimeHost invokes stopAll() immediately after emitting a runtime error.
        requestStop(formatRuntimeError(code), false);
    }

    private void handleStopEvent(String st) {
        main.removeCallbacks(stopTimeout);
        boolean wasStopping = stopping;
        stopping = false;
        hostActive = false;
        dictateInFlight = false;
        chatActive = false;
        sawAssistantDelta = false;
        if (callPhase != CallPhase.NONE) {
            stopCallAudio();
            main.removeCallbacks(callEndTimeout);
            callPhase = CallPhase.NONE;
            callIsHold = false;
        }
        if (voiceMode == VoiceMode.TRANSCRIBING) {
            main.removeCallbacks(dictateTimeout);
            dictationToken++;
            activeDictateToken = 0;
            voiceMode = VoiceMode.IDLE;
        } else if (voiceMode == VoiceMode.CALLING || voiceMode == VoiceMode.HOLDING) {
            voiceMode = VoiceMode.IDLE;
        }
        syncBusy();
        setState(voiceMode == VoiceMode.RECORDING ? "recording" : "idle");
        if (wasStopping && "error".equals(st)) {
            subtitle("status", "停止失败，请重试");
        }
    }

    private void handleChatEvent(String st, String code, String text) {
        if (!chatActive) return;
        if ("delta".equals(st)) {
            if (text == null || text.isEmpty()) return;
            sawAssistantDelta = true;
            int room = MAX_REPLY_CHARS - assistantBuffer.length();
            if (room > 0) assistantBuffer.append(text, 0, Math.min(room, text.length()));
            subtitle("assistant", assistantBuffer.toString());
            return;
        }
        if ("info".equals(st)) {
            if ("token_usage".equals(code)) {
                int pct = parseUsagePercent(text);
                if (pct >= 0) usage(pct);
            } else if ("turn_started".equals(code) && !sawAssistantDelta) {
                subtitle("status", "正在回复…");
            }
            return;
        }
        if (!"ok".equals(st) && !"done".equals(st) && !"error".equals(st) && !"busy".equals(st)) return;
        chatActive = false;
        boolean failed = "error".equals(st) || "busy".equals(st);
        String msg = null;
        if (failed) {
            msg = formatChatError(code);
        } else if (text != null && !text.isEmpty()) {
            assistantBuffer.setLength(0);
            int cap = Math.min(MAX_REPLY_CHARS, text.length());
            assistantBuffer.append(text, 0, cap);
            subtitle("assistant", assistantBuffer.toString());
        } else if (assistantBuffer.length() == 0) {
            msg = "已完成";
        }
        if (!stopping && voiceMode == VoiceMode.IDLE && !dictateInFlight && callPhase == CallPhase.NONE && hostActive) {
            requestStop(msg, !isHostAutoStoppingCode(code, failed));
        } else {
            syncBusy();
            if (msg != null) subtitle("status", msg);
            if (!stopping && voiceMode == VoiceMode.IDLE) setState("idle");
        }
    }

    private void handleDictateEvent(String st, String code, String text) {
        boolean terminal = "ok".equals(st) || "error".equals(st) || "busy".equals(st) || "done".equals(st);
        if (!terminal) return;
        dictateInFlight = false;
        boolean current = voiceMode == VoiceMode.TRANSCRIBING
                && activeDictateToken != 0
                && activeDictateToken == dictationToken;
        if (!current) {
            if (!stopping && !chatActive && voiceMode == VoiceMode.IDLE && callPhase == CallPhase.NONE && hostActive) {
                requestStop(null, !isHostAutoStoppingCode(code, "error".equals(st) || "busy".equals(st)));
            } else {
                syncBusy();
            }
            return;
        }
        main.removeCallbacks(dictateTimeout);
        activeDictateToken = 0;
        dictationToken++;
        voiceMode = VoiceMode.IDLE;
        if ("ok".equals(st) && "transcript_ready".equals(code)) {
            String transcript = text == null ? "" : text.trim();
            if (!transcript.isEmpty() && transcript.getBytes(StandardCharsets.UTF_8).length <= MAX_TEXT_BYTES) {
                if (chatActive) {
                    syncBusy();
                    setState("working");
                    subtitle("user", transcript);
                    subtitle("status", "已追加指令…");
                    runtime.start("steer", transcript);
                } else {
                    startChatTurn(transcript);
                }
                return;
            }
            code = "dictation_empty";
        }
        boolean failed = "error".equals(st) || "busy".equals(st) || "dictation_empty".equals(code);
        String msg = dictateErrorMessage(code);
        if (chatActive) {
            syncBusy();
            setState("working");
            subtitle("status", msg);
        } else if (!stopping && hostActive) {
            requestStop(msg, !isHostAutoStoppingCode(code, failed));
        } else {
            syncBusy();
            setState("idle");
            subtitle("status", msg);
        }
    }

    private void handleCallEvent(String op, String st, String code, String text) {
        if (callPhase == CallPhase.NONE) return;
        boolean terminalStatus = "ok".equals(st) || "done".equals(st) || "error".equals(st) || "busy".equals(st);
        if (callPhase == CallPhase.ENDING) {
            if ("call_start".equals(op) && terminalStatus) {
                boolean autoStop = isHostAutoStoppingCode(code, "error".equals(st) || "busy".equals(st));
                finishCall("通话已结束", !autoStop, autoStop);
            }
            return;
        }
        if ("call_start".equals(op) && !"info".equals(st)) {
            stopCallAudio();
            boolean failed = "error".equals(st) || "busy".equals(st);
            boolean autoStop = isHostAutoStoppingCode(code, failed);
            finishCall(failed ? formatCallError(code) : "通话已结束", !autoStop, autoStop);
            return;
        }
        if (!"info".equals(st)) return;
        switch ("call_start".equals(op) ? code : op) {
            case "call_ready":
                if (callPhase == CallPhase.STARTING) startCallMic();
                break;
            case "call_audio":
                if (callPhase == CallPhase.ACTIVE && text != null) audio.playCallAudio(text);
                break;
            case "call_user":
                if (text != null && !text.isEmpty()) subtitle("user", text);
                break;
            case "call_assistant":
                if (text != null && !text.isEmpty()) subtitle("assistant", text);
                break;
            default:
        }
    }

    private void requestStop(String statusMsg, boolean dispatch) {
        stopping = true;
        syncBusy();
        setState("idle");
        if (statusMsg != null && !statusMsg.isEmpty()) subtitle("status", statusMsg);
        main.removeCallbacks(stopTimeout);
        main.postDelayed(stopTimeout, STOP_TIMEOUT_MS);
        if (dispatch) runtime.start("stop", "");
    }

    private void onStopTimeout() {
        if (closed || !stopping) return;
        stopping = false;
        hostActive = false;
        dictateInFlight = false;
        chatActive = false;
        syncBusy();
        setState(voiceMode == VoiceMode.RECORDING ? "recording" : "idle");
        subtitle("status", "停止超时，请重试");
    }

    private boolean canUseMic() {
        if (!svc.micEnabled()) {
            subtitle("status", "未启用悬浮球麦克风，请在应用内授权后重开");
            return false;
        }
        if (!DesktopAudio.hasMicPermission(svc)) {
            subtitle("status", "没有麦克风权限，请先在应用内授权");
            return false;
        }
        return true;
    }

    private void syncBusy() {
        busyFlag = !closed && (chatActive || voiceMode != VoiceMode.IDLE || dictateInFlight
                || callPhase != CallPhase.NONE || hostActive || stopping);
    }

    private void setState(String mode) {
        DesktopOverlay o = svc.overlay();
        if (o != null && !closed) o.state(mode);
    }

    private void subtitle(String role, String text) {
        DesktopOverlay o = svc.overlay();
        if (o != null && !closed && text != null) o.subtitle(role, text);
    }

    private void usage(int percent) {
        DesktopOverlay o = svc.overlay();
        if (o != null && !closed) o.usage(percent);
    }

    static int parseUsagePercent(String text) {
        if (text == null || text.isEmpty()) return -1;
        Matcher m = TOKEN_USAGE.matcher(text);
        if (!m.find()) return -1;
        try {
            long first = Long.parseLong(m.group(1));
            long last = Long.parseLong(m.group(3));
            if (last <= 0L || first < 0L) return -1;
            int pct = (int) Math.round((first * 100.0) / last);
            return Math.max(0, Math.min(100, pct));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static boolean isHostAutoStoppingCode(String code, boolean failed) {
        return failed && ("runtime_io_failure".equals(code) || "runtime_setup_failed".equals(code));
    }

    private static String safe(String code) {
        return code != null && code.matches("[a-z0-9_]{1,86}") ? code : "unknown";
    }

    private static String formatRuntimeError(String code) {
        if ("invalid_installed_elf".equals(code)) return "运行组件异常，请重新安装";
        if ("empty_system_ca".equals(code)) return "系统证书读取失败";
        if (code != null && code.startsWith("exit_")) return "后台进程已退出，请重试";
        return "运行环境异常（" + safe(code) + "）";
    }

    private static String formatChatError(String code) {
        if ("login_required".equals(code) || "non_chatgpt_auth_rejected".equals(code)
                || "account_unavailable".equals(code)) {
            return "请先在应用内登录 ChatGPT 账户";
        }
        if ("terra_unavailable".equals(code) || "terra_standard_not_confirmed".equals(code)) {
            return "当前账户暂不支持 GPT-6.1 Terra 标准档";
        }
        if ("runtime_busy".equals(code)) return "后台正忙，请稍后重试";
        return "回复失败（" + safe(code) + "）";
    }

    private static String formatSteerError(String code) {
        if ("turn_inactive".equals(code)) return "当前回复已结束，未追加";
        if ("turn_controls_busy".equals(code)) return "追加过于频繁，请稍候";
        return "追加未发送（" + safe(code) + "）";
    }

    private static String formatCallError(String code) {
        if ("login_required".equals(code) || "non_chatgpt_auth_rejected".equals(code)
                || "account_unavailable".equals(code)) {
            return "通话未启动，请先登录 ChatGPT 账户";
        }
        if ("terra_unavailable".equals(code) || "terra_standard_not_confirmed".equals(code)) {
            return "通话未启动，当前账户暂不支持指定模型";
        }
        if ("runtime_busy".equals(code) || "dictate_active".equals(code)) {
            return "通话未启动，请等待当前任务完成";
        }
        if ("call_cancelled".equals(code)) return "通话已取消";
        return "通话失败（" + safe(code) + "）";
    }

    private static String dictateErrorMessage(String code) {
        if (code == null) return "语音转写失败，请重试";
        switch (code) {
            case "dictation_login_required":
                return "请先登录 ChatGPT 账户后再使用单次语音";
            case "dictation_unauthorized":
                return "账户授权已失效，请在应用内刷新或重登";
            case "dictation_empty":
                return "未识别到有效语音，请重试";
            case "dictation_rate_limited":
                return "请求过于频繁，请稍后重试";
            case "dictation_timeout":
                return "语音转写超时，请重试";
            case "dictate_busy":
                return "上一条语音仍在转写，请稍候";
            case "dictation_connect_failed":
            case "dictation_certificate_failed":
                return "连接转写服务失败，请检查网络";
            case "dictation_service_unavailable":
                return "转写服务暂时不可用，请稍后重试";
            case "dictation_audio_invalid":
            case "invalid_text":
            case "payload_too_large":
                return "录音格式无效，请重试";
            default:
                return "语音转写失败，请重试";
        }
    }
}
