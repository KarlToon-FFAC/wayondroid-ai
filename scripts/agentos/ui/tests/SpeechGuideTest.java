package ai.agentos.console;

import android.speech.tts.TextToSpeech;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

public final class SpeechGuideTest {
    public static void main(String[] args) {
        recognizesChineseLocales();
        ranksPreferredAndOfflineMandarinAheadOfRegionalAndNetwork();
        rejectsNotInstalledAndNonChineseVoices();
        System.out.println("SpeechGuideTest passed");
    }

    private static void recognizesChineseLocales() {
        check(SpeechGuide.isChineseLocale(Locale.SIMPLIFIED_CHINESE), "zh_CN");
        check(SpeechGuide.isChineseLocale(Locale.CHINESE), "zh");
        check(SpeechGuide.isChineseLocale(Locale.forLanguageTag("cmn-CN")), "cmn-CN");
        check(SpeechGuide.isChineseLocale(Locale.forLanguageTag("zh-Hans-CN")), "zh-Hans-CN");
        check(SpeechGuide.isChineseLocale(Locale.forLanguageTag("zh-Hans")), "zh-Hans");
        check(!SpeechGuide.isChineseLocale(Locale.US), "en_US should not match");
        check(!SpeechGuide.isChineseLocale(null), "null should not match");
    }

    private static void ranksPreferredAndOfflineMandarinAheadOfRegionalAndNetwork() {
        Set<String> empty = Collections.emptySet();
        int preferred = SpeechGuide.classifyVoiceTier(
                Locale.forLanguageTag("cmn-CN"), "cmn-cn-x-cce-local", false, empty);
        int localMulti = SpeechGuide.classifyVoiceTier(
                Locale.forLanguageTag("zh-Hans"), "cmn-cn-x-multi-r27", false, empty);
        int regional = SpeechGuide.classifyVoiceTier(
                Locale.TRADITIONAL_CHINESE, "cmn-tw-x-ctc-local", false, empty);
        int legacy = SpeechGuide.classifyVoiceTier(
                Locale.SIMPLIFIED_CHINESE, "zh-CN-legacySetLanguageVoice", false, empty);
        int network = SpeechGuide.classifyVoiceTier(
                Locale.forLanguageTag("cmn-CN"), "cmn-cn-x-cce-network", true, empty);

        check(preferred == 0, "preferred local voice should be tier 0, got " + preferred);
        check(localMulti == 1, "local multi voice should be tier 1, got " + localMulti);
        check(regional == 2, "regional offline voice should be tier 2, got " + regional);
        check(legacy == 2, "legacy offline voice should be tier 2, got " + legacy);
        check(network == 3, "network voice should be tier 3 fallback, got " + network);
    }

    private static void rejectsNotInstalledAndNonChineseVoices() {
        Set<String> notInstalled = Collections.singleton(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
        check(SpeechGuide.classifyVoiceTier(Locale.SIMPLIFIED_CHINESE, "cmn-cn-x-cce-local", false, notInstalled) == -1,
                "notInstalled voice must be rejected");
        check(SpeechGuide.classifyVoiceTier(Locale.US, "en-us-x-sfg-local", false, Collections.emptySet()) == -1,
                "English voice must be rejected");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
