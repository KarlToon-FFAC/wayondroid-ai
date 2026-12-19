package ai.agentos.console;

public final class AgentOsConfigTest {
    public static void main(String[] args) {
        defaultsWhenEmptyOrInvalid();
        roundTripSerialization();
        clampsSpeechModeAndUnknownModeFallsBackToFreeTalk();
        immutableSnapshotWithHelpersPreserveOtherFields();
        System.out.println("AgentOsConfigTest passed");
    }

    private static void defaultsWhenEmptyOrInvalid() {
        AgentOsConfig.Snapshot empty = AgentOsConfig.parseJson("");
        check(empty.defaultConversationMode == AgentOsConfig.ConversationMode.FREE_TALK, "default mode is free_talk");
        check(!empty.cloudRealtimeVoice, "default realtime is false");
        check(empty.speechMode == AgentOsConfig.SPEECH_OFF, "default speech mode is SPEECH_OFF");
        check(!empty.englishUi, "default englishUi is false");
        check(empty.updatedAtMs == 0L, "default updatedAtMs is 0");
    }

    private static void roundTripSerialization() {
        AgentOsConfig.Snapshot original = new AgentOsConfig.Snapshot(
                1, AgentOsConfig.ConversationMode.PUSH_TO_TALK, true,
                AgentOsConfig.SPEECH_ACTIONS_AND_REPLIES, true, 1766100000000L);
        String json = AgentOsConfig.toJson(original);
        AgentOsConfig.Snapshot parsed = AgentOsConfig.parseJson(json);
        check(original.equals(parsed), "round-trip snapshot equality");
        check(original.hashCode() == parsed.hashCode(), "round-trip hashCode equality");
        check(parsed.version == 1, "version");
        check(parsed.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK, "ptt mode");
        check(parsed.cloudRealtimeVoice, "cloudRealtimeVoice");
        check(parsed.speechMode == AgentOsConfig.SPEECH_ACTIONS_AND_REPLIES, "speechMode");
        check(parsed.englishUi, "englishUi");
        check(parsed.updatedAtMs == 1766100000000L, "updatedAtMs");
    }

    private static void clampsSpeechModeAndUnknownModeFallsBackToFreeTalk() {
        AgentOsConfig.Snapshot parsed = AgentOsConfig.parseJson(
                "{\"defaultConversationMode\":\"unknown_mode\",\"speechMode\":99,\"updatedAtMs\":-5}");
        check(parsed.defaultConversationMode == AgentOsConfig.ConversationMode.FREE_TALK, "unknown falls back to free_talk");
        check(parsed.speechMode == AgentOsConfig.SPEECH_ACTIONS_AND_REPLIES, "speechMode clamped to 2");
        check(parsed.updatedAtMs == 0L, "negative updatedAtMs clamped to 0");
        check(AgentOsConfig.clampSpeechMode(-3) == AgentOsConfig.SPEECH_OFF, "negative speechMode clamped to 0");
        check(AgentOsConfig.clampSpeechMode(1) == AgentOsConfig.SPEECH_REPLIES, "valid speechMode preserved");
    }

    private static void immutableSnapshotWithHelpersPreserveOtherFields() {
        AgentOsConfig.Snapshot base = AgentOsConfig.Snapshot.defaults();
        AgentOsConfig.Snapshot s1 = base.withDefaultConversationMode(AgentOsConfig.ConversationMode.PUSH_TO_TALK, 100L);
        check(s1.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK, "mode updated");
        check(!s1.cloudRealtimeVoice && s1.speechMode == 0 && !s1.englishUi, "other fields preserved on mode change");
        check(s1.updatedAtMs == 100L, "timestamp updated");

        AgentOsConfig.Snapshot s2 = s1.withCloudRealtimeVoice(true, 200L);
        check(s2.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK, "mode preserved");
        check(s2.cloudRealtimeVoice, "realtime enabled");

        AgentOsConfig.Snapshot s3 = s2.withSpeechMode(AgentOsConfig.SPEECH_REPLIES, 300L);
        check(s3.speechMode == AgentOsConfig.SPEECH_REPLIES, "speechMode updated");
        check(s3.cloudRealtimeVoice && s3.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK, "prior fields preserved");

        AgentOsConfig.Snapshot s4 = s3.withEnglishUi(true, 400L);
        check(s4.englishUi, "englishUi updated");
        check(s4.speechMode == AgentOsConfig.SPEECH_REPLIES, "speechMode preserved");
        check(s4.updatedAtMs == 400L, "timestamp updated");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
