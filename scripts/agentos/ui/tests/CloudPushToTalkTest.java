package ai.agentos.console;

/** Standalone checks for qualified cloud holds and service-start races. */
public final class CloudPushToTalkTest {
    public static void main(String[] args) {
        firstHoldRetainsOwnershipAfterModeEntry();
        releaseBeforeStartKeepsSessionButNotMicrophone();
        cancelAndShortTapNeverAcquireMicrophone();
        repeatedHoldsAndExplicitEndAreIndependent();
        System.out.println("PASS: four cloud push-to-talk gesture and startup scenarios");
    }

    private static void firstHoldRetainsOwnershipAfterModeEntry() {
        FloatingButtonTouchStateMachine touch = new FloatingButtonTouchStateMachine(15);
        touch.onDown(60, 60, 1_000, true, false, false);
        check(!touch.beginPttFromLongPress(), "an unqualified first press started capture");
        check(touch.onLongPressTimeout(), "first hold did not enter PTT");
        check(touch.beginPttFromLongPress(), "the original hold must activate capture");
        check(!touch.beginPttFromLongPress(), "the original hold was accepted twice");
        check(touch.onUp(1_700) == FloatingButtonTouchStateMachine.UpAction.PTT_RELEASE_FINISH,
                "first release must close capture without opening the menu");
    }

    private static void releaseBeforeStartKeepsSessionButNotMicrophone() {
        VoiceCaptureStarts starts = new VoiceCaptureStarts();
        starts.pressPtt();
        int pendingStart = starts.request(false);
        check(starts.hasPttPress(), "first press was lost across service start");
        starts.releasePtt();
        check(starts.accepts(pendingStart, false), "short first hold should leave cloud session connected");
        check(!starts.hasPttPress(), "a delayed service start must not reopen a released mic");
    }

    private static void cancelAndShortTapNeverAcquireMicrophone() {
        FloatingButtonTouchStateMachine touch = new FloatingButtonTouchStateMachine(15);
        touch.onDown(60, 60, 1_000, true, true, true);
        check(!touch.onPttPressTimeout(1_219), "short press opened mic");
        check(touch.onUp(1_219) == FloatingButtonTouchStateMachine.UpAction.TAP,
                "short press did not remain an ordinary tap");
        check(!touch.onPttPressTimeout(1_230), "released pressure passed a stale timer");

        touch.onDown(60, 60, 2_000, true, true, true);
        check(!touch.onPointerDown(), "multi-touch before qualification must have no mic to mute");
        check(!touch.onPttPressTimeout(2_250), "a second contact did not cancel pending capture");

        touch.onDown(60, 60, 3_000, true, true, true);
        check(touch.onPttPressTimeout(3_220), "valid hold did not qualify");
        check(touch.onCancel() == FloatingButtonTouchStateMachine.CancelAction.PTT_CANCEL,
                "cancellation did not stop active capture");
        check(!touch.onPttPressTimeout(3_260), "canceled capture restarted");
    }

    private static void repeatedHoldsAndExplicitEndAreIndependent() {
        VoiceCaptureStarts starts = new VoiceCaptureStarts();
        int session = starts.request(false);
        for (int i = 0; i < 2; i++) {
            starts.pressPtt();
            check(starts.hasPttPress(), "repeat press didn't open gesture gate");
            starts.releasePtt();
            check(!starts.hasPttPress() && starts.accepts(session, false),
                    "release must close just the microphone gate");
        }
        starts.pressPtt();
        starts.cancel();
        check(!starts.hasPttPress() && !starts.accepts(session, false),
                "explicit end must invalidate both gesture and service start");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
