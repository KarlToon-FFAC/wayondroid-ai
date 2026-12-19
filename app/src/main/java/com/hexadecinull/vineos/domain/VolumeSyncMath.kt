package com.hexadecinull.vineos.domain

import kotlin.math.roundToInt

data class VolumeReading(val current: Int, val min: Int, val max: Int)

object VolumeSyncMath {
    private val GUEST_VOLUME_REGEX = Regex(
        """volume\s+is\s+(\d+)\s+in\s+range\s+\[(\d+)\.\.(\d+)]""",
        RegexOption.IGNORE_CASE,
    )

    fun parseGuestVolumeOutput(output: String): VolumeReading? {
        val match = GUEST_VOLUME_REGEX.find(output) ?: return null
        val current = match.groupValues[1].toIntOrNull() ?: return null
        val min = match.groupValues[2].toIntOrNull() ?: return null
        val max = match.groupValues[3].toIntOrNull() ?: return null
        if (max < min) return null
        return VolumeReading(current.coerceIn(min, max), min, max)
    }

    fun mapVolume(source: Int, sourceMin: Int, sourceMax: Int, targetMin: Int, targetMax: Int): Int {
        if (targetMax <= targetMin) return targetMin
        if (sourceMax <= sourceMin) return targetMin
        val clamped = source.coerceIn(sourceMin, sourceMax)
        if (clamped == sourceMin) return targetMin
        if (clamped == sourceMax) return targetMax
        val ratio = (clamped - sourceMin).toDouble() / (sourceMax - sourceMin).toDouble()
        return (targetMin + ratio * (targetMax - targetMin)).roundToInt().coerceIn(targetMin, targetMax)
    }
}

class VolumeSyncTracker(private val echoWindowMs: Long = 600L) {
    private var lastHostVol: Int? = null
    private var lastGuestVol: Int? = null
    private var expectedHostVol: Int? = null
    private var expectedGuestVol: Int? = null
    private var suppressHostUntilMs: Long = 0L
    private var suppressGuestUntilMs: Long = 0L

    fun alignGuestToHostInitially(host: VolumeReading, guest: VolumeReading, nowMs: Long): Int? {
        lastHostVol = host.current
        val targetGuest = VolumeSyncMath.mapVolume(host.current, host.min, host.max, guest.min, guest.max)
        if (targetGuest == guest.current) {
            lastGuestVol = guest.current
            return null
        }
        lastGuestVol = targetGuest
        expectedGuestVol = targetGuest
        suppressGuestUntilMs = nowMs + echoWindowMs
        return targetGuest
    }

    fun onHostVolumeChanged(host: VolumeReading, guestMin: Int, guestMax: Int, nowMs: Long): Int? {
        if (nowMs < suppressHostUntilMs && expectedHostVol == host.current) {
            lastHostVol = host.current
            expectedHostVol = null
            return null
        }
        if (lastHostVol == host.current) return null
        lastHostVol = host.current
        val targetGuest = VolumeSyncMath.mapVolume(host.current, host.min, host.max, guestMin, guestMax)
        if (lastGuestVol == targetGuest) return null
        lastGuestVol = targetGuest
        expectedGuestVol = targetGuest
        suppressGuestUntilMs = nowMs + echoWindowMs
        return targetGuest
    }

    fun onGuestVolumeChanged(guest: VolumeReading, hostMin: Int, hostMax: Int, nowMs: Long): Int? {
        if (nowMs < suppressGuestUntilMs && expectedGuestVol == guest.current) {
            lastGuestVol = guest.current
            expectedGuestVol = null
            return null
        }
        if (lastGuestVol == guest.current) return null
        lastGuestVol = guest.current
        val targetHost = VolumeSyncMath.mapVolume(guest.current, guest.min, guest.max, hostMin, hostMax)
        if (lastHostVol == targetHost) return null
        lastHostVol = targetHost
        expectedHostVol = targetHost
        suppressHostUntilMs = nowMs + echoWindowMs
        return targetHost
    }
}
