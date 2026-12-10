package safety.sender

import java.time.OffsetDateTime
import java.util.UUID

enum class Modality(val wire: String) { LOCATION("location"), AUDIO("audio"), VIDEO("video") }
enum class ObservationStatus(val wire: String) { OBSERVED("observed"), MISSING("missing"), ERROR("error") }
enum class InputError(val wire: String) {
    NONE(""), PERMISSION_DENIED("permission_denied"), DISCONNECTED("disconnected"),
    SENSOR_UNAVAILABLE("sensor_unavailable"), CAPTURE_FAILED("capture_failed"), UNKNOWN("unknown")
}
sealed class Payload {
    abstract fun json(): String
    data class Location(val latitude: Double, val longitude: Double, val accuracyM: Double) : Payload() {
        init {
            require(latitude.isFinite() && latitude in -90.0..90.0)
            require(longitude.isFinite() && longitude in -180.0..180.0)
            require(accuracyM.isFinite() && accuracyM in 0.0..100000.0)
        }
        override fun json() = "{\"accuracy_m\":$accuracyM,\"latitude\":$latitude,\"longitude\":$longitude}"
        override fun toString() = "Location(redacted)"
    }
    data class Media(val artifactId: UUID, val durationMs: Int) : Payload() {
        init { require(durationMs in 0..60000) }
        override fun json() = "{\"artifact_id\":\"$artifactId\",\"duration_ms\":$durationMs}"
    }
}

/** Immutable wire envelope. Capture time is never replaced with send time. No raw media/text fields. */
data class ObservationEnvelope(
    val requestId: UUID, val modality: Modality, val observedAt: String?,
    val status: ObservationStatus, val payload: Payload?,
    val error: InputError = InputError.NONE, val sourceConfidence: Double? = null
) {
    init {
        if (observedAt != null) {
            require(observedAt.length <= 40 && observedAt.matches(Regex("[0-9TtZz:+.\\-]+")))
            val parsed = try { OffsetDateTime.parse(observedAt) } catch (e: java.time.DateTimeException) { null }
            require(parsed != null && parsed.year in 1..9999)
        }
        require((status == ObservationStatus.ERROR) == (error != InputError.NONE))
        require(sourceConfidence == null || sourceConfidence.isFinite() && sourceConfidence in 0.0..1.0)
        if (status != ObservationStatus.OBSERVED) require(payload == null && sourceConfidence == null)
        else require(if (modality == Modality.LOCATION) payload is Payload.Location else payload is Payload.Media)
    }
    fun body(): String = "{\"error_code\":\"${error.wire}\",\"observed_at\":" +
        (observedAt?.let { "\"$it\"" } ?: "null") + ",\"payload\":${payload?.json() ?: "null"}," +
        "\"request_id\":\"$requestId\",\"schema_version\":\"1.0\",\"source_confidence\":$sourceConfidence," +
        "\"status\":\"${status.wire}\"}"
    override fun toString() = "ObservationEnvelope($requestId, ${status.wire}, redacted)"
}
