package ai.agentos.console;

/** Standalone JVM tests for cloud caption ordering. */
public final class RealtimeCaptionPriorityTest {
    public static void main(String[] args) {
        keepsPendingReplyWhenFinalFollowsFirstAssistantDelta();
        ignoresLateFinalEvenIfTheMainThreadWasBusy();
        separatesRepeatedTurnsAndRetiresOlderReplies();
        handlesLegacyCumulativeRevisionsWithoutHidingNewSpeech();
        retainsQueuedReplyAfterAnInterruptedUserFinal();
        newUserSupersedesThePendingAnswer();
        clearsImmediatelyAndRejectsQueuedOldGeneration();
        preservesUserAgainstLateAssistantDeltas();
        recognizesShortChinesePrefixes();
        recoversAfterFalseBarge();
        acceptsFreshReplyWhenUserFileWasOverwritten();
        newInterruptionCancelsPendingReply();
        matchesPlaybackInEitherOrder();
        boundsPlaybackWaitAndRejectsStaleOnset();
        System.out.println("PASS: fourteen realtime caption priority scenarios");
    }

    private static void matchesPlaybackInEitherOrder() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("先看这里", 1), 0);
        state.offer(0, assistant("我来", 2), 700, true);
        state.offer(0, assistant("我来看一下", 2), 720, true);
        expect(state, "先看这里");
        state.playbackStarted(0, 760);
        expect(state, "我来看一下");
        state.offer(0, user("下一项", 3), 2200);
        state.playbackStarted(0, 2240);
        expect(state, null);
        state.offer(0, user("下一项。", 3), 2250);
        expect(state, null);
        state.offer(0, assistant("好的", 4), 2260);
        expect(state, "好的");
    }

    private static void boundsPlaybackWaitAndRejectsStaleOnset() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("问题", 1), 0);
        state.offer(0, assistant("只有字幕", 2), 700, true);
        state.offer(0, assistant("只有字幕。", 2), 920, true);
        state.advance(940);
        expect(state, "只有字幕。");
        state.interrupt(1, 950);
        state.offer(1, user("先停", 3), 960);
        state.playbackStarted(0, 980);
        expect(state, "先停");
    }

    private static void keepsPendingReplyWhenFinalFollowsFirstAssistantDelta() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("帮我打开", 7), 10);
        state.offer(0, assistant("好的", 8), 40);
        expect(state, "帮我打开");
        long handoff = state.nextUpdateAt();
        if (handoff <= 40 || handoff > 310) throw new AssertionError("Unexpected normal handoff time");
        state.offer(0, user("帮我打开应用宝。", 7), 80);
        state.offer(0, assistant("好的，我来打开。", 8), 90);
        state.offer(0, user("帮我打开应用宝！", 7), handoff - 1);
        expect(state, "帮我打开应用宝！");
        if (state.nextUpdateAt() != handoff) throw new AssertionError("Final postponed the reply");
        state.advance(handoff);
        expect(state, "好的，我来打开。");
        if (state.nextUpdateAt() != Long.MAX_VALUE) throw new AssertionError("Timer still active");
    }

    private static void ignoresLateFinalEvenIfTheMainThreadWasBusy() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("查一下", 9), 0);
        state.offer(0, assistant("今天晴。", 10), 20);
        // Handler has not delivered its timer yet, but the user grace period has elapsed.
        state.offer(0, user("今天的天气怎么样？", 9), 500);
        expect(state, "今天晴。");
        state.offer(0, user("这句识别结果又被修正了。", 9), 8000);
        expect(state, "今天晴。");
        state.offer(0, assistant("今天晴，气温二十度。", 10), 8010);
        expect(state, "今天晴，气温二十度。");
    }

    private static void separatesRepeatedTurnsAndRetiresOlderReplies() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("再试一次", 1), 0);
        state.offer(0, assistant("好的，我来试试", 9), 800);
        expect(state, "好的，我来试试"); // no extra delay after a natural pause
        state.offer(0, user("再试一次", 10), 900);
        state.offer(0, user("旧的结果", 1), 910);
        state.offer(0, assistant("不相似的旧终稿", 9), 950);
        state.advance(1300);
        expect(state, "再试一次");
        state.offer(0, assistant("好的，我来试试", 11), 1310);
        state.offer(0, assistant("上次的终稿", 9), 1320);
        expect(state, "好的，我来试试");
    }

    private static void handlesLegacyCumulativeRevisionsWithoutHidingNewSpeech() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("你好，帮我"), 0);
        state.offer(0, assistant("请讲"), 100);
        state.advance(300);
        state.offer(0, user("你好帮我查下天气。"), 350);
        expect(state, "请讲");
        state.offer(0, user("改成看电影"), 380);
        expect(state, "改成看电影");
        state.offer(0, assistant("要看哪一部？"), 800);
        state.offer(0, user("改成看电影"), 3000);
        expect(state, "改成看电影");
    }

    private static void retainsQueuedReplyAfterAnInterruptedUserFinal() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("上一句", 1), 0);
        state.interrupt(1, 30);
        state.offer(1, user("停一下", 2), 40);
        state.offer(1, assistant("好的", 3), 80);
        state.offer(1, user("停一下。", 2), 100);
        state.offer(1, assistant("上一句的迟到更新", 1), 130);
        expect(state, "停一下。");
        state.advance(40 + RealtimeCaptionPriority.USER_PRIORITY_MS);
        expect(state, "好的");
    }

    private static void newUserSupersedesThePendingAnswer() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, user("天气如何？", 1), 0);
        state.offer(0, assistant("天气晴", 2), 50);
        state.offer(0, user("换个问题", 3), 100);
        if (state.nextUpdateAt() != Long.MAX_VALUE) throw new AssertionError("Old reply still queued");
        state.offer(0, assistant("天气晴朗。", 2), 125);
        state.advance(500);
        expect(state, "换个问题");
        state.offer(0, assistant("好的", 4), 600);
        expect(state, "好的");
    }

    private static void clearsImmediatelyAndRejectsQueuedOldGeneration() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("Opening the settings page"), 10);
        state.interrupt(1, 20);
        expect(state, null);
        state.offer(0, assistant("A queued assistant line from before the interruption"), 21);
        expect(state, null);
        state.offer(1, user("Open Bluetooth instead"), 22);
        state.interrupt(1, 23);
        expect(state, "Open Bluetooth instead");
    }

    private static void preservesUserAgainstLateAssistantDeltas() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("Opening the settings page"), 0);
        state.interrupt(1, 100);
        state.offer(1, assistant("Opening the settings page and tapping Wi-Fi"), 110);
        expect(state, null);
        state.offer(1, user("Bluetooth"), 150);
        state.offer(1, assistant("Opening the settings page and tapping Wi-Fi now"), 160);
        state.offer(1, user("Open Bluetooth instead"), 200);
        state.offer(1, assistant("Bluetooth is in the connection menu"), 245);
        state.offer(1, assistant("Opening the settings page and tapping Wi-Fi now, as requested"), 260);
        state.advance(799);
        expect(state, "Open Bluetooth instead");
        state.advance(800);
        expect(state, "Bluetooth is in the connection menu");
        state.offer(1, assistant("Opening the settings page and tapping Wi-Fi now, as requested earlier"), 850);
        expect(state, "Bluetooth is in the connection menu");
    }

    private static void recognizesShortChinesePrefixes() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("我来打开"), 0);
        state.interrupt(1, 10);
        state.offer(1, user("改成打开蓝牙"), 20);
        state.offer(1, assistant("我来打开便签应用"), 30);
        state.advance(800);
        expect(state, "改成打开蓝牙");
        state.offer(1, assistant("好的，现在打开蓝牙"), 801);
        expect(state, "好的，现在打开蓝牙");
    }

    private static void recoversAfterFalseBarge() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("Opening the settings"), 0);
        state.interrupt(1, 10);
        state.offer(1, assistant("Opening the settings page now"), 30);
        long fallback = 10 + RealtimeCaptionPriority.NO_USER_FALLBACK_MS;
        state.advance(fallback - 1);
        expect(state, null);
        state.advance(fallback);
        expect(state, "Opening the settings page now");

        RealtimeCaptionPriority noInterimCaption = new RealtimeCaptionPriority();
        noInterimCaption.interrupt(1, 10);
        noInterimCaption.advance(fallback);
        expect(noInterimCaption, null);
        noInterimCaption.offer(1, assistant("A later assistant caption"), fallback + 1);
        expect(noInterimCaption, "A later assistant caption");
    }

    private static void acceptsFreshReplyWhenUserFileWasOverwritten() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.offer(0, assistant("The interrupted assistant reply"), 0);
        state.interrupt(1, 10);
        state.acknowledge(1, 30);
        state.offer(1, assistant("The interrupted assistant reply is still arriving"), 31);
        state.offer(1, assistant("A genuinely new assistant reply"), 34);
        state.advance(329);
        expect(state, null);
        state.advance(330);
        expect(state, "A genuinely new assistant reply");
    }

    private static void newInterruptionCancelsPendingReply() {
        RealtimeCaptionPriority state = new RealtimeCaptionPriority();
        state.interrupt(1, 10);
        state.offer(1, user("First request"), 30);
        state.offer(1, assistant("Answer for the first request"), 40);
        state.interrupt(2, 45);
        state.offer(1, assistant("This arrives after the newer interruption"), 46);
        state.offer(2, user("Second request"), 47);
        state.advance(630);
        expect(state, "Second request");
        state.offer(2, assistant("Answer for the second request"), 633);
        state.advance(646);
        expect(state, "Second request");
        state.advance(647);
        expect(state, "Answer for the second request");
    }

    private static RealtimeCaptionPriority.Caption user(String text) {
        return new RealtimeCaptionPriority.Caption(true, text);
    }

    private static RealtimeCaptionPriority.Caption assistant(String text) {
        return new RealtimeCaptionPriority.Caption(false, text);
    }

    private static RealtimeCaptionPriority.Caption user(String text, long utterance) {
        return new RealtimeCaptionPriority.Caption(true, text, utterance);
    }

    private static RealtimeCaptionPriority.Caption assistant(String text, long utterance) {
        return new RealtimeCaptionPriority.Caption(false, text, utterance);
    }

    private static void expect(RealtimeCaptionPriority state, String text) {
        RealtimeCaptionPriority.Caption actual = state.visible();
        String value = actual == null ? null : actual.text;
        if (!java.util.Objects.equals(value, text)) {
            throw new AssertionError("Expected " + text + ", received " + value);
        }
    }
}
