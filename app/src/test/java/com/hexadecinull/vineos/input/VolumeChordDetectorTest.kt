package com.hexadecinull.vineos.input

import com.hexadecinull.vineos.input.VolumeChordDetector.Companion.ACTION_DOWN
import com.hexadecinull.vineos.input.VolumeChordDetector.Companion.ACTION_UP
import com.hexadecinull.vineos.input.VolumeChordDetector.Companion.KEYCODE_BACK
import com.hexadecinull.vineos.input.VolumeChordDetector.Companion.KEYCODE_VOLUME_DOWN
import com.hexadecinull.vineos.input.VolumeChordDetector.Companion.KEYCODE_VOLUME_UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeChordDetectorTest {
    private val window = VolumeChordDetector.DEFAULT_CHORD_WINDOW_MS
    private val d = VolumeChordDetector()
    private var clock = 1_000L
    private var toggles = 0
    private var replayed = 0 // net volume steps replayed: positive = raise, negative = lower
    private var replayCalls = 0
    private val passed = mutableListOf<String>()
    private val lastDown = HashMap<Int, Long>()

    private fun label(key: Int, action: Int) =
        (if (key == KEYCODE_VOLUME_UP) "U" else if (key == KEYCODE_VOLUME_DOWN) "D" else "K") +
            (if (action == ACTION_DOWN) "v" else "^")

    private fun feed(key: Int, action: Int, repeat: Int, downTime: Long): VolumeChordDetector.Decision {
        val r = d.onKey(key, action, repeat, downTime)
        if (r.toggle) toggles++
        if (r.replaySteps != 0) {
            replayed += r.replaySteps
            replayCalls++
        }
        if (!r.consume) passed += label(key, action)
        return r
    }

    private fun down(key: Int): VolumeChordDetector.Decision {
        lastDown[key] = clock
        return feed(key, ACTION_DOWN, 0, clock)
    }

    private fun repeat(key: Int, n: Int) = feed(key, ACTION_DOWN, n, lastDown[key] ?: clock)
    private fun up(key: Int) = feed(key, ACTION_UP, 0, lastDown[key] ?: clock)
    private fun advance(ms: Long) {
        clock += ms
    }

    /** Simulates the chord-window timer firing. */
    private fun timer(): VolumeChordDetector.Decision {
        val r = d.onChordWindowElapsed(clock)
        if (r.replaySteps != 0) {
            replayed += r.replaySteps
            replayCalls++
        }
        return r
    }

    // ---- interception ----

    @Test
    fun firstVolumeDownIsConsumedSoTheSystemNeverTakesThePress() {
        val first = down(KEYCODE_VOLUME_UP)
        assertTrue(first.consume)
        assertEquals(window, first.armTimerMs)
        assertTrue(down(KEYCODE_VOLUME_DOWN).consume)
        assertTrue(passed.isEmpty())
    }

    @Test
    fun everyVolumeEventOfAChordIsConsumed() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        for (i in 1..5) {
            assertTrue(repeat(KEYCODE_VOLUME_UP, i).consume)
            assertTrue(repeat(KEYCODE_VOLUME_DOWN, i).consume)
        }
        assertTrue(up(KEYCODE_VOLUME_DOWN).consume)
        assertTrue(up(KEYCODE_VOLUME_UP).consume)
        assertTrue(passed.isEmpty())
    }

    @Test
    fun otherKeysAreIgnored() {
        val r = d.onKey(KEYCODE_BACK, ACTION_DOWN, 0, clock)
        assertFalse(r.consume)
        assertFalse(r.toggle)
    }

    // ---- single key compatibility ----

    @Test
    fun singleShortTapReplaysOneStepOnReleaseAndIsFullyConsumed() {
        assertTrue(down(KEYCODE_VOLUME_UP).consume)
        advance(80)
        val released = up(KEYCODE_VOLUME_UP)
        assertTrue(released.consume)
        assertEquals(1, released.replaySteps)
        assertTrue(released.cancelTimer)
        advance(window)
        timer()
        assertEquals(1, replayed)
        assertEquals(1, replayCalls)
        assertEquals(0, toggles)
        assertTrue(passed.isEmpty())
    }

    @Test
    fun singleVolumeDownTapReplaysOneLowerStep() {
        down(KEYCODE_VOLUME_DOWN)
        advance(50)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(-1, replayed)
    }

    @Test
    fun singleHoldReplaysFirstStepAfterWindowThenEveryRepeat() {
        down(KEYCODE_VOLUME_UP)
        advance(window)
        val t = timer()
        assertEquals(1, t.replaySteps)
        assertEquals(1, repeat(KEYCODE_VOLUME_UP, 1).replaySteps)
        assertEquals(1, repeat(KEYCODE_VOLUME_UP, 2).replaySteps)
        assertTrue(repeat(KEYCODE_VOLUME_UP, 3).consume)
        val released = up(KEYCODE_VOLUME_UP)
        assertTrue(released.consume)
        assertEquals(0, released.replaySteps)
        assertEquals(4, replayed)
        assertEquals(0, toggles)
    }

    @Test
    fun repeatsInsideTheWindowStartReplayingImmediately() {
        down(KEYCODE_VOLUME_DOWN)
        advance(250)
        val r = repeat(KEYCODE_VOLUME_DOWN, 1)
        assertEquals(-1, r.replaySteps)
        assertTrue(r.cancelTimer)
        assertEquals(-1, repeat(KEYCODE_VOLUME_DOWN, 2).replaySteps)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(-2, replayed)
    }

    @Test
    fun earlyTimerRearmsForTheRestOfTheWindow() {
        down(KEYCODE_VOLUME_UP)
        advance(100)
        val t = timer()
        assertEquals(0, t.replaySteps)
        assertEquals(window - 100, t.armTimerMs)
    }

    @Test
    fun sequentialSinglePressesNeverToggle() {
        for (key in listOf(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN, KEYCODE_VOLUME_UP)) {
            down(key)
            advance(60)
            up(key)
            advance(500)
        }
        assertEquals(0, toggles)
        assertEquals(1, replayed) // +1 -1 +1
        assertEquals(3, replayCalls)
        assertTrue(passed.isEmpty())
    }

    @Test
    fun singleKeyAfterChordWorksNormally() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        advance(1000)
        down(KEYCODE_VOLUME_DOWN)
        advance(40)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(-1, replayed)
        assertEquals(1, toggles)
        assertTrue(passed.isEmpty())
    }

    // ---- chord ----

    @Test
    fun simultaneousDualPressTogglesOnceWithoutVolumeChange() {
        down(KEYCODE_VOLUME_UP)
        advance(20)
        val second = down(KEYCODE_VOLUME_DOWN)
        assertTrue(second.consume)
        assertTrue(second.toggle)
        assertTrue(second.cancelTimer)
        assertFalse(second.restoreVolume) // nothing was replayed, nothing to undo
        advance(window)
        timer()
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(1, toggles)
        assertEquals(0, replayCalls)
    }

    @Test
    fun staggeredDualPressWithinWindowTogglesRegardlessOfOrder() {
        down(KEYCODE_VOLUME_DOWN)
        advance(220)
        assertTrue(down(KEYCODE_VOLUME_UP).toggle)
        up(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(1, toggles)
        assertEquals(0, replayCalls)
    }

    @Test
    fun holdingOneKeyThenPressingTheOtherToggles() {
        down(KEYCODE_VOLUME_UP)
        advance(window)
        timer() // the held key started acting as volume
        for (i in 1..3) repeat(KEYCODE_VOLUME_UP, i)
        advance(1500)
        val second = down(KEYCODE_VOLUME_DOWN)
        assertTrue(second.toggle)
        assertTrue(second.restoreVolume) // the held key already changed the volume: undo it
        // repeats of the first key after the chord must not change the volume any further
        assertEquals(0, repeat(KEYCODE_VOLUME_UP, 4).replaySteps)
        assertEquals(0, repeat(KEYCODE_VOLUME_DOWN, 1).replaySteps)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(1, toggles)
        assertEquals(4, replayed)
    }

    @Test
    fun longPressRepeatsDoNotRetrigger() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        for (i in 1..20) {
            assertFalse(repeat(KEYCODE_VOLUME_UP, i).toggle)
            assertFalse(repeat(KEYCODE_VOLUME_DOWN, i).toggle)
            assertEquals(0, repeat(KEYCODE_VOLUME_UP, i).replaySteps)
        }
        advance(5000)
        timer()
        assertEquals(1, toggles)
        assertEquals(0, replayCalls)
    }

    @Test
    fun releaseOfBothKeysIsRequiredBeforeTogglingAgain() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        assertEquals(1, toggles)
        // release and re-press one key while the other stays held: no new toggle
        up(KEYCODE_VOLUME_DOWN)
        assertFalse(down(KEYCODE_VOLUME_DOWN).toggle)
        assertTrue(repeat(KEYCODE_VOLUME_DOWN, 1).consume)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(1, toggles)
        assertEquals(0, replayCalls)
        // both released, then a fresh dual press toggles again
        advance(800)
        down(KEYCODE_VOLUME_DOWN)
        assertTrue(down(KEYCODE_VOLUME_UP).toggle)
        assertEquals(2, toggles)
    }

    @Test
    fun secondDualPressExitsVoiceMode() {
        // first chord: start
        down(KEYCODE_VOLUME_UP)
        assertTrue(down(KEYCODE_VOLUME_DOWN).toggle)
        up(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_DOWN)
        advance(1000)
        // second chord: exit (guest decides direction; host just sends one toggle per chord)
        down(KEYCODE_VOLUME_DOWN)
        assertTrue(down(KEYCODE_VOLUME_UP).toggle)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(2, toggles)
        assertEquals(0, replayCalls)
    }

    @Test
    fun releasingOneChordKeyThenTheOtherDoesNotReplayVolume() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        advance(50)
        up(KEYCODE_VOLUME_DOWN)
        advance(window)
        timer()
        assertEquals(0, replayCalls)
    }

    // ---- focus loss ----

    @Test
    fun freshChordAfterFocusLossDoesNotNeedTheMissingRelease() {
        down(KEYCODE_VOLUME_UP)
        d.reset()
        // The release went to a different window. The next DOWN is a new physical press.
        advance(500)
        assertTrue(down(KEYCODE_VOLUME_UP).consume)
        assertTrue(down(KEYCODE_VOLUME_DOWN).toggle)
    }

    @Test
    fun losingBothReleasesWhileAwayDoesNotSwallowTheNextChord() {
        down(KEYCODE_VOLUME_DOWN)
        down(KEYCODE_VOLUME_UP)
        d.reset()
        advance(500)
        assertFalse(repeat(KEYCODE_VOLUME_DOWN, 1).consume)
        advance(500)
        down(KEYCODE_VOLUME_UP)
        assertTrue(down(KEYCODE_VOLUME_DOWN).toggle)
        assertEquals(2, toggles)
        assertEquals(0, replayCalls)
    }

    @Test
    fun resetClearsHeldState() {
        down(KEYCODE_VOLUME_UP)
        d.reset()
        up(KEYCODE_VOLUME_UP)
        advance(100)
        // the stale held Up must not turn a lone Down into a chord
        assertFalse(down(KEYCODE_VOLUME_DOWN).toggle)
        assertEquals(0, toggles)
    }

    @Test
    fun resetPassesThroughKeysThatAreStillPhysicallyHeld() {
        down(KEYCODE_VOLUME_UP)
        advance(window)
        timer()
        d.reset()
        // still held: repeats and release go to the system as usual
        assertFalse(repeat(KEYCODE_VOLUME_UP, 1).consume)
        assertFalse(up(KEYCODE_VOLUME_UP).consume)
        // next fresh press is captured again
        advance(100)
        assertTrue(down(KEYCODE_VOLUME_UP).consume)
    }

    @Test
    fun resetReplaysALonePressThatWasStillHeldBack() {
        down(KEYCODE_VOLUME_DOWN)
        assertEquals(-1, d.reset())
    }
}
