package safety.media
import safety.sender.SourceBinding
import safety.sender.Modality
import java.util.UUID
object MediaCapacityChecks {
    @JvmStatic fun main(args:Array<String>) {
        val binding=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
        val raw="""{"protocol":"media-capacity-v056","event_id":"${binding.eventId}","source_id":"${binding.sourceId}","retained_bytes":100,"retained_packets":1,"source_limit_bytes":134217728,"warning_bytes":106954752,"remaining_bytes":134217628,"level":"NORMAL","new_capture_allowed":true,"event_closed":false,"automatic_deletion":false,"terminal_reserve_max_bytes":3100000}"""
        check(MediaCapacity.parse(raw.toByteArray(),binding).retained==100L);var checks=1
        for(bad in listOf(raw.replace(binding.sourceId.toString(),UUID.randomUUID().toString()),raw.replace(binding.eventId.toString(),UUID.randomUUID().toString()),raw.replace("\"retained_bytes\":100","\"retained_bytes\":100.1"),raw.replace("\"retained_packets\":1","\"retained_packets\":-1"),raw.replace("134217628","999999999"),raw.replace("\"event_closed\":false","\"event_closed\":true"),raw.replace("\"automatic_deletion\":false","\"automatic_deletion\":true"),raw.replace("\"level\":\"NORMAL\"","\"level\":\"BLOCKED\""),raw.replace("\"retained_bytes\":100","\"retained_bytes\":100,\"retained_bytes\":100"),raw+" {}")) {
            check(runCatching{MediaCapacity.parse(bad.toByteArray(),binding)}.isFailure);checks++
        }
        val larger=raw.replace("134217728","1073741824").replace("106954752","855638016")
        check(MediaCapacity.parse(larger.toByteArray(),binding).limit==1073741824L);checks++
        for(invalid in listOf(raw.replace("106954752","134217729"),raw.replace("134217628","134217629"))){
            check(runCatching{MediaCapacity.parse(invalid.toByteArray(),binding)}.isFailure);checks++
        }
        println("MediaCapacityChecks passed: $checks")
    }
}
