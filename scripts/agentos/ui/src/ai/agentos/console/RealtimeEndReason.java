package ai.agentos.console;

final class RealtimeEndReason {
    static String message(String code, boolean ready) {
        String reason;
        switch (code) {
            case "auth": reason = "请先在 AgentOS 中登录 ChatGPT"; break;
            case "account_changed": return "当前对话属于另一个 ChatGPT 账号，请切回原账号或新建对话。";
            case "busy": reason = "内嵌系统正在处理上一项请求"; break;
            case "daemon_restarted": reason = "内嵌语音服务已重启"; break;
            case "status_lost": reason = "内嵌语音服务连接已断开"; break;
            case "capture_heartbeat_lost": reason = "内嵌语音服务失去麦克风连接"; break;
            case "capture_io":
            case "media_input_failed": reason = "无法传送麦克风录音"; break;
            case "capture_limit": reason = "本次通话达到麦克风音频上限"; break;
            case "playback_io":
            case "media_output_failed": reason = "无法读取或播放云端语音"; break;
            case "playback_limit": reason = "本次通话达到云端音频上限"; break;
            case "media_codec": reason = "云端语音格式不受支持"; break;
            case "network_failed": reason = "ChatGPT 云端语音网络连接中断"; break;
            case "startup_timeout": reason = "连接 ChatGPT 云端语音超时"; break;
            case "remote_closed": reason = "ChatGPT 已结束本次云端语音"; break;
            case "remote_error": reason = "ChatGPT 云端语音服务发生错误"; break;
            case "app_server_exited": reason = "内嵌语音会话进程已退出"; break;
            case "setup_failed": reason = "内嵌语音服务无法启动本次通话"; break;
            default: reason = ready ? "ChatGPT 云端实时语音连接中断" : "无法连接 ChatGPT 云端实时语音";
        }
        return reason + "。可手动开始新通话。";
    }

    static final class StatusWatch {
        private static final long MISSING_STATUS_MS = 3_000;
        private long lastSeen = -1;

        boolean lost(long now, boolean current) {
            if (current) lastSeen = now;
            return lastSeen >= 0 && now - lastSeen >= MISSING_STATUS_MS;
        }
    }
}
