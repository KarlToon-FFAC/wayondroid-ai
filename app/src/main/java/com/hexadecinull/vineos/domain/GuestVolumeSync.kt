package com.hexadecinull.vineos.domain

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class GuestVolumeSync(
    private val context: Context,
    private val vmManager: VineVMManager,
    private val instanceId: String,
    private val scope: CoroutineScope,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val tracker = VolumeSyncTracker()
    private val syncLock = Mutex()
    private var guestMin = 0
    private var guestMax = 15
    private var pollJob: Job? = null
    private var hostPushJob: Job? = null
    private var started = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, AudioManager.STREAM_MUSIC)
                ?: AudioManager.STREAM_MUSIC
            if (stream == AudioManager.STREAM_MUSIC) scheduleHostToGuest()
        }
    }

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scheduleHostToGuest()
        }
    }

    fun start() {
        if (started || audioManager == null) return
        started = true
        val filter = IntentFilter().apply {
            addAction(ACTION_VOLUME_CHANGED)
            addAction(ACTION_STREAM_MUTE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        runCatching {
            context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        }
        pollJob = scope.launch(Dispatchers.IO) {
            initialSync()
            while (isActive) {
                delay(GUEST_POLL_MS)
                syncGuestToHostOnce()
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        hostPushJob?.cancel()
        hostPushJob = null
        pollJob?.cancel()
        pollJob = null
        runCatching { context.unregisterReceiver(receiver) }
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
    }

    private fun readHostVolume(): VolumeReading? {
        val am = audioManager ?: return null
        val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(min)
        val current = if (am.isStreamMute(AudioManager.STREAM_MUSIC)) min else am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return VolumeReading(current.coerceIn(min, max), min, max)
    }

    private suspend fun initialSync() {
        val host = readHostVolume() ?: return
        val guest = vmManager.readGuestMediaVolume(instanceId) ?: return
        val targetGuest = syncLock.withLock {
            guestMin = guest.min
            guestMax = guest.max
            tracker.alignGuestToHostInitially(host, guest, SystemClock.elapsedRealtime())
        }
        if (targetGuest != null) {
            vmManager.setGuestMediaVolume(instanceId, targetGuest)
        }
    }

    private fun scheduleHostToGuest() {
        if (!started) return
        hostPushJob?.cancel()
        hostPushJob = scope.launch(Dispatchers.IO) {
            delay(HOST_DEBOUNCE_MS)
            val host = readHostVolume() ?: return@launch
            val targetGuest = syncLock.withLock {
                tracker.onHostVolumeChanged(host, guestMin, guestMax, SystemClock.elapsedRealtime())
            }
            if (targetGuest != null) {
                vmManager.setGuestMediaVolume(instanceId, targetGuest)
            }
        }
    }

    private suspend fun syncGuestToHostOnce() {
        val am = audioManager ?: return
        val host = readHostVolume() ?: return
        val guest = vmManager.readGuestMediaVolume(instanceId) ?: return
        val targetHost = syncLock.withLock {
            guestMin = guest.min
            guestMax = guest.max
            tracker.onGuestVolumeChanged(guest, host.min, host.max, SystemClock.elapsedRealtime())
        }
        if (targetHost != null) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetHost, 0) }
        }
    }

    companion object {
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val HOST_DEBOUNCE_MS = 60L
        private const val GUEST_POLL_MS = 1000L
    }
}
