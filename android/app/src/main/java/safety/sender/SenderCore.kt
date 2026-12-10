package safety.sender

import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

data class SourceBinding(val eventId: UUID, val sourceId: UUID, val modality: Modality)
enum class DeliveryState { PENDING, DELIVERED, BLOCKED }

/** Stored rows contain metadata but NEVER credentials. Store adapters must preserve exact body bytes. */
data class QueueEntry(
    val seq: Long, val binding: SourceBinding, val requestId: UUID, val body: String, val digest: String,
    val state: DeliveryState = DeliveryState.PENDING, val attempts: Int = 0,
    val nextAttemptMs: Long = 0, val lastAttemptMs: Long? = null,
    val code: String = "queued", val receiptId: UUID? = null
) {
    override fun toString() = "QueueEntry(seq=$seq, state=$state, attempts=$attempts, code=$code)"
}

/**
 * One store per event, software-fixture namespace only in v0.15.
 * transaction MUST be exclusive across ALL workers, rollback on any thrown Throwable, atomic on commit,
 * non-reentrant and must not expose its mutable working list after return. A disk adapter must durably
 * commit before returning. IO occurs under this lock (bounded by TransportPort timeout).
 * No Android/durable implementation is supplied in this core-only stage.
 */
interface QueueStore {
    val eventId: UUID
    fun <T> transaction(block: (MutableList<QueueEntry>) -> T): T
    /** Adapters with compact receipt history override this atomically with their history lookup. */
    fun enqueue(binding: SourceBinding, requestId: UUID, body: String, digest: String): Long = transaction { rows ->
        require(binding.eventId == eventId && rows.none { it.binding.sourceId == binding.sourceId && it.binding != binding })
        val old = rows.find { it.binding.sourceId == binding.sourceId && it.requestId == requestId }
        if (old != null) {
            require(old.body == body && old.digest == digest) { "Request identity conflict" }; old.seq
        } else {
            require(rows.size < SenderCore.MAX_ROWS) { "Queue full; preserve existing records" }
            val seq = (rows.maxOfOrNull { it.seq } ?: 0) + 1
            rows.add(QueueEntry(seq, binding, requestId, body, digest)); seq
        }
    }
}

class DeviceCredential(val binding: SourceBinding, private val token: String, val expiresAtMs: Long? = null) {
    init {
        require(token.matches(Regex("sd1\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.[A-Za-z0-9_-]{43}")))
        require(expiresAtMs == null || expiresAtMs >= 0)
    }
    internal fun authorization() = "Device $token"
    override fun toString() = "DeviceCredential(redacted)"
}
fun interface CredentialProvider { fun current(binding: SourceBinding): DeviceCredential? }

/** Explicit local-development endpoint. Android emulator uses adb reverse, never a public host. */
class LocalEndpoint(base: String = "http://127.0.0.1:8080",allowRemoteTls:Boolean=false) {
    val base: String
    init {
        val uri = URI(base)
        require((uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1")) || (allowRemoteTls && uri.scheme=="https" && uri.host!=null && uri.host.matches(Regex("[a-zA-Z0-9.-]{1,253}"))))
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.rawPath in setOf("", "/") && (uri.port == -1 || uri.port in 1..65535))
        require(uri.rawAuthority == uri.host || uri.rawAuthority == "${uri.host}:${uri.port}")
        this.base = base.trimEnd('/')
    }
}
class SendRequest internal constructor(val url: String, val body: String, private val authorization: String) {
    val method = "POST"
    val timeoutMs = 6000
    val maxResponseBytes = 262144
    val followRedirects = false
    fun headers(): Map<String, String> = mapOf("Content-Type" to "application/json",
        "Authorization" to authorization, "X-Input-Origin" to "software_fixture")
    override fun toString() = "SendRequest(POST, software_fixture, redacted)"
}
/** Adapter must reject redirects/proxies/cookies, bound reads, strictly decode JSON object or return null.
 * Malformed JSON/oversized replies become null decodedBody, not success. IOException means unconfirmed.
 * InterruptedException/cancellation MUST escape to rollback, never turn into delivery.
 */
fun interface TransportPort { fun exchange(request: SendRequest): SendResponse }
class SendResponse(val status: Int, val decodedBody: Map<*, *>? = null, val retryAfter: String? = null) {
    override fun toString() = "SendResponse(status=$status, redacted)"
}
data class DeliveryDecision(val state: DeliveryState, val code: String, val receipt: UUID? = null, val delayMs: Long? = null)

object ReceiptPolicy {
    fun classify(row: QueueEntry, response: SendResponse): DeliveryDecision {
        val status = response.status
        if (status == 200 || status == 201) {
            val value = response.decodedBody
            val receipt = strictUuid(value?.get("id"))
            val source = value?.get("source") as? Map<*, *>
            if (receipt != null && value != null && value["request_id"] == row.requestId.toString() &&
                value["event_id"] == row.binding.eventId.toString() && source?.get("id") == row.binding.sourceId.toString())
                return DeliveryDecision(DeliveryState.DELIVERED, "acknowledged", receipt, 0)
            return DeliveryDecision(DeliveryState.PENDING, "invalid_receipt")
        }
        if (status == 410) return DeliveryDecision(DeliveryState.BLOCKED, "event_closed", delayMs = 0)
        if (status == 408 || status == 429 || status in 500..599) {
            // Delta-seconds only. Bound untrusted header length; huge valid integers still clamp safely.
            val header = response.retryAfter?.trim()?.takeIf { it.length <= 128 }
            val seconds = header?.toBigIntegerOrNull()?.max(BigInteger.ONE)?.min(BigInteger.valueOf(3600))?.toLong()
            return DeliveryDecision(DeliveryState.PENDING, "http_$status", delayMs = seconds?.times(1000))
        }
        return DeliveryDecision(DeliveryState.BLOCKED, "http_$status", delayMs = 0)
    }
    private fun strictUuid(value: Any?): UUID? {
        if (value !is String || !value.matches(Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))) return null
        return UUID.fromString(value)
    }
}

class SenderCore(
    private val store: QueueStore, private val credentials: CredentialProvider,
    private val transport: TransportPort, private val endpoint: LocalEndpoint = LocalEndpoint(),
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val MAX_ROWS = 1000
        const val MAX_ATTEMPTS = 10
        const val MAX_TIME_MS = 253402300799999L
        fun digest(binding: SourceBinding, requestId: UUID, body: String): String = MessageDigest.getInstance("SHA-256")
            .digest("${binding.eventId}\n${binding.sourceId}\n${binding.modality.wire}\n$requestId\n$body".toByteArray(Charsets.UTF_8))
            .joinToString("") { val n=it.toInt() and 255; "${"0123456789abcdef"[n ushr 4]}${"0123456789abcdef"[n and 15]}" }
    }
    fun enqueue(binding: SourceBinding, envelope: ObservationEnvelope): Long {
        require(binding.eventId == store.eventId && binding.modality == envelope.modality)
        val body = envelope.body()
        require(body.toByteArray(Charsets.UTF_8).size <= 32768)
        val hash = digest(binding, envelope.requestId, body)
        return store.enqueue(binding, envelope.requestId, body, hash)
    }
    fun snapshot(): List<QueueEntry> = store.transaction { it.toList() }

    /** Explicit operator resume after fixing the cause. Keeps total retry budget, ID/body/time unchanged. */
    fun resume(seq: Long) = store.transaction { rows ->
        val index = rows.indexOfFirst { it.seq == seq && it.state == DeliveryState.BLOCKED }
        require(index >= 0) { "Only blocked rows can resume" }
        require(rows[index].code != "event_closed") { "Closed event cannot resume" }
        rows[index] = rows[index].copy(state = DeliveryState.PENDING, nextAttemptMs = 0, code = "manual_resume")
    }

    fun closeEvent() = store.transaction { rows ->
        rows.indices.forEach { i -> if(rows[i].state!=DeliveryState.DELIVERED)
            rows[i]=rows[i].copy(state=DeliveryState.BLOCKED,code="event_closed",nextAttemptMs=0) }
    }

    /** Known offline: no IO, no consumed attempts. Sensor disconnect is an envelope, NOT network offline. */
    fun flush(online: Boolean, limit: Int = 20): List<QueueEntry> {
        require(limit in 1..100)
        if (!online) return emptyList()
        val results = mutableListOf<QueueEntry>()
        repeat(limit) {
            val result = store.transaction { rows ->
                val now = nowMs(); require(now in 0..MAX_TIME_MS)
                val row = rows.sortedBy { it.seq }.firstOrNull { q ->
                    q.state == DeliveryState.PENDING && (q.nextAttemptMs <= now ||
                        (q.lastAttemptMs != null && now < q.lastAttemptMs)) &&
                        rows.none { p -> p.binding.sourceId == q.binding.sourceId && p.seq < q.seq && p.state != DeliveryState.DELIVERED }
                } ?: return@transaction null
                val decision = if (row.binding.eventId != store.eventId || row.digest != digest(row.binding, row.requestId, row.body)) {
                    DeliveryDecision(DeliveryState.BLOCKED, "local_integrity", delayMs = 0)
                } else {
                    val credential = credentials.current(row.binding)
                    when {
                        credential == null -> DeliveryDecision(DeliveryState.BLOCKED, "credential_missing", delayMs = 0)
                        credential.binding != row.binding -> DeliveryDecision(DeliveryState.BLOCKED, "credential_scope", delayMs = 0)
                        credential.expiresAtMs != null && credential.expiresAtMs <= now -> DeliveryDecision(DeliveryState.BLOCKED, "credential_expired", delayMs = 0)
                        else -> {
                            val url = "${endpoint.base}/api/device/events/${row.binding.eventId}/sources/${row.binding.sourceId}/observations/"
                            try { ReceiptPolicy.classify(row, transport.exchange(SendRequest(url, row.body, credential.authorization()))) }
                            catch (e: IOException) {
                                if (Thread.currentThread().isInterrupted) throw e
                                DeliveryDecision(DeliveryState.PENDING, "network_unconfirmed")
                            }
                        }
                    }
                }
                val attempts = row.attempts + 1
                val exhausted = decision.state == DeliveryState.PENDING && attempts >= MAX_ATTEMPTS
                val delay = decision.delayMs ?: minOf(60000L, (1L shl minOf(attempts, 6)) * 1000)
                val next = row.copy(state = if (exhausted) DeliveryState.BLOCKED else decision.state,
                    attempts = attempts, nextAttemptMs = minOf(MAX_TIME_MS, now + delay), lastAttemptMs = now,
                    code = if (exhausted) "retry_exhausted" else decision.code, receiptId = decision.receipt)
                rows[rows.indexOfFirst { it.seq == row.seq }] = next
                next
            } ?: return results
            results.add(result)
        }
        return results
    }
}
