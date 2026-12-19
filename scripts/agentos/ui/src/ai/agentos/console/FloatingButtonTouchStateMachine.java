package ai.agentos.console;

/**
 * Pure touch state machine for the AgentOS floating button.
 *
 * <ul>
 *   <li>When not in Push-to-Talk (PTT) mode: long-press (>= 350ms without dragging) enters PTT
 *       conversation mode with microphone muted; lifting the finger after that long-press does NOT
 *       trigger a click or unmute.</li>
 *   <li>When already in PTT conversation mode (and ball is visible, untucked, menu closed):
 *       pressing down immediately unmutes the microphone; releasing immediately mutes it.
 *       <ul>
 *         <li>Dragging past touchSlop within {@value #PTT_DRAG_LOCK_MS}ms cancels the PTT hold
 *             (mutes &amp; discards) and smoothly drags the ball.</li>
 *         <li>Once held still for >= {@value #PTT_DRAG_LOCK_MS}ms, slight finger drift does not
 *             abort speaking.</li>
 *         <li>A quick tap (&lt; {@value #QUICK_TAP_MS}ms without drag) cancels the nascent PTT hold
 *             (mutes &amp; discards) and triggers a normal tap so the user can open the menu / exit.</li>
 *         <li>ACTION_CANCEL, multi-touch pointer down, or reset() always immediately mutes.</li>
 *       </ul>
 *   </li>
 * </ul>
 */
final class FloatingButtonTouchStateMachine {
    static final long LONG_PRESS_MS = 350L;
    static final long QUICK_TAP_MS = 180L;
    static final long PTT_DRAG_LOCK_MS = 220L;

    enum DownAction {
        NONE,
        SCHEDULE_LONG_PRESS,
        PTT_PRESS
    }

    enum MoveAction {
        NONE,
        START_DRAG,
        CANCEL_PTT_AND_START_DRAG,
        DRAG
    }

    enum UpAction {
        NONE,
        TAP,
        SNAP_DRAG,
        CONSUMED_LONG_PRESS,
        PTT_RELEASE_FINISH,
        PTT_CANCEL_AND_TAP
    }

    enum CancelAction {
        NONE,
        SNAP_DRAG,
        PTT_CANCEL
    }

    private final float touchSlop;
    private final float longPressSlop;
    private boolean pressed;
    private boolean moved;
    private boolean longPressArmed;
    private boolean longPressConsumed;
    private boolean pttHolding;
    private boolean pointerCancelled;
    private float originX;
    private float originY;
    private long downTimeMs;

    FloatingButtonTouchStateMachine(float touchSlop) {
        this(touchSlop, touchSlop);
    }

    FloatingButtonTouchStateMachine(float touchSlop, float longPressSlop) {
        this.touchSlop = Math.max(1f, touchSlop);
        this.longPressSlop = Math.max(this.touchSlop, longPressSlop);
    }

    float getTouchSlop() { return touchSlop; }
    float getLongPressSlop() { return longPressSlop; }

    boolean isPressed() { return pressed; }
    boolean isPttHolding() { return pttHolding; }
    boolean isMoved() { return moved; }
    boolean isLongPressArmed() { return longPressArmed; }

    DownAction onDown(float x, float y, long nowMs, boolean canLongPress,
                      boolean pttModeActive, boolean canHoldToTalk) {
        pressed = true;
        moved = false;
        longPressArmed = false;
        longPressConsumed = false;
        pttHolding = false;
        pointerCancelled = false;
        originX = x;
        originY = y;
        downTimeMs = nowMs;

        if (pttModeActive && canHoldToTalk) {
            pttHolding = true;
            return DownAction.PTT_PRESS;
        }
        if (!pttModeActive && canLongPress) {
            longPressArmed = true;
            return DownAction.SCHEDULE_LONG_PRESS;
        }
        return DownAction.NONE;
    }

    /** Returns true when long-press should enter PTT conversation mode. */
    boolean onLongPressTimeout() {
        if (!pressed || moved || !longPressArmed || longPressConsumed || pointerCancelled || pttHolding) {
            return false;
        }
        longPressArmed = false;
        longPressConsumed = true;
        return true;
    }

    MoveAction onMove(float x, float y, long nowMs) {
        if (!pressed || longPressConsumed || pointerCancelled) {
            return MoveAction.NONE;
        }
        float dx = x - originX;
        float dy = y - originY;
        if (moved) {
            return MoveAction.DRAG;
        }
        float activeSlop = longPressArmed ? longPressSlop : touchSlop;
        if (Math.hypot(dx, dy) < activeSlop) {
            return MoveAction.NONE;
        }
        if (pttHolding) {
            // Once the user has held still long enough to be speaking, ignore minor jitter.
            if (nowMs - downTimeMs >= PTT_DRAG_LOCK_MS) {
                return MoveAction.NONE;
            }
            pttHolding = false;
            moved = true;
            return MoveAction.CANCEL_PTT_AND_START_DRAG;
        }
        longPressArmed = false;
        moved = true;
        return MoveAction.START_DRAG;
    }

    /** Returns true if an active PTT hold had to be muted/cancelled. */
    boolean onPointerDown() {
        longPressArmed = false;
        pointerCancelled = true;
        if (pttHolding) {
            pttHolding = false;
            return true;
        }
        return false;
    }

    UpAction onUp(long nowMs) {
        boolean wasPtt = pttHolding;
        boolean wasMoved = moved;
        boolean wasLongPress = longPressConsumed;
        boolean wasPointerCancelled = pointerCancelled;
        long elapsed = Math.max(0L, nowMs - downTimeMs);
        clearState();

        if (wasPtt) {
            if (elapsed < QUICK_TAP_MS) {
                return UpAction.PTT_CANCEL_AND_TAP;
            }
            return UpAction.PTT_RELEASE_FINISH;
        }
        if (wasLongPress || wasPointerCancelled) {
            return UpAction.CONSUMED_LONG_PRESS;
        }
        if (wasMoved) {
            return UpAction.SNAP_DRAG;
        }
        return UpAction.TAP;
    }

    CancelAction onCancel() {
        boolean wasPtt = pttHolding;
        boolean wasMoved = moved;
        boolean wasHandled = longPressConsumed || pointerCancelled;
        clearState();

        if (wasPtt) {
            return CancelAction.PTT_CANCEL;
        }
        if (wasMoved && !wasHandled) {
            return CancelAction.SNAP_DRAG;
        }
        return CancelAction.NONE;
    }

    /**
     * Cancels only an active PTT hold without disturbing an armed non-PTT long-press or drag.
     * Returns true if mic must be muted.
     */
    boolean cancelPttHold() {
        if (!pttHolding) {
            return false;
        }
        pttHolding = false;
        pointerCancelled = true;
        return true;
    }

    /** Force-resets state (e.g. overlay detached, suppressed, or window focus lost). Returns true if mic must be muted. */
    boolean reset() {
        boolean wasPtt = pttHolding;
        clearState();
        return wasPtt;
    }

    private void clearState() {
        pressed = false;
        moved = false;
        longPressArmed = false;
        longPressConsumed = false;
        pttHolding = false;
        pointerCancelled = false;
    }
}
