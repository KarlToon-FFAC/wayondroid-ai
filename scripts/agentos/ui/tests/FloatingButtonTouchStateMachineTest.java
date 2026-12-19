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
        longPressToleratesRealDeviceMicroJitterAndAllowsDeliberateDrag();
        tuckedOrbAllowsLongPressToEnterPttAndQuickTapToReveal();
        cancelPttHoldDoesNotInterruptArmedLongPress();
        voiceLaunchPolicyCoversPttDirectSwitchAndPermissionFallbacks();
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
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_PTT_PRESS, "PTT mode down arms qualification");
        check(!sm.isPttHolding() && !sm.onPttPressTimeout(2219L), "press too short to open mic");
        check(sm.onPttPressTimeout(2220L) && sm.isPttHolding(), "qualified hold should open PTT");
        check(sm.onUp(2450L) == FloatingButtonTouchStateMachine.UpAction.PTT_RELEASE_FINISH,
                "release after speaking should finish utterance and mute");
        check(!sm.isPttHolding() && !sm.isPressed(), "must be muted/idle after release");
    }

    private static void pttModeQuickTapCancelsAndOpensMenu() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(100f, 200f, 2000L, true, true, true)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_PTT_PRESS, "down arms PTT");
        check(sm.onUp(2090L) == FloatingButtonTouchStateMachine.UpAction.TAP,
                "quick tap in PTT mode should open menu without starting mic");
        check(!sm.onPttPressTimeout(2220L), "late timer after tap cannot open mic");
    }

    private static void pttModeEarlyDragCancelsPttAndStartsDrag() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 2000L, true, true, true);
        check(sm.onMove(130f, 200f, 2080L) == FloatingButtonTouchStateMachine.MoveAction.START_DRAG,
                "early drag past touchSlop starts dragging without opening mic");
        check(!sm.onPttPressTimeout(2220L), "delayed timer after drag cannot open mic");
        check(!sm.isPttHolding() && sm.isMoved(), "no longer holding PTT, now dragging");
        check(sm.onUp(2300L) == FloatingButtonTouchStateMachine.UpAction.SNAP_DRAG, "up snaps dragged ball");
    }

    private static void pttModeLateJitterDoesNotAbortSpeaking() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 2000L, true, true, true);
        check(sm.onPttPressTimeout(2220L), "held press must qualify before testing jitter");
        check(sm.onMove(130f, 210f, 2300L) == FloatingButtonTouchStateMachine.MoveAction.NONE,
                "jitter after lock window must not abort PTT speaking");
        check(sm.isPttHolding(), "still holding PTT");
        check(sm.onUp(2800L) == FloatingButtonTouchStateMachine.UpAction.PTT_RELEASE_FINISH,
                "releasing after speaking finishes normally");
    }

    private static void pttModeCancelPointerDownAndResetAlwaysMute() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        sm.onDown(100f, 200f, 3000L, true, true, true);
        check(sm.onPttPressTimeout(3220L), "hold qualified before cancel");
        check(sm.onCancel() == FloatingButtonTouchStateMachine.CancelAction.PTT_CANCEL,
                "ACTION_CANCEL must mute PTT");
        check(!sm.isPttHolding(), "cleared after cancel");

        sm.onDown(100f, 200f, 4000L, true, true, true);
        check(sm.onPttPressTimeout(4220L), "hold qualified before multi-touch");
        check(sm.onPointerDown(), "multi-touch pointer down must mute PTT");
        check(!sm.isPttHolding(), "cleared after pointer down");
        check(sm.onUp(4500L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "up after pointer cancel must not tap");

        sm.onDown(100f, 200f, 5000L, true, true, true);
        check(sm.onPttPressTimeout(5220L), "hold qualified before reset");
        check(sm.reset(), "reset during PTT must signal mute");
        check(!sm.reset(), "second reset is no-op");
    }

    private static void pttModeWhenTuckedOrMenuOpenDoesNotStartPtt() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(16f);
        check(sm.onDown(10f, 200f, 6000L, false, true, false)
                == FloatingButtonTouchStateMachine.DownAction.NONE, "tucked/menu open must not press PTT");
        check(sm.onUp(6080L) == FloatingButtonTouchStateMachine.UpAction.TAP, "tap reveals tucked ball or closes menu");
    }

    private static void longPressToleratesRealDeviceMicroJitterAndAllowsDeliberateDrag() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(24f, 54f);
        check(sm.getTouchSlop() == 24f, "drag touchSlop preserved");
        check(sm.getLongPressSlop() == 54f, "longPressSlop preserved");

        check(sm.onDown(100f, 300f, 7000L, true, false, false)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "long-press scheduled when idle");
        // Simulate real touchscreen micro-jitter during 350ms thumb hold (up to 45px < 54px)
        float[][] jitter = {{104f, 303f}, {112f, 294f}, {126f, 314f}, {132f, 275f}};
        long t = 7040L;
        for (float[] pt : jitter) {
            check(sm.onMove(pt[0], pt[1], t) == FloatingButtonTouchStateMachine.MoveAction.NONE,
                    "micro-jitter inside longPressSlop must not start drag or cancel long-press");
            check(sm.isLongPressArmed(), "long-press stays armed during micro-jitter");
            t += 60L;
        }
        check(sm.onLongPressTimeout(), "long-press fires after 350ms despite micro-jitter");
        check(sm.onUp(7500L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "finger release after long-press must not tap");

        // Deliberate drag beyond longPressSlop cancels long-press and drags smoothly
        check(sm.onDown(100f, 300f, 8000L, true, false, false)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "long-press scheduled on second down");
        check(sm.onMove(160f, 310f, 8090L) == FloatingButtonTouchStateMachine.MoveAction.START_DRAG,
                "deliberate drag past longPressSlop must start drag");
        check(!sm.isLongPressArmed(), "drag cancels armed long-press");
        check(!sm.onLongPressTimeout(), "late timeout after drag must not fire");
        check(sm.onUp(8300L) == FloatingButtonTouchStateMachine.UpAction.SNAP_DRAG,
                "drag release snaps ball");
    }

    private static void tuckedOrbAllowsLongPressToEnterPttAndQuickTapToReveal() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(24f, 54f);
        // Tucked & idle: canLongPress=true, pttModeActive=false, canHoldToTalk=false
        check(sm.onDown(1060f, 400f, 9000L, true, false, false)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "tucked orb must still schedule long-press to enter PTT");
        check(sm.onMove(1050f, 412f, 9120L) == FloatingButtonTouchStateMachine.MoveAction.NONE,
                "small edge thumb drift on tucked orb stays armed");
        check(sm.onLongPressTimeout(), "long-press timeout triggers PTT even while tucked");
        check(sm.onUp(9500L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "lifting finger after tucked long-press must not tap");

        // Quick tap on tucked orb still reveals dock
        check(sm.onDown(1060f, 400f, 9600L, true, false, false)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "tucked orb down arms long-press");
        check(sm.onUp(9680L) == FloatingButtonTouchStateMachine.UpAction.TAP,
                "quick tap on tucked orb triggers tap to reveal dock");
    }

    private static void cancelPttHoldDoesNotInterruptArmedLongPress() {
        FloatingButtonTouchStateMachine sm = new FloatingButtonTouchStateMachine(24f, 54f);
        check(sm.onDown(100f, 200f, 10000L, true, false, false)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_LONG_PRESS,
                "long-press armed");
        check(!sm.cancelPttHold(), "cancelPttHold must be a no-op when not holding PTT");
        check(sm.isLongPressArmed(), "armed long-press must survive voice state refresh");
        check(sm.onLongPressTimeout(), "long-press still fires after voice state refresh");
        check(sm.onUp(10450L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "release consumed");

        // During active PTT hold, cancelPttHold mutes and prevents accidental tap
        check(sm.onDown(100f, 200f, 11000L, true, true, true)
                == FloatingButtonTouchStateMachine.DownAction.SCHEDULE_PTT_PRESS,
                "PTT press armed");
        check(sm.onPttPressTimeout(11220L), "PTT press active");
        check(sm.cancelPttHold(), "cancelPttHold must signal mute when PTT holding");
        check(!sm.isPttHolding(), "PTT holding cleared");
        check(sm.onUp(11300L) == FloatingButtonTouchStateMachine.UpAction.CONSUMED_LONG_PRESS,
                "release after forced PTT cancel must not trigger tap");
    }

    private static void voiceLaunchPolicyCoversPttDirectSwitchAndPermissionFallbacks() {
        check(FloatingConsole.resolveVoiceLaunch(false, false, true, true, false)
                == FloatingConsole.VoiceLaunchPlan.START_SERVICE_DIRECT,
                "idle + mic granted + no notif prompt starts PTT service directly");
        check(FloatingConsole.resolveVoiceLaunch(false, false, true, false, false)
                == FloatingConsole.VoiceLaunchPlan.REQUEST_MICROPHONE_PERMISSION,
                "missing RECORD_AUDIO routes to microphone permission prompt with EXTRA_PTT");
        check(FloatingConsole.resolveVoiceLaunch(false, false, true, true, true)
                == FloatingConsole.VoiceLaunchPlan.REQUEST_NOTIFICATION_PERMISSION,
                "Android 13 unprompted POST_NOTIFICATIONS routes to VoiceSessionActivity with EXTRA_PTT");
        check(FloatingConsole.resolveVoiceLaunch(true, false, true, true, false)
                == FloatingConsole.VoiceLaunchPlan.SWITCH_TO_PTT,
                "running free-talk session switches to PTT on long-press");
        check(FloatingConsole.resolveVoiceLaunch(true, true, true, true, false)
                == FloatingConsole.VoiceLaunchPlan.ALREADY_PTT,
                "already running PTT session reports already active");
        check(FloatingConsole.resolveVoiceLaunch(true, false, false, true, false)
                == FloatingConsole.VoiceLaunchPlan.RESUME_OR_UNMUTE_ACTIVE,
                "normal voice open on active free-talk resumes/unmutes");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
