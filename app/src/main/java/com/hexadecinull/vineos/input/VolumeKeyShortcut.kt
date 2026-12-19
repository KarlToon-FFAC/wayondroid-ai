package com.hexadecinull.vineos.input

import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.view.KeyEvent
import com.hexadecinull.vineos.voice.VoiceBridge

/**
 * Activity-side glue for the dual volume-key shortcut: feeds key events to [VolumeChordDetector], keeps a
 * snapshot of the host volume streams so a chord can undo the step the first key applied, and toggles the
 * embedded AgentOS voice session through [VoiceBridge].
 */
class VolumeKeyShortcut(
    context: Context,
    private val detector: VolumeChordDetector = VolumeChordDetector(),
    private val toggleVoiceMode: () -> Boolean = { VoiceBridge.toggleVoice(context.applicationContext) },
) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private var snapshot: Map<Int, Int>? = null

    @Volatile
    var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                detector.reset()
                snapshot = null
            }
        }

    /** Returns true when the event was consumed by a chord. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!enabled) return false
        val decision = detector.onKey(event.keyCode, event.action, event.repeatCount)
        if (decision.captureVolume) snapshot = capture()
        if (decision.restoreVolume) restore()
        if (decision.toggle) {
            val delivered = runCatching { toggleVoiceMode() }.getOrDefault(false)
            Log.i(TAG, "dual volume chord: voice toggle delivered=$delivered")
        }
        if (event.action == KeyEvent.ACTION_UP &&
            !detector.isChordActive &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            snapshot = null
        }
        return decision.consume
    }

    fun reset() = detector.reset()

    private fun capture(): Map<Int, Int>? {
        val am = audio ?: return null
        return STREAMS.toList().mapNotNull { stream ->
            runCatching { stream to am.getStreamVolume(stream) }.getOrNull()
        }.toMap()
    }

    private fun restore() {
        val am = audio ?: return
        val saved = snapshot ?: return
        for ((stream, volume) in saved) {
            runCatching {
                if (am.getStreamVolume(stream) != volume) am.setStreamVolume(stream, volume, 0)
            }
        }
    }

    companion object {
        private const val TAG = "VolumeKeyShortcut"
        private val STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_RING,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_ALARM,
            AudioManager.STREAM_VOICE_CALL,
        )
    }
}
