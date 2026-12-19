package com.hexadecinull.vineos.input

/**
 * Pure state machine that tells a single volume-key press apart from a Volume Up + Volume Down chord.
 *
 * Why every volume event is consumed: Android decides whether a volume key belongs to the system as soon as
 * its first ACTION_DOWN comes back unhandled. The previous detector let that first DOWN through (consume =
 * false) and only consumed the second key, so the system had already taken the press and shown the volume
 * panel, and on some devices (Android 14, NX721J) the rest of the stream was no longer usable for the chord.
 * wow-forever-android avoids this by consuming the volume DOWN right away in MainActivity.dispatchKeyEvent
 * (returning true), which is what this detector now does too: while the shortcut is enabled, both volume keys
 * are captured from their first DOWN, so nothing reaches the system and no volume panel can pop up.
 *
 * Single-key volume still works through [Decision.replaySteps]: a lone press is held back for at most
 * [chordWindowMs]. If the other volume key goes down while the first is still held, the two form a chord and
 * the held-back press is dropped. Otherwise the press is replayed by the caller through AudioManager once the
 * window elapses (key still held: the first step, later auto-repeats are replayed one by one) or when the key
 * is released inside the window (a short tap: one step). The caller shows the volume UI for replayed steps,
 * and the host/guest volume sync keeps working because the host stream really changes.
 *
 * A chord fires [Decision.toggle] exactly once. Auto-repeats never fire it, and after a chord both keys must
 * be released before another chord can fire. Holding one key and pressing the other later is still a chord,
 * even after the held key has started replaying volume steps; in that case [Decision.restoreVolume] asks the
 * caller to put the volume back to the value captured when the first key went down.
 *
 * Not thread safe; call it from the main thread that dispatches key events.
 */
class VolumeChordDetector(
    private val chordWindowMs: Long = DEFAULT_CHORD_WINDOW_MS,
    private val volumeUpCode: Int = KEYCODE_VOLUME_UP,
    private val volumeDownCode: Int = KEYCODE_VOLUME_DOWN,
) {
    data class Decision(
        /** True when the event must not reach the system, the views or the guest. */
        val consume: Boolean,
        /** True exactly once per chord, on the press that completes it. */
        val toggle: Boolean = false,
        /** Volume steps the caller must apply itself: > 0 raises, < 0 lowers, 0 does nothing. */
        val replaySteps: Int = 0,
        /** True when a lone press starts: remember the volume so a late chord can undo replayed steps. */
        val captureVolume: Boolean = false,
        /** True together with [toggle] when the held key had already replayed volume steps: undo them. */
        val restoreVolume: Boolean = false,
        /** Delay after which the caller must call [onChordWindowElapsed]; null when no timer is needed. */
        val armTimerMs: Long? = null,
        /** True when a previously armed chord-window timer is no longer needed. */
        val cancelTimer: Boolean = false,
    )

    private class Press(val keyCode: Int, val downTime: Long, val direction: Int) {
        /** The chord window elapsed (or repeats started) and the press is being replayed as volume. */
        var replaying = false
        var replayedSteps = 0
    }

    private var up: Press? = null
    private var down: Press? = null
    private var chordActive = false
    // Volume keys whose DOWN was captured; their repeats and UP stay captured until released.
    private val captured = HashSet<Int>()
    // Keys that were down when the state was reset (focus loss); ignored until they are released.
    private val ignoredUntilUp = HashSet<Int>()

    val isChordActive: Boolean get() = chordActive

    /** True while a lone volume press is held back waiting for a possible second key. */
    val isWaitingForChord: Boolean
        get() = !chordActive && listOfNotNull(up, down).any { !it.replaying }

    fun onKey(keyCode: Int, action: Int, repeatCount: Int, downTime: Long): Decision {
        val isUp = keyCode == volumeUpCode
        val isDown = keyCode == volumeDownCode
        if (!isUp && !isDown) return PASS
        if (keyCode in ignoredUntilUp) {
            if (action == ACTION_UP) ignoredUntilUp.remove(keyCode)
            return PASS
        }
        return when (action) {
            ACTION_DOWN -> onDown(keyCode, isUp, repeatCount, downTime)
            ACTION_UP -> onUp(keyCode, isUp)
            else -> if (keyCode in captured) CONSUME else PASS
        }
    }

    private fun onDown(keyCode: Int, isUp: Boolean, repeatCount: Int, downTime: Long): Decision {
        val held = press(isUp)
        if (repeatCount > 0) {
            if (keyCode !in captured) return PASS
            if (chordActive || held == null) return CONSUME
            // Auto-repeat of a lone key: the user is holding it to change the volume.
            if (!held.replaying) {
                held.replaying = true
                held.replayedSteps++
                return Decision(consume = true, replaySteps = held.direction, cancelTimer = true)
            }
            held.replayedSteps++
            return Decision(consume = true, replaySteps = held.direction)
        }
        if (held != null && held.downTime == downTime && keyCode in captured) {
            // Duplicate DOWN for the press already tracked.
            return CONSUME
        }
        // A fresh DOWN (a DOWN whose UP was lost is replaced by the new press).
        val fresh = Press(keyCode, downTime, if (isUp) 1 else -1)
        setPress(isUp, fresh)
        captured += keyCode
        val other = press(!isUp)
        if (chordActive) {
            // Re-press while the previous chord has not been fully released.
            return CONSUME
        }
        if (other != null) {
            chordActive = true
            return Decision(
                consume = true,
                toggle = true,
                cancelTimer = true,
                restoreVolume = other.replayedSteps > 0,
            )
        }
        // Fresh lone press: capture it and hold it back for the chord window.
        return Decision(consume = true, armTimerMs = chordWindowMs, captureVolume = true)
    }

    private fun onUp(keyCode: Int, isUp: Boolean): Decision {
        val wasCaptured = captured.remove(keyCode)
        val released = press(isUp)
        setPress(isUp, null)
        if (!wasCaptured) return PASS
        var replay = 0
        var cancel = false
        if (!chordActive && released != null && !released.replaying && otherOf(isUp) == null) {
            // Short lone tap released inside the chord window: one volume step.
            replay = released.direction
            cancel = true
        }
        if (up == null && down == null) {
            chordActive = false
            captured.clear()
        }
        return Decision(consume = true, replaySteps = replay, cancelTimer = cancel)
    }

    /**
     * Called when the chord window armed by [Decision.armTimerMs] elapses. A lone key that is still held and
     * was not joined by the other key becomes a normal volume press: replay its first step.
     */
    fun onChordWindowElapsed(now: Long): Decision {
        if (chordActive) return Decision(consume = false, cancelTimer = true)
        val held = listOfNotNull(up, down).singleOrNull() ?: return Decision(consume = false, cancelTimer = true)
        if (held.replaying) return Decision(consume = false, cancelTimer = true)
        val elapsed = now - held.downTime
        if (elapsed < chordWindowMs) {
            // Timer fired early (clock differences); re-arm for the rest of the window.
            return Decision(consume = false, armTimerMs = chordWindowMs - elapsed)
        }
        held.replaying = true
        held.replayedSteps++
        return Decision(consume = false, replaySteps = held.direction)
    }

    /**
     * Forget all held keys, e.g. when the window loses focus and key-up events may be lost. Keys that are still
     * physically held are passed through untouched until they are released, and a lone press that was still
     * held back is replayed so the user's press is not lost. Returns the volume steps to replay.
     */
    fun reset(): Int {
        var replay = 0
        for (p in listOfNotNull(up, down)) {
            if (!chordActive && !p.replaying && up == null != (down == null)) replay += p.direction
            ignoredUntilUp += p.keyCode
        }
        up = null
        down = null
        chordActive = false
        captured.clear()
        return replay
    }

    private fun press(isUp: Boolean): Press? = if (isUp) up else down

    private fun otherOf(isUp: Boolean): Press? = if (isUp) down else up

    private fun setPress(isUp: Boolean, p: Press?) {
        if (isUp) up = p else down = p
    }

    companion object {
        /** Long enough for two fingers to land one after the other, short enough for volume to feel instant. */
        const val DEFAULT_CHORD_WINDOW_MS = 300L

        // android.view.KeyEvent constants, duplicated so the detector stays a plain JVM class.
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val KEYCODE_BACK = 4
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1

        private val PASS = Decision(consume = false)
        private val CONSUME = Decision(consume = true)
    }
}
