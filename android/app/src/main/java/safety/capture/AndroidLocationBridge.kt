package safety.capture

import android.location.Location
import java.util.UUID

/** Compile-checked Android boundary. The caller obtains permissions/location; no sensor is started here. */
object AndroidLocationBridge {
    fun softwareFixture(id: UUID, permissionGranted: Boolean, location: Location?, utcTimeKnown: Boolean): CaptureRecord {
        // Never read a stale Location when permission is denied.
        if (!permissionGranted || location == null)
            return CaptureRecord.locationFixture(id,permissionGranted,null)
        val clock = if (utcTimeKnown) CaptureClock.UnixMillis(location.time)
                    else CaptureClock.ElapsedNanos(location.elapsedRealtimeNanos)
        val fix = LocationFix(location.latitude,location.longitude,
            if (location.hasAccuracy()) location.accuracy.toDouble() else null,clock)
        return CaptureRecord.locationFixture(id,true,fix)
    }
}
