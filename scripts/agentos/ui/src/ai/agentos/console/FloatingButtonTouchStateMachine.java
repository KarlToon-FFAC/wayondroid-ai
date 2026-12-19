package ai.agentos.console;

/**
 * Pure touch state machine for the AgentOS floating button.
 *
 * <ul>
 *   <li>A qualified long press can enter PTT and hand the same held gesture to cloud capture.</li>
 *   <li>In PTT mode, a tap or drag never opens the microphone. A stationary press is qualified
 *       after {@value #PTT_PRESS_MS}ms. Release, cancellation and multi-touch stop capture.</li>
 * </ul>
 */
final class FloatingButtonTouchStateMachine {
    static final long LONG_PRESS_MS = 350L;
    static final long PTT_PRESS_MS = 220L;

    static boolean gestureMayCrossWindow(int x1, int y1, int x2, int y2,
                                         int left, int top, int right, int bottom) {
        return Math.max(x1, x2) >= left && Math.min(x1, x2) < right
                && Math.max(y1, y2) >= top && Math.min(y1, y2) < bottom;
    }

    enum DownAction {
        NONE,
        SCHEDULE_LONG_PRESS,
        SCHEDULE_PTT_PRESS
    }

    enum MoveAction {
        NONE,
        START_DRAG,
        DRAG
    }

    enum UpAction {
        NONE,
        TAP,
        SNAP_DRAG,
        CONSUMED_LONG_PRESS,
        PTT_RELEASE_FINISH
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
    private boolean pttArmed;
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
        pttArmed = false;
        pttHolding = false;
        pointerCancelled = false;
        originX = x;
        originY = y;
        downTimeMs = nowMs;

        if (pttModeActive && canHoldToTalk) {
            pttArmed = true;
            return DownAction.SCHEDULE_PTT_PRESS;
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

    boolean onPttPressTimeout(long nowMs) {
        if (!pressed || !pttArmed || moved || pointerCancelled || nowMs - downTimeMs < PTT_PRESS_MS) return false;
        pttArmed = false;
        pttHolding = true;
        return true;
    }

    boolean beginPttFromLongPress() {
        if (!pressed || !longPressConsumed || pointerCancelled || pttHolding) return false;
        pttHolding = true;
        return true;
    }

    MoveAction onMove(float x, float y, long nowMs) {
        if (!pressed || longPressConsumed || pointerCancelled || pttHolding) {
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
        longPressArmed = false;
        pttArmed = false;
        moved = true;
        return MoveAction.START_DRAG;
    }

    /** Returns true if an active PTT hold had to be muted/cancelled. */
    boolean onPointerDown() {
        longPressArmed = false;
        pttArmed = false;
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
        clearState();

        if (wasPtt) return UpAction.PTT_RELEASE_FINISH;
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
        if (!pttArmed && !pttHolding) return false;
        boolean wasHolding = pttHolding;
        pttArmed = false;
        pttHolding = false;
        pointerCancelled = true;
        return wasHolding;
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
        pttArmed = false;
        pttHolding = false;
        pointerCancelled = false;
    }
}
