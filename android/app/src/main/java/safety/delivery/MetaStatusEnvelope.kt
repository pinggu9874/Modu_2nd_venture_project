package safety.delivery
import safety.sender.*
import safety.sender.http.StrictReceiptJson
import java.util.UUID

/** One conversion for ingestion and ACK pruning. Unknown format/context never becomes disposable. */
object MetaStatusEnvelope {
    fun parse(raw:String,binding:SourceBinding):ObservationEnvelope {
        val j=StrictReceiptJson.decode(raw.toByteArray(Charsets.UTF_8)) ?: error("invalid fixture")
        require(j.keys==setOf("adapter_version","fixture_only","provider","sample_id","modality","state","clock","data"))
        require(j["fixture_only"]==true && j["provider"]=="meta_dat" && j["modality"]==binding.modality.wire)
        val c=j["clock"] as? Map<*,*> ?: error("clock")
        require(j["adapter_version"]=="1.0" && j["data"]==null && c.keys==setOf("kind","value") && c["kind"]=="unknown" && c["value"]==null)
        val id=UUID.fromString(j["sample_id"] as String);val state=j["state"] as String
        val failure=if(state=="no_sample")InputError.NONE else InputError.entries.single{it.wire==state && it!=InputError.NONE}
        return ObservationEnvelope(id,binding.modality,null,if(failure==InputError.NONE)ObservationStatus.MISSING else ObservationStatus.ERROR,null,failure)
    }
}
