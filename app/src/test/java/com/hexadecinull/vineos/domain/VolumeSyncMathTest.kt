package com.hexadecinull.vineos.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeSyncMathTest {
    @Test
    fun parsesGuestMediaSessionOutput() {
        val output = "[v] will get volume\nvolume is 11 in range [0..15]\n"
        assertEquals(VolumeReading(11, 0, 15), VolumeSyncMath.parseGuestVolumeOutput(output))
        assertNull(VolumeSyncMath.parseGuestVolumeOutput("error: no audio service"))
    }

    @Test
    fun mapsProportionalEndpointsAndMidpoints() {
        assertEquals(0, VolumeSyncMath.mapVolume(0, 0, 150, 0, 15))
        assertEquals(15, VolumeSyncMath.mapVolume(150, 0, 150, 0, 15))
        assertEquals(8, VolumeSyncMath.mapVolume(75, 0, 150, 0, 15))
        assertEquals(75, VolumeSyncMath.mapVolume(8, 0, 15, 0, 150).let { VolumeSyncMath.mapVolume(50, 0, 100, 0, 150) })
        assertEquals(80, VolumeSyncMath.mapVolume(8, 0, 15, 0, 150))
    }

    @Test
    fun syncsBidirectionallyWithoutEchoLoop() {
        val tracker = VolumeSyncTracker(echoWindowMs = 600L)

        // Initial alignment: host at 50% (75/150), guest starts at 15/15 -> guest set to 8/15
        val initial = tracker.alignGuestToHostInitially(
            host = VolumeReading(75, 0, 150),
            guest = VolumeReading(15, 0, 15),
            nowMs = 1000L,
        )
        assertEquals(8, initial)

        // Observing guest at 8/15 shortly after does not bounce back to host
        assertNull(tracker.onGuestVolumeChanged(VolumeReading(8, 0, 15), 0, 150, nowMs = 1200L))

        // User raises host volume to 120/150 -> guest updates to 12/15
        assertEquals(12, tracker.onHostVolumeChanged(VolumeReading(120, 0, 150), 0, 15, nowMs = 2000L))
        assertNull(tracker.onGuestVolumeChanged(VolumeReading(12, 0, 15), 0, 150, nowMs = 2300L))

        // User lowers guest volume inside guest UI to 3/15 -> host updates to 30/150
        assertEquals(30, tracker.onGuestVolumeChanged(VolumeReading(3, 0, 15), 0, 150, nowMs = 3000L))
        // Observing host at 30/150 shortly after does not bounce back to guest
        assertNull(tracker.onHostVolumeChanged(VolumeReading(30, 0, 150), 0, 15, nowMs = 3200L))

        // Host muted (0/150) -> guest muted (0/15)
        assertEquals(0, tracker.onHostVolumeChanged(VolumeReading(0, 0, 150), 0, 15, nowMs = 4000L))
    }
}
