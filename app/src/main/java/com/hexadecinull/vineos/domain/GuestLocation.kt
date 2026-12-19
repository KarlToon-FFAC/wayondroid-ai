package com.hexadecinull.vineos.domain

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.hexadecinull.vineos.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One resumed display at a time. Never persist a fix or include it in diagnostics. */
internal object GuestLocation {
    private val gate = Mutex()

    @SuppressLint("MissingPermission")
    private fun fixes(manager: LocationManager, fine: Boolean) = callbackFlow<Location> {
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) { trySend(location) }
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            @Deprecated("Legacy Android")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        var registered = false
        for (name in listOf("fused", "network", "gps")) {
            if (name == "gps" && !fine) continue
            try {
                if (name !in manager.allProviders) continue
                manager.requestLocationUpdates(name, 3000L, 0f, listener, Looper.getMainLooper())
                registered = true
                manager.getLastKnownLocation(name)?.let { trySend(it) }
            } catch (_: SecurityException) {
                // Permission may have been revoked, or this provider may require fine access.
            } catch (_: IllegalArgumentException) {
                // Some devices do not expose a fused provider.
            }
        }
        if (!registered) close()
        awaitClose { runCatching { manager.removeUpdates(listener) } }
    }.conflate()

    suspend fun share(context: Context, send: suspend (String, String, String, String) -> String) {
        if (!context.getSharedPreferences("guest_location", 0).getBoolean("enabled", false)) return
        fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!fine && !granted(Manifest.permission.ACCESS_COARSE_LOCATION)) return
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        fun notice(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()
        if (android.os.Build.VERSION.SDK_INT >= 28 && !manager.isLocationEnabled) {
            notice(R.string.location_host_off)
            return
        }
        val script = withContext(Dispatchers.IO) {
            context.assets.open("guest-location.sh").bufferedReader().use { it.readText().replace("\r", "") }
        }
        gate.withLock {
            var attempted = false
            var ready = false
            var last = 0L
            var warned = false
            try {
                fixes(manager, fine).collect { fix ->
                    val age = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
                    if (age !in 0L..30_000_000_000L || fix.elapsedRealtimeNanos <= last ||
                        fix.latitude !in -90.0..90.0 || fix.longitude !in -180.0..180.0 ||
                        !fix.hasAccuracy() || !fix.accuracy.isFinite() || fix.accuracy < 0f) return@collect
                    last = fix.elapsedRealtimeNanos
                    attempted = true
                    val result = send(script, if (ready) "update" else "start",
                        "${fix.latitude},${fix.longitude}", fix.accuracy.coerceAtLeast(1f).toString())
                    ready = result == "ok"
                    if (!ready && !warned) {
                        notice(if (result == "off") R.string.location_guest_off else R.string.location_failed)
                        warned = true
                    }
                    delay(if (ready) 2500L else 6000L)
                }
                if (!attempted) notice(R.string.location_failed)
            } finally {
                if (attempted) withContext(NonCancellable) { send(script, "stop", "", "") }
            }
        }
    }
}
