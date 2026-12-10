package safety.delivery

/** Selection is a preference only. Playback must still verify AudioTrack.routedDevice. */
internal object OutputRoute76 {
    enum class Profile { A2DP, BLE, SCO }
    data class Candidate(val id:Int,val name:String,val profile:Profile)
    data class Choice(val id:Int?,val reason:String)
    private val glasses=Regex("ray.?ban|meta glasses",RegexOption.IGNORE_CASE)
    fun choose(rows:List<Candidate>,requested:Int,communication:Boolean=false):Choice {
        val permitted=rows.distinctBy{it.id}.filter{if(communication)it.profile!=Profile.A2DP else it.profile!=Profile.SCO}
        permitted.singleOrNull{requested>0 && it.id==requested}?.let{return Choice(it.id,"explicit_output_id")}
        val named=permitted.filter{glasses.containsMatchIn(it.name)}
        if(named.isEmpty())return Choice(null,"named_glasses_unavailable")
        val names=named.map{it.name.lowercase().replace(Regex("[^\\p{L}\\p{N}]"),"")}.distinct()
        if(names.size!=1)return Choice(null,"multiple_named_devices")
        val preferred=if(communication)Profile.SCO else Profile.A2DP
        val first=named.filter{it.profile==preferred}
        if(first.size==1)return Choice(first.single().id,"unique_named_"+preferred.name.lowercase())
        if(first.size>1)return Choice(null,"ambiguous_same_profile")
        return named.singleOrNull()?.let{Choice(it.id,"unique_named_alternative")}?:Choice(null,"ambiguous_alternative")
    }
}
