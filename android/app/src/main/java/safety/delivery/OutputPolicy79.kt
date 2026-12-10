package safety.delivery

/** Identity preference, not proof of hearing. A device ID alone is not stable across reconnects. */
internal object OutputPolicy79 {
    data class Device(val id:Int,val name:String,val type:Int)
    data class Choice(val id:Int?,val reason:String,val needsSelection:Boolean)
    const val A2DP=8
    const val SCO=7
    private val defaultName=Regex("^(?:RB Meta|Ray[- ]?Ban Meta|Meta Glasses)(?: [0-9a-f]{4})?$",RegexOption.IGNORE_CASE)
    fun nameHash(name:String)=java.security.MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    fun choose(devices:List<Device>,sdkConnected:Boolean,communication:Boolean,selectedHash:String?=null,explicitSessionId:Int?=null):Choice {
        if(!sdkConnected)return Choice(null,"sdk_not_connected",true)
        val type=if(communication)SCO else A2DP
        val usable=devices.filter{it.type==type}.distinctBy{it.id}
        if(!selectedHash.isNullOrBlank()){
            val chosen=usable.filter{nameHash(it.name)==selectedHash}
            if(chosen.size==1)return Choice(chosen.single().id,"remembered_explicit_selection",false)
            if(chosen.size>1 && explicitSessionId!=null && chosen.count{it.id==explicitSessionId}==1)return Choice(explicitSessionId,"current_session_explicit_selection",false)
            return Choice(null,"remembered_selection_unavailable_or_ambiguous",true)
        }
        val candidates=usable.filter{defaultName.matches(it.name)}
        return when(candidates.size){
            1->Choice(candidates.single().id,"single_supported_connected_glasses",false)
            0->Choice(null,"no_glasses_candidate",true)
            else->Choice(null,"multiple_glasses_candidates",true)
        }
    }
}
