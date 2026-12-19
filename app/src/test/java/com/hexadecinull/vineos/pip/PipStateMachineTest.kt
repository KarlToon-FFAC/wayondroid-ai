package com.hexadecinull.vineos.pip

import com.hexadecinull.vineos.pip.PipPhase.DISMISSED
import com.hexadecinull.vineos.pip.PipPhase.ENTERING
import com.hexadecinull.vineos.pip.PipPhase.FULLSCREEN
import com.hexadecinull.vineos.pip.PipPhase.IN_PIP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipStateMachineTest {
    private fun run(vararg steps: Pair<PipEvent, Boolean>, start: PipPhase = FULLSCREEN): PipPhase =
        steps.fold(start) { phase, (event, visible) -> PipStateMachine.reduce(phase, event, visible) }

    private fun ev(e: PipEvent) = e to true

    @Test
    fun enterThenExpandBackToFullscreen() {
        var p = run(ev(PipEvent.ENTER_REQUESTED))
        assertEquals(ENTERING, p)
        assertTrue(PipStateMachine.hidesChrome(p))
        p = run(ev(PipEvent.MODE_ENTERED), start = p)
        assertEquals(IN_PIP, p)
        assertTrue(PipStateMachine.hidesChrome(p))
        // Expanding from PiP: mode exits while the activity is visible again
        p = PipStateMachine.reduce(p, PipEvent.MODE_EXITED, visible = true)
        assertEquals(FULLSCREEN, p)
        assertFalse(PipStateMachine.hidesChrome(p))
    }

    @Test
    fun closingPipWindowGoesToBackgroundAndRestoresOnReturn() {
        var p = run(ev(PipEvent.ENTER_REQUESTED), ev(PipEvent.MODE_ENTERED))
        assertEquals(IN_PIP, p)
        // Dismissed: mode change to false arrives while stopping, then onStop
        p = PipStateMachine.reduce(p, PipEvent.MODE_EXITED, visible = false)
        assertEquals(DISMISSED, p)
        p = PipStateMachine.reduce(p, PipEvent.STOPPED, visible = false)
        assertEquals(DISMISSED, p)
        assertFalse("no stale hidden chrome after dismissal", PipStateMachine.hidesChrome(p))
        p = PipStateMachine.reduce(p, PipEvent.STARTED, visible = true)
        assertEquals(FULLSCREEN, p)
    }

    @Test
    fun closingPipWindowWhenStopArrivesBeforeModeExit() {
        var p = run(ev(PipEvent.ENTER_REQUESTED), ev(PipEvent.MODE_ENTERED), PipEvent.STOPPED to false)
        assertEquals(DISMISSED, p)
        p = PipStateMachine.reduce(p, PipEvent.MODE_EXITED, visible = false)
        assertEquals(DISMISSED, p)
        assertEquals(FULLSCREEN, PipStateMachine.reduce(p, PipEvent.STARTED))
    }

    @Test
    fun failedEnterRestoresFullscreenChrome() {
        val p = run(ev(PipEvent.ENTER_REQUESTED), ev(PipEvent.ENTER_FAILED))
        assertEquals(FULLSCREEN, p)
        assertFalse(PipStateMachine.hidesChrome(p))
    }

    @Test
    fun backgroundingWithoutPipDoesNotMarkDismissed() {
        val p = run(PipEvent.STOPPED to false)
        assertEquals(FULLSCREEN, p)
        assertEquals(FULLSCREEN, PipStateMachine.reduce(p, PipEvent.STARTED))
    }

    @Test
    fun strayModeExitOutsidePipIsIgnored() {
        assertEquals(FULLSCREEN, PipStateMachine.reduce(FULLSCREEN, PipEvent.MODE_EXITED, visible = false))
        assertEquals(IN_PIP, PipStateMachine.reduce(IN_PIP, PipEvent.ENTER_REQUESTED))
        assertEquals(IN_PIP, PipStateMachine.reduce(IN_PIP, PipEvent.ENTER_FAILED))
    }

    @Test
    fun reenteringAfterDismissal() {
        val p = run(ev(PipEvent.ENTER_REQUESTED), ev(PipEvent.MODE_ENTERED), start = DISMISSED)
        assertEquals(IN_PIP, p)
    }

    @Test
    fun chromeIsHiddenOnlyWhileEnteringOrInPip() {
        assertFalse(PipStateMachine.hidesChrome(FULLSCREEN))
        assertTrue(PipStateMachine.hidesChrome(ENTERING))
        assertTrue(PipStateMachine.hidesChrome(IN_PIP))
        assertFalse(PipStateMachine.hidesChrome(DISMISSED))
    }

    @Test
    fun normalModeShowsRequestedChrome() {
        val shown = GuestChrome.visibility(
            false,
            controlsRequested = true,
            guestActive = true,
            revealHandleWanted = true,
            statusOverlayWanted = false
        )
        assertEquals(GuestChromeVisibility(controls = true, revealHandle = false, statusOverlay = false, threeFingerMenu = true), shown)
        val hiddenControls = GuestChrome.visibility(
            false,
            controlsRequested = false,
            guestActive = true,
            revealHandleWanted = true,
            statusOverlayWanted = true
        )
        assertEquals(
            GuestChromeVisibility(controls = false, revealHandle = true, statusOverlay = true, threeFingerMenu = true),
            hiddenControls
        )
        val inactive = GuestChrome.visibility(
            false,
            controlsRequested = true,
            guestActive = false,
            revealHandleWanted = false,
            statusOverlayWanted = true
        )
        assertFalse(inactive.controls)
        assertTrue(inactive.statusOverlay)
    }

    @Test
    fun pipModeHidesEveryPieceOfChrome() {
        for (controls in listOf(false, true)) {
            for (handle in listOf(false, true)) {
                for (status in listOf(false, true)) {
                    val v = GuestChrome.visibility(
                        true,
                        controls,
                        guestActive = true,
                        revealHandleWanted = handle,
                        statusOverlayWanted = status
                    )
                    assertEquals(GuestChromeVisibility(false, false, false, false), v)
                }
            }
        }
    }
}
