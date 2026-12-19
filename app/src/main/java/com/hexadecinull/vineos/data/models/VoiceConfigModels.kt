package com.hexadecinull.vineos.data.models

enum class ConversationMode(
    val wire: String,
    val label: String,
    val description: String,
) {
    FREE_TALK(
        wire = "free_talk",
        label = "自由对话（常开麦）",
        description = "进入语音模式后麦克风保持开启，可随时连续对话",
    ),
    PUSH_TO_TALK(
        wire = "push_to_talk",
        label = "按住说话（按住悬浮球开麦）",
        description = "进入语音模式后默认静音，按住悬浮球开麦，松开立即静音",
    );

    companion object {
        fun fromWire(raw: String?): ConversationMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: FREE_TALK
    }
}

enum class SpeechBroadcastMode(
    val code: Int,
    val label: String,
    val description: String,
) {
    OFF(0, "关闭播报", "仅文字/字幕显示，不自动朗读"),
    REPLIES_ONLY(1, "只朗读回复", "仅朗读 AI 的回复内容"),
    ACTIONS_AND_REPLIES(2, "播报操作和回复", "朗读 AI 的操作进展与回复内容");

    companion object {
        fun fromCode(code: Int): SpeechBroadcastMode =
            entries.firstOrNull { it.code == code } ?: OFF
    }
}

data class AgentOsConfigSnapshot(
    val version: Int = 1,
    val defaultConversationMode: ConversationMode = ConversationMode.FREE_TALK,
    val cloudRealtimeVoice: Boolean = false,
    val speechBroadcastMode: SpeechBroadcastMode = SpeechBroadcastMode.OFF,
    val englishUi: Boolean = false,
    val updatedAtMs: Long = 0L,
) {
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"version\": ").append(if (version > 0) version else 1).append(",\n")
        append("  \"defaultConversationMode\": \"").append(defaultConversationMode.wire).append("\",\n")
        append("  \"cloudRealtimeVoice\": ").append(cloudRealtimeVoice).append(",\n")
        append("  \"speechMode\": ").append(speechBroadcastMode.code).append(",\n")
        append("  \"englishUi\": ").append(englishUi).append(",\n")
        append("  \"updatedAtMs\": ").append(updatedAtMs.coerceAtLeast(0L)).append("\n")
        append("}\n")
    }

    companion object {
        private val STRING_FIELD = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"([^\"]*)\"")
        private val BOOL_FIELD = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false)")
        private val LONG_FIELD = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)")

        fun parseJson(raw: String?): AgentOsConfigSnapshot {
            if (raw.isNullOrBlank()) return AgentOsConfigSnapshot()
            var version = 1
            var mode = ConversationMode.FREE_TALK
            var cloudRealtime = false
            var speechCode = 0
            var englishUi = false
            var updatedAtMs = 0L

            STRING_FIELD.findAll(raw).forEach { m ->
                if (m.groupValues[1] == "defaultConversationMode") {
                    mode = ConversationMode.fromWire(m.groupValues[2])
                }
            }
            BOOL_FIELD.findAll(raw).forEach { m ->
                val value = m.groupValues[2] == "true"
                when (m.groupValues[1]) {
                    "cloudRealtimeVoice" -> cloudRealtime = value
                    "englishUi" -> englishUi = value
                }
            }
            LONG_FIELD.findAll(raw).forEach { m ->
                val value = m.groupValues[2].toLongOrNull() ?: return@forEach
                when (m.groupValues[1]) {
                    "version" -> version = value.toInt().coerceAtLeast(1)
                    "speechMode" -> speechCode = value.toInt().coerceIn(0, 2)
                    "updatedAtMs" -> updatedAtMs = value.coerceAtLeast(0L)
                }
            }
            return AgentOsConfigSnapshot(
                version = version,
                defaultConversationMode = mode,
                cloudRealtimeVoice = cloudRealtime,
                speechBroadcastMode = SpeechBroadcastMode.fromCode(speechCode),
                englishUi = englishUi,
                updatedAtMs = updatedAtMs,
            )
        }
    }
}
