package com.hexadecinull.vineos.input

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.hexadecinull.vineos.voice.VoiceBridge

/**
 * Activity-side glue for the dual volume-key shortcut.
 *
 * Feeds key events to [VolumeChordDetector], which captures both volume keys from their first ACTION_DOWN so
 * the system never handles them or shows its volume panel. Lone presses are replayed here through
 * [AudioManager.adjustSuggestedStreamVolume] (with the volume UI), exactly as the system would have done, once
 * the chord window shows that no second key is coming. A chord toggles the embedded AgentOS voice session
 * through [VoiceBridge].
 */
class VolumeKeyShortcut(
    context: Context,
    private val detector: VolumeChordDetector = VolumeChordDetector(),
    private val toggleVoiceMode: () -> Boolean = { VoiceBridge.toggleVoice(context.applicationContext) },
    private val adjustVolume: ((direction: Int) -> Unit)? = null,
) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private var snapshot: Map<Int, Int>? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val chordWindowElapsed = Runnable {
        apply(detector.onChordWindowElapsed(SystemClock.uptimeMillis()))
    }

    @Volatile
    var enabled: Boolean = true
        set(value) {
            val changed = field != value
            field = value
            if (changed) reset()
        }

    /** Returns true when the event was captured by the shortcut and must not reach the system. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val isVolume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!enabled) return false
        if (!isVolume) return false
        val decision = detector.onKey(event.keyCode, event.action, event.repeatCount, event.downTime)
        if (decision.captureVolume) snapshot = capture()
        apply(decision)
        if (decision.toggle && decision.restoreVolume) restore()
        if (decision.toggle) {
            val delivered = runCatching { toggleVoiceMode() }.getOrDefault(false)
            Log.i(TAG, "dual volume chord: voice toggle delivered=$delivered")
        }
        return decision.consume
    }

    private fun apply(decision: VolumeChordDetector.Decision) {
        if (decision.cancelTimer) handler.removeCallbacks(chordWindowElapsed)
        decision.armTimerMs?.let {
            handler.removeCallbacks(chordWindowElapsed)
            handler.postDelayed(chordWindowElapsed, it)
        }
        if (decision.replaySteps != 0) replay(decision.replaySteps)
    }

    private fun replay(steps: Int) {
        val direction = if (steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        repeat(kotlin.math.abs(steps)) {
            val custom = adjustVolume
            if (custom != null) {
                custom(direction)
            } else {
                runCatching {
                    audio?.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
                }
            }
        }
    }

    fun reset() {
        handler.removeCallbacks(chordWindowElapsed)
        val pending = detector.reset()
        if (pending != 0 && enabled) replay(pending)
        snapshot = null
    }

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
