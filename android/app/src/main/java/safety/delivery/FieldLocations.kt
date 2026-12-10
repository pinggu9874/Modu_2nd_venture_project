package safety.delivery

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor

/** All calls are serialized on the foreground location service's sensor thread. */
class FieldLocations(private val manager: LocationManager, private val looper: Looper) : LocationListener {
    private var lastFixNanos = Long.MIN_VALUE
    private val handler = Handler(looper)
    private val executor = Executor { task -> handler.post(task) }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val providers = manager.getProviders(true)
        val wanted = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        var listening = false
        for (provider in wanted.filter { it in providers }) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val request = LocationRequest.Builder(3000L)
                        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateIntervalMillis(3000L)
                        .setMaxUpdateDelayMillis(0L)
                        .build()
                    manager.requestLocationUpdates(provider, request, executor, this)
                } else {
                    manager.requestLocationUpdates(provider, 3000L, 0f, this, looper)
                }
                listening = true
            } catch (_: IllegalArgumentException) {
                // The provider can disappear between enumeration and registration.
            }
        }
        return listening
    }

    fun stop() {
        manager.removeUpdates(this)
        lastFixNanos = Long.MIN_VALUE
    }

    override fun onLocationChanged(fix: Location) {
        if (!fix.hasAccuracy() || fix.elapsedRealtimeNanos <= lastFixNanos) return
        val ageNanos = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (fix.elapsedRealtimeNanos <= 0L || ageNanos < 0L) return
        // GNSS UTC and device wall time need not agree. Map the actual fix's monotonic
        // timestamp onto the phone clock used by the other channels. A cached fix keeps its age.
        val measuredWallMs = System.currentTimeMillis() - ageNanos / 1_000_000L
        lastFixNanos = fix.elapsedRealtimeNanos
        FieldRuntime.location(fix.latitude, fix.longitude, fix.accuracy.toDouble(), measuredWallMs)
    }
}
