package safety.media
import safety.sender.SourceBinding
import safety.sender.http.StrictReceiptJson
import java.math.BigDecimal
data class MediaCapacity(val retained:Long,val packets:Long,val remaining:Long,val level:String,val newCapture:Boolean,val closed:Boolean,val limit:Long) {
    fun message()="서버 영상: $retained 바이트 / 기기 한도 ${limit} 바이트 · $packets 조각\n남은 영상 공간 $remaining 바이트 · $level · "+if(closed)"행사 종료" else if(newCapture)"새 영상 접수 가능" else "새 영상 차단"
    companion object {
        fun parse(raw:ByteArray,binding:SourceBinding):MediaCapacity {
            require(raw.size<=4096);val v=StrictReceiptJson.decode(raw) ?: error("capacity_invalid")
            check(v["protocol"]=="media-capacity-v056" && v["source_id"]==binding.sourceId.toString() && v["event_id"]==binding.eventId.toString())
            fun number(n:String):Long {val x=(v[n] as? BigDecimal)?.longValueExact() ?: error("capacity_invalid");check(x>=0);return x}
            val limit=number("source_limit_bytes");check(limit>0 && number("warning_bytes") in 0..limit && v["automatic_deletion"]==false)
            val level=v["level"] as String;check(level in setOf("NORMAL","WARNING","BLOCKED"))
            val allowed=v["new_capture_allowed"] as Boolean;val closed=v["event_closed"] as Boolean
            check(!(allowed && (closed || level=="BLOCKED")))
            val remaining=number("remaining_bytes");check(remaining<=(limit-number("retained_bytes")).coerceAtLeast(0))
            return MediaCapacity(number("retained_bytes"),number("retained_packets"),remaining,level,allowed,closed,limit)
        }
    }
}
