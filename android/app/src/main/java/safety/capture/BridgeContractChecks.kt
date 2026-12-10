package safety.capture

import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.camera.types.StreamState
import java.io.File
import java.util.UUID

/** JVM contract runner. It never instantiates Android Location or starts a DAT session. */
object BridgeContractChecks {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 1)
        val output=File(args[0]); output.mkdirs()
        val checks=mutableListOf<String>()
        fun verify(name:String, condition:Boolean) { check(condition) { name }; checks.add(name) }
        fun rejected(name:String, action:()->Unit) {
            var rejected=false
            try { action() } catch (_:IllegalArgumentException) { rejected=true }
            verify(name,rejected)
        }
        val id=UUID.fromString("70471054-a34c-453c-b3c6-d3af4674e223")
        val fix=LocationFix(0.0,0.0,25.0,CaptureClock.UnixMillis(1792700000123))
        val location=CaptureRecord.locationFixture(id,true,fix)
        verify("sample UUID retained",location.sampleId==id)
        verify("serialization deterministic",location.toJson()==location.toJson())
        verify("fixture origin mandatory",location.toJson().contains("\"fixture_only\":true"))
        verify("UTC milliseconds retained",location.toJson().contains("1792700000123"))
        verify("accuracy stays metres",location.toJson().contains("\"accuracy_m\":25.0"))
        val denied=CaptureRecord.locationFixture(UUID.randomUUID(),false,fix)
        verify("permission denial discards stale fix",denied.state=="permission_denied"&&denied.toJson().contains("\"data\":null"))
        val missing=CaptureRecord.locationFixture(UUID.randomUUID(),true,null)
        verify("missing does not create coordinates",missing.state=="no_sample"&&missing.clock==CaptureClock.Unknown)
        val noAccuracy=CaptureRecord.locationFixture(UUID.randomUUID(),true,fix.copy(accuracyMeters=null))
        verify("unknown accuracy remains null",noAccuracy.toJson().contains("\"accuracy_m\":null"))
        val elapsed=CaptureRecord.locationFixture(UUID.randomUUID(),true,fix.copy(clock=CaptureClock.ElapsedNanos(123456)))
        verify("monotonic clock not converted to UTC",elapsed.toJson().contains("elapsed_realtime_ns"))
        rejected("negative UTC rejected") { CaptureClock.UnixMillis(-1) }
        rejected("UTC beyond Python contract rejected") { CaptureClock.UnixMillis(253402300800000) }
        rejected("negative elapsed rejected") { CaptureClock.ElapsedNanos(-1) }
        rejected("nonfinite coordinate rejected") { fix.copy(latitude=Double.NaN) }
        rejected("out of range coordinate rejected") { fix.copy(longitude=181.0) }
        rejected("negative accuracy rejected") { fix.copy(accuracyMeters=-1.0) }
        rejected("excess duration rejected") { MediaArtifact(UUID.randomUUID(),60001) }
        val artifact=MediaArtifact(UUID.randomUUID(),500)
        val records=mutableListOf(location,denied,missing,noAccuracy,elapsed)
        for (failure in CaptureFailure.entries) {
            val r=CaptureRecord.locationFixture(UUID.randomUUID(),true,fix,failure)
            verify("explicit failure ${failure.wire}",r.state==failure.wire&&r.toJson().contains("\"data\":null"));records.add(r)
        }
        for (stream in StreamState.entries) {
            val r=MetaCameraBridge.softwareFixture(UUID.randomUUID(),PermissionStatus.Granted,stream,artifact,CaptureClock.Unknown)
            val expected=when(stream) {StreamState.STREAMING->"sample";StreamState.CLOSED,StreamState.STOPPED->"disconnected";else->"no_sample"}
            verify("SDK stream $stream",r.state==expected);records.add(r)
        }
        val noFrame=MetaCameraBridge.softwareFixture(UUID.randomUUID(),PermissionStatus.Granted,StreamState.STREAMING,null,CaptureClock.Unknown)
        verify("streaming without artifact is missing",noFrame.state=="no_sample");records.add(noFrame)
        val metaDenied=MetaCameraBridge.softwareFixture(UUID.randomUUID(),PermissionStatus.Denied,StreamState.STREAMING,artifact,CaptureClock.Unknown)
        verify("SDK denied beats streaming",metaDenied.state=="permission_denied");records.add(metaDenied)
        val audio=CaptureRecord.mediaFixture(UUID.randomUUID(),MediaKind.AUDIO,true,artifact,CaptureClock.Unknown)
        verify("audio is metadata only",audio.toJson().contains("artifact_id")&&!audio.toJson().contains("base64"));records.add(audio)
        output.resolve("kotlin-captures.jsonl").writeText(records.joinToString("\n",postfix="\n") { it.toJson() })
        output.resolve("jvm-checks.json").writeText("{\"success\":true,\"checks\":["+checks.joinToString(",") { "{\"name\":\"$it\",\"pass\":true}" }+"]}\n")
        println("Bridge JVM checks passed: ${checks.size}; software records: ${records.size}")
    }
}
