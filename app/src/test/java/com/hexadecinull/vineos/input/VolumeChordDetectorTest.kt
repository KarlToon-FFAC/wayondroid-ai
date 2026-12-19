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
    private val d = VolumeChordDetector()
    private var toggles = 0
    private var restores = 0
    private val consumed = mutableListOf<String>()

    private fun down(key: Int, repeat: Int = 0) = feed(key, ACTION_DOWN, repeat)
    private fun up(key: Int) = feed(key, ACTION_UP, 0)

    private fun feed(key: Int, action: Int, repeat: Int): VolumeChordDetector.Decision {
        val r = d.onKey(key, action, repeat)
        if (r.toggle) toggles++
        if (r.restoreVolume) restores++
        if (r.consume) consumed += (if (key == KEYCODE_VOLUME_UP) "U" else "D") + (if (action == ACTION_DOWN) "v" else "^")
        return r
    }

    @Test
    fun singleVolumeUpPassesThroughAndNeverToggles() {
        val first = down(KEYCODE_VOLUME_UP)
        assertFalse(first.consume)
        assertTrue(first.captureVolume)
        assertFalse(down(KEYCODE_VOLUME_UP, repeat = 1).consume)
        assertFalse(down(KEYCODE_VOLUME_UP, repeat = 2).consume)
        assertFalse(up(KEYCODE_VOLUME_UP).consume)
        assertEquals(0, toggles)
        assertEquals(0, restores)
    }

    @Test
    fun singleVolumeDownPassesThroughAndNeverToggles() {
        assertFalse(down(KEYCODE_VOLUME_DOWN).consume)
        assertFalse(down(KEYCODE_VOLUME_DOWN, repeat = 1).consume)
        assertFalse(up(KEYCODE_VOLUME_DOWN).consume)
        assertEquals(0, toggles)
    }

    @Test
    fun sequentialSinglePressesNeverToggle() {
        down(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_DOWN)
        down(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_UP)
        assertEquals(0, toggles)
        assertTrue(consumed.isEmpty())
    }

    @Test
    fun otherKeysAreIgnored() {
        val r = d.onKey(KEYCODE_BACK, ACTION_DOWN, 0)
        assertFalse(r.consume)
        assertFalse(r.captureVolume)
    }

    @Test
    fun simultaneousDualPressStartsVoiceModeOnce() {
        assertFalse(down(KEYCODE_VOLUME_UP).consume)
        val second = down(KEYCODE_VOLUME_DOWN)
        assertTrue(second.consume)
        assertTrue(second.toggle)
        assertTrue(second.restoreVolume)
        assertTrue(up(KEYCODE_VOLUME_DOWN).consume)
        up(KEYCODE_VOLUME_UP)
        assertEquals(1, toggles)
        assertEquals(1, restores)
    }

    @Test
    fun staggeredDualPressWithinWindowTogglesRegardlessOfOrder() {
        down(KEYCODE_VOLUME_DOWN)
        // second key ~150-250 ms later, still while the first is held
        assertTrue(down(KEYCODE_VOLUME_UP).toggle)
        up(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_DOWN)
        assertEquals(1, toggles)
    }

    @Test
    fun holdingOneKeyThenPressingTheOtherToggles() {
        down(KEYCODE_VOLUME_UP)
        for (i in 1..8) assertFalse(down(KEYCODE_VOLUME_UP, repeat = i).consume)
        val second = down(KEYCODE_VOLUME_DOWN)
        assertTrue(second.toggle)
        assertTrue(second.restoreVolume)
        // repeats of the first key after the chord must not reach the system (no further volume drift)
        assertTrue(down(KEYCODE_VOLUME_UP, repeat = 9).consume)
        assertTrue(down(KEYCODE_VOLUME_DOWN, repeat = 1).consume)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(1, toggles)
    }

    @Test
    fun longPressRepeatsDoNotRetrigger() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        for (i in 1..20) {
            assertFalse(down(KEYCODE_VOLUME_UP, repeat = i).toggle)
            assertFalse(down(KEYCODE_VOLUME_DOWN, repeat = i).toggle)
        }
        assertEquals(1, toggles)
    }

    @Test
    fun releaseOfBothKeysIsRequiredBeforeTogglingAgain() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        assertEquals(1, toggles)
        // release and re-press one key while the other stays held: no new toggle
        up(KEYCODE_VOLUME_DOWN)
        assertFalse(down(KEYCODE_VOLUME_DOWN).toggle)
        assertTrue(down(KEYCODE_VOLUME_DOWN, repeat = 1).consume)
        up(KEYCODE_VOLUME_UP)
        assertFalse(down(KEYCODE_VOLUME_UP).toggle)
        assertEquals(1, toggles)
        // both released, then a fresh dual press toggles again
        up(KEYCODE_VOLUME_UP)
        up(KEYCODE_VOLUME_DOWN)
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
        // second chord: exit (guest decides direction; host just sends one toggle per chord)
        down(KEYCODE_VOLUME_DOWN)
        assertTrue(down(KEYCODE_VOLUME_UP).toggle)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(2, toggles)
    }

    @Test
    fun chordConsumesSecondKeyAndReleasesButNotTheFirstKeysInitialEvents() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        assertEquals(listOf("Dv", "D^", "U^"), consumed)
    }

    @Test
    fun singleKeyAfterChordWorksNormally() {
        down(KEYCODE_VOLUME_UP)
        down(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_DOWN)
        up(KEYCODE_VOLUME_UP)
        consumed.clear()
        assertFalse(down(KEYCODE_VOLUME_DOWN).consume)
        assertFalse(down(KEYCODE_VOLUME_DOWN, repeat = 1).consume)
        assertFalse(up(KEYCODE_VOLUME_DOWN).consume)
        assertTrue(consumed.isEmpty())
        assertEquals(1, toggles)
    }

    @Test
    fun resetClearsHeldState() {
        down(KEYCODE_VOLUME_UP)
        d.reset()
        // the stale held Up must not turn a lone Down into a chord
        assertFalse(down(KEYCODE_VOLUME_DOWN).toggle)
        assertEquals(0, toggles)
    }
}
