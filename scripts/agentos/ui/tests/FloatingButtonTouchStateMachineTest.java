package ai.agentos.console;

public final class FloatingButtonTouchStateMachineTest {
    public static void main(String[] args) {
        longPressEntersPttAndReleaseDoesNotTapOrUnmute();
        shortTapWhenIdleTriggersTap();
        dragWhenIdleCancelsLongPressAndSnaps();
        pttModeHoldUnmutesAndReleaseFinishesAndMutes();
        pttModeQuickTapCancelsAndOpensMenu();
        pttModeEarlyDragCancelsPttAndStartsDrag();
        pttModeLateJitterDoesNotAbortSpeaking();
        pttModeCancelPointerDownAndResetAlwaysMute();
        pttModeWhenTuckedOrMenuOpenDoesNotStartPtt();
        System.out.println("FloatingButtonTouchStateMachineTest passed");
    }

    private static void longPressEntersPttAndReleaseDoesNotTapOrUnmute() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(100f, 100f, 1000L, true, false, true)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "idle down should schedule long press");
        check(sm.onLongPressTimeout(), "long press timeout should enter PTT mode");
        check(!sm.onLongPressTimeout(), "long press should not fire twice");
        // Moving slightly after long press triggered should not drag
        check(sm.onMove(140f, 140f, 1400L) == FloatingButtonTouchStateMachine.MoveAction.NONE,
                "move after long press should be ignored");
        // Releasing after long press must NOT trigger tap or PTT_RELEASE
        check(sm.onUp(1500L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "up after long press should be consumed without tap");
        check(!sm.isPressed() && !sm.isPttHolding(), "state must be clean after release");
    }

    private static void shortTapWhenIdleTriggersTap() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(50f, 50f, 1000L, true, false, true)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS, "schedule long press");
        check(sm.onUp(1120L) == FloatingButtonTouchStateMachine.UpAction.TAP, "short tap should trigger TAP");
        check(!sm.onLongPressTimeout(), "late timeout after up must be ignored");
    }

    private static void dragWhenIdleCancelsLongPressAndSnaps() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(50f, 50f, 1000L, true, false, true);
        check(sm.onMove(55f, 55f, 1050L) == FloatingButtonTouchStateMachine.MoveAction.NONE, "below slop");
        check(sm.onMove(80f, 50f, 1100L) == FloatingButtonTouchStateMachine.MoveAction.START_DRAG, "above slop starts drag");
        check(!sm.onLongPressTimeout(), "long press must be cancelled by drag");
        check(sm.onMove(100f, 60f, 1150L) == FloatingButtonTouchStateMachine.MoveAction.DRAG, "continued drag");
        check(sm.onUp(1200L) == FloatingButtonTouchStateMachine.UpAction.SNAP_DRAG, "up after drag snaps");
    }

    private static void pttModeHoldUnmutesAndReleaseFinishesAndMutes() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(100f, 200f, 2000L, true, true, true)
                == FloatingButtonTouchStateMachine.DownAction.PTT_PRESS, "PTT mode down immediately opens mic");
        check(sm.isPttHolding(), "should be holding PTT");
        check(sm.onUp(2450L) == FloatingButtonTouchStateMachine.UpAction.PTT_RELEASE_FINISH,
                "release after speaking should finish utterance and mute");
        check(!sm.isPttHolding() && !sm.isPressed(), "must be muted/idle after release");
    }

    private static void pttModeQuickTapCancelsAndOpensMenu() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(100f, 200f, 2000L, true, true, true)
                == FloatingButtonTouchStateMachine.DownAction.PTT_PRESS, "down presses PTT");
        check(sm.onUp(2090L) == FloatingButtonTouchStateMachine.UpAction.PTT_CANCEL_AND_TAP,
                "quick tap in PTT mode should mute/discard and open menu");
    }

    private static void pttModeEarlyDragCancelsPttAndStartsDrag() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 2000L, true, true, true);
        check(sm.onMove(130f, 200f, 2080L) == FloatingButtonTouchStateMachine.MoveAction.CANCEL_PTT_AND_START_DRAG,
                "early drag past touchSlop cancels PTT and starts dragging");
        check(!sm.isPttHolding() && sm.isMoved(), "no longer holding PTT, now dragging");
        check(sm.onUp(2300L) == FloatingButtonTouchStateMachine.UpAction.SNAP_DRAG, "up snaps dragged ball");
    }

    private static void pttModeLateJitterDoesNotAbortSpeaking() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 2000L, true, true, true);
        check(sm.onMove(130f, 210f, 2300L) == FloatingButtonTouchStateMachine.MoveAction.NONE,
                "jitter after lock window must not abort PTT speaking");
        check(sm.isPttHolding(), "still holding PTT");
        check(sm.onUp(2800L) == FloatingButtonTouchStateMachine.UpAction.PTT_RELEASE_FINISH,
                "releasing after speaking finishes normally");
    }

    private static void pttModeCancelPointerDownAndResetAlwaysMute() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 3000L, true, true, true);
        check(sm.onCancel() == FloatingButtonTouchStateMachine.CancelAction.PTT_CANCEL,
                "ACTION_CANCEL must mute PTT");
        check(!sm.isPttHolding(), "cleared after cancel");

        sm.onDown(100f, 200f, 4000L, true, true, true);
        check(sm.onPointerDown(), "multi-touch pointer down must mute PTT");
        check(!sm.isPttHolding(), "cleared after pointer down");
        check(sm.onUp(4500L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "up after pointer cancel must not tap");

        sm.onDown(100f, 200f, 5000L, true, true, true);
        check(sm.reset(), "reset during PTT must signal mute");
        check(!sm.reset(), "second reset is no-op");
    }

    private static void pttModeWhenTuckedOrMenuOpenDoesNotStartPtt() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(10f, 200f, 6000L, false, true, false)
                == FloatingButtonTouchStateMachine.DownAction.NONE, "tucked/menu open must not press PTT");
        check(sm.onUp(6080L) == FloatingButtonTouchStateMachine.UpAction.TAP, "tap reveals tucked ball or closes menu");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
