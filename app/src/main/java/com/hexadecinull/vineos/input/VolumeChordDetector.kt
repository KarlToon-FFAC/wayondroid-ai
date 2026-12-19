package com.hexadecinull.vineos.input

/**
 * Pure state machine that tells a single volume-key press apart from a Volume Up + Volume Down chord.
 *
 * Single volume keys are never consumed: they keep flowing to the system (and any guest handler) exactly as
 * before, so single taps and hold/repeat adjust the volume normally. The two keys form a chord when the second
 * one goes down while the first is still held, whether they were pressed together (within any short window) or
 * one was held first and the other pressed later. On a chord the caller restores the volume captured when the
 * first key went down, which undoes the step(s) the first key already applied.
 *
 * A chord fires [Decision.toggle] exactly once. Auto-repeats (repeatCount > 0) never fire it, and after a chord
 * both keys must be released before another chord can fire.
 *
 * Not thread safe; call it from the main thread that dispatches key events.
 */
class VolumeChordDetector(private val volumeUpCode: Int = KEYCODE_VOLUME_UP, private val volumeDownCode: Int = KEYCODE_VOLUME_DOWN,) {
    data class Decision(
        /** True when the event belongs to a chord and must not reach the system or the guest. */
        val consume: Boolean,
        /** True exactly once per chord, on the press that completes it. */
        val toggle: Boolean = false,
        /** True on a fresh single volume press: remember the current volume so a chord can undo it. */
        val captureVolume: Boolean = false,
        /** True together with [toggle]: put the volume back to the captured value. */
        val restoreVolume: Boolean = false,
    )

    private var upHeld = false
    private var downHeld = false
    private var chordActive = false
    private val consumedDowns = HashSet<Int>()

    val isChordActive: Boolean get() = chordActive

    fun onKey(keyCode: Int, action: Int, repeatCount: Int): Decision {
        val isUp = keyCode == volumeUpCode
        val isDown = keyCode == volumeDownCode
        if (!isUp && !isDown) return PASS
        return when (action) {
            ACTION_DOWN -> onDown(keyCode, isUp, repeatCount)
            ACTION_UP -> onUp(keyCode, isUp)
            else -> if (chordActive) CONSUME else PASS
        }
    }

    private fun onDown(keyCode: Int, isUp: Boolean, repeatCount: Int): Decision {
        if (repeatCount > 0) {
            // Auto-repeat of a held key: never starts or repeats a chord.
            return if (chordActive || keyCode in consumedDowns) CONSUME else PASS
        }
        val otherHeld = if (isUp) downHeld else upHeld
        val wasHeld = if (isUp) upHeld else downHeld
        setHeld(isUp, true)
        if (chordActive) {
            // Re-press while the previous chord has not been fully released.
            consumedDowns += keyCode
            return CONSUME
        }
        if (otherHeld && !wasHeld) {
            chordActive = true
            consumedDowns += keyCode
            return Decision(consume = true, toggle = true, restoreVolume = true)
        }
        if (otherHeld) {
            // Duplicate down for a key already held inside a non-chord sequence; leave it alone.
            return PASS
        }
        // Fresh press of one key while the other is up: a possible start of a chord.
        return Decision(consume = false, captureVolume = true)
    }

    private fun onUp(keyCode: Int, isUp: Boolean): Decision {
        setHeld(isUp, false)
        val consumed = consumedDowns.remove(keyCode)
        val decision = if (consumed || chordActive) CONSUME else PASS
        if (!upHeld && !downHeld) {
            chordActive = false
            consumedDowns.clear()
        }
        return decision
    }

    /** Forget all held keys, e.g. when the window loses focus and key-up events may be lost. */
    fun reset() {
        upHeld = false
        downHeld = false
        chordActive = false
        consumedDowns.clear()
    }

    private fun setHeld(isUp: Boolean, held: Boolean) {
        if (isUp) upHeld = held else downHeld = held
    }

    companion object {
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
