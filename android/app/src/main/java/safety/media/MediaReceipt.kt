package safety.media
import safety.sender.http.StrictReceiptJson
import safety.sender.SourceBinding
import java.math.BigDecimal
import java.util.UUID
object MediaReceipt {
    fun matches(raw:ByteArray,binding:SourceBinding,packet:MediaPacket,bytes:ByteArray):Boolean=runCatching {
        val v=StrictReceiptJson.decode(raw) ?: return false
        fun number(name:String,n:Long)=(v[name] as? BigDecimal)?.toBigIntegerExact()==java.math.BigInteger.valueOf(n)
        check(v["protocol"]=="SSV1" && v["event_id"]==binding.eventId.toString() && v["source_id"]==binding.sourceId.toString() && v["stream_id"]==packet.stream.toString())
        check(number("sequence",packet.sequence) && number("bytes",bytes.size.toLong()) && number("frames",packet.frames.size.toLong()))
        check(v["sha256"]==MediaPacket.digest(bytes) && v["terminal"]==packet.terminal && v["created"] is Boolean)
        UUID.fromString(v["id"] as String);true
    }.getOrDefault(false)
}
