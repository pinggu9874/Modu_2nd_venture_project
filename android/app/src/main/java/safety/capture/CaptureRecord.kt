package safety.capture

import java.util.UUID

/** Project contract v0.9. All exported records are explicitly software fixtures. */
sealed class CaptureClock {
    data class UnixMillis(val value: Long) : CaptureClock() {
        init { require(value in 0..253402300799999L) }
    }
    data class ElapsedNanos(val value: Long) : CaptureClock() { init { require(value >= 0) } }
    data object Unknown : CaptureClock()
    fun json(): String = when (this) {
        is UnixMillis -> "{\"kind\":\"unix_ms\",\"value\":$value}"
        is ElapsedNanos -> "{\"kind\":\"elapsed_realtime_ns\",\"value\":$value}"
        Unknown -> "{\"kind\":\"unknown\",\"value\":null}"
    }
}

enum class CaptureFailure(val wire: String) {
    PERMISSION_DENIED("permission_denied"), DISCONNECTED("disconnected"),
    SENSOR_UNAVAILABLE("sensor_unavailable"), CAPTURE_FAILED("capture_failed")
}
enum class MediaKind(val wire: String) { AUDIO("audio"), VIDEO("video") }

data class LocationFix(val latitude: Double, val longitude: Double, val accuracyMeters: Double?, val clock: CaptureClock) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
        require(accuracyMeters == null || accuracyMeters.isFinite() && accuracyMeters in 0.0..100000.0)
    }
}
data class MediaArtifact(val id: UUID, val durationMillis: Int) {
    init { require(durationMillis in 0..60000) }
}

class CaptureRecord private constructor(
    val sampleId: UUID, val provider: String, val modality: String,
    val state: String, val clock: CaptureClock, private val payloadJson: String
) {
    // Dynamic strings are UUIDs or closed enum/constants; no student text, path or raw media.
    fun toJson(): String = "{\"adapter_version\":\"1.0\",\"fixture_only\":true," +
        "\"provider\":\"$provider\",\"sample_id\":\"$sampleId\",\"modality\":\"$modality\"," +
        "\"state\":\"$state\",\"clock\":${clock.json()},\"data\":$payloadJson}"

    companion object {
        fun locationFixture(id: UUID, permissionGranted: Boolean, fix: LocationFix?, failure: CaptureFailure? = null): CaptureRecord {
            val problem = if (!permissionGranted) CaptureFailure.PERMISSION_DENIED else failure
            if (problem != null) return CaptureRecord(id,"android_location","location",problem.wire,CaptureClock.Unknown,"null")
            if (fix == null) return CaptureRecord(id,"android_location","location","no_sample",CaptureClock.Unknown,"null")
            return CaptureRecord(id,"android_location","location","sample",fix.clock,
                "{\"latitude\":${fix.latitude},\"longitude\":${fix.longitude},\"accuracy_m\":${fix.accuracyMeters}}")
        }
        fun mediaFixture(id: UUID, kind: MediaKind, permissionGranted: Boolean, artifact: MediaArtifact?,
                         clock: CaptureClock, failure: CaptureFailure? = null): CaptureRecord {
            val problem = if (!permissionGranted) CaptureFailure.PERMISSION_DENIED else failure
            if (problem != null) return CaptureRecord(id,"meta_dat",kind.wire,problem.wire,CaptureClock.Unknown,"null")
            if (artifact == null) return CaptureRecord(id,"meta_dat",kind.wire,"no_sample",CaptureClock.Unknown,"null")
            return CaptureRecord(id,"meta_dat",kind.wire,"sample",clock,
                "{\"artifact_id\":\"${artifact.id}\",\"duration_ms\":${artifact.durationMillis}}")
        }
    }
}
