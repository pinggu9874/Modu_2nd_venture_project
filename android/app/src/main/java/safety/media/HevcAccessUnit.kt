package safety.media

/** One SDK VideoFrame is one access unit. Never submit overlapping NAL tails. */
class HevcAccessUnit {
    data class Nal(val start:Int,val end:Int,val prefix:Int,val type:Int)
    data class Packet(val bytes:ByteArray,val pts:Long,val key:Boolean,val config:Boolean)
    private val parameters=linkedMapOf<Int,ByteArray>()
    fun clear(){parameters.clear()}
    fun plan(data:ByteArray,pts:Long):List<Packet> {
        val nals=parse(data)
        // Validate the entire packet before changing cached parameter sets.
        for(n in nals)if(n.type in 32..34)parameters[n.type]=data.copyOfRange(n.start,n.end)
        val picture=nals.any{it.type in 0..31}
        if(!picture)return if(nals.any{it.type in 32..34})listOf(Packet(configBytes(),0,false,true)) else emptyList()
        val key=nals.any{it.type in 16..21}
        val result=mutableListOf<Packet>()
        if(key && !nals.map{it.type}.containsAll(listOf(32,33,34)) && parameters.keys.containsAll(listOf(32,33,34))) {
            result+=Packet(configBytes(),0,false,true)
        }
        // Preserve the complete picture (including multiple slices, SEI and AUD) exactly once.
        result+=Packet(data.copyOf(),pts,key,false)
        return result
    }
    private fun configBytes():ByteArray {
        val chunks=(32..34).mapNotNull{parameters[it]};val out=ByteArray(chunks.sumOf{it.size});var pos=0
        for(c in chunks){c.copyInto(out,pos);pos+=c.size};return out
    }
    companion object {
        const val MAX_PACKET=4*1024*1024
        fun parse(data:ByteArray):List<Nal> {
            require(data.isNotEmpty() && data.size<=MAX_PACKET){"Invalid HEVC packet size"}
            val starts=mutableListOf<Pair<Int,Int>>();var i=0
            while(i+2<data.size){
                val prefix=if(data[i]==0.toByte()&&data[i+1]==0.toByte()) {
                    if(data[i+2]==1.toByte())3 else if(i+3<data.size && data[i+2]==0.toByte() && data[i+3]==1.toByte())4 else 0
                }else 0
                if(prefix>0){starts+=i to prefix;i+=prefix}else i++
            }
            require(starts.isNotEmpty() && data.take(starts.first().first).all{it==0.toByte()}){"HEVC Annex-B start code required"}
            return starts.mapIndexed{index,(start,prefix)->
                val end=if(index+1<starts.size)starts[index+1].first else data.size
                require(end-start>=prefix+2){"Truncated HEVC NAL header"}
                val a=data[start+prefix].toInt() and 255;val b=data[start+prefix+1].toInt() and 255
                require(a and 128==0 && b and 7!=0){"Invalid HEVC NAL header"}
                Nal(start,end,prefix,(a shr 1) and 63)
            }
        }
    }
}
