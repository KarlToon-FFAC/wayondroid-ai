package ai.agentos.console;

public final class AgentOsConfigTest {
    public static void main(String[] args) {
        defaultsWhenEmptyOrInvalid();
        roundTripSerialization();
        clampsSpeechModeAndUnknownModeFallsBackToFreeTalk();
        System.out.println("AgentOsConfigTest passed");
    }

    private static void defaultsWhenEmptyOrInvalid() {
        AgentOsConfig.Snapshot empty = AgentOsConfig.parseJson("");
        check(empty.defaultConversationMode == AgentOsConfig.ConversationMode.FREE_TALK, "default mode is free_talk");
        check(!empty.cloudRealtimeVoice, "default realtime is false");
        check(empty.speechMode == 0, "default speech mode is 0");
        check(!empty.englishUi, "default englishUi is false");
        check(empty.updatedAtMs == 0L, "default updatedAtMs is 0");
    }

    private static void roundTripSerialization() {
        AgentOsConfig.Snapshot original = new AgentOsConfig.Snapshot(
                1, AgentOsConfig.ConversationMode.PUSH_TO_TALK, true, 2, true, 1766100000000L);
        String json = AgentOsConfig.toJson(original);
        AgentOsConfig.Snapshot parsed = AgentOsConfig.parseJson(json);
        check(parsed.version == 1, "version");
        check(parsed.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK, "ptt mode");
        check(parsed.cloudRealtimeVoice, "cloudRealtimeVoice");
        check(parsed.speechMode == 2, "speechMode");
        check(parsed.englishUi, "englishUi");
        check(parsed.updatedAtMs == 1766100000000L, "updatedAtMs");
    }

    private static void clampsSpeechModeAndUnknownModeFallsBackToFreeTalk() {
        AgentOsConfig.Snapshot parsed = AgentOsConfig.parseJson(
                "{\"defaultConversationMode\":\"unknown_mode\",\"speechMode\":99,\"updatedAtMs\":-5}");
        check(parsed.defaultConversationMode == AgentOsConfig.ConversationMode.FREE_TALK, "unknown falls back to free_talk");
        check(parsed.speechMode == 2, "speechMode clamped to 2");
        check(parsed.updatedAtMs == 0L, "negative updatedAtMs clamped to 0");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
