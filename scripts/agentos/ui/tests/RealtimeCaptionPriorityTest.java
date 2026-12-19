package ai.agentos.console;

/** Standalone JVM tests for cloud caption ordering. */
public final class RealtimeCaptionPriorityTest {
    public static void main(String[] args) {
        clearsImmediatelyAndRejectsQueuedOldGeneration();
        preservesUserAgainstLateAssistantDeltas();
        recognizesShortChinesePrefixes();
        recoversAfterFalseBarge();
        acceptsFreshReplyWhenUserFileWasOverwritten();
        newInterruptionCancelsPendingReply();
        System.out.println("PASS: six realtime caption priority scenarios");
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

    private static void expect(RealtimeCaptionPriority state, String text) {
        RealtimeCaptionPriority.Caption actual = state.visible();
        String value = actual == null ? null : actual.text;
        if (!java.util.Objects.equals(value, text)) {
            throw new AssertionError("Expected " + text + ", received " + value);
        }
    }
}
