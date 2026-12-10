package safety.delivery

import java.io.File
import java.time.Instant
import java.util.TreeSet

/** Process-local scheduling indexes rebuilt from authenticated bodies and the durable ledger. */
internal class DispatchQueue {
    data class Entry(val file:File,val kind:String,val observed:Instant,val next:Long,val blocked:Boolean)
    private val byFile=HashMap<File,Entry>()
    private val byTime=compareBy<Entry>({it.observed},{it.file.path})
    private val ready=listOf("audio","location","status","clock_anchor").associateWith{TreeSet(byTime)}
    private val delayed=TreeSet(compareBy<Entry>({it.next},{it.file.path}))
    private val unblockedAudio=TreeSet(byTime)
    var blocked=0
        private set
    val size get()=byFile.size
    fun add(entry:Entry){
        if(byFile.putIfAbsent(entry.file,entry)!=null)return
        if(entry.kind=="audio" && !entry.blocked)unblockedAudio.add(entry)
        when{entry.blocked->blocked++;entry.next>0L->delayed.add(entry);else->ready.getValue(entry.kind).add(entry)}
    }
    fun remove(file:File){
        val item=byFile.remove(file)?:return
        if(item.kind=="audio")unblockedAudio.remove(item)
        if(item.blocked)blocked-- else if(!delayed.remove(item))ready.getValue(item.kind).remove(item)
    }
    fun retry(file:File,next:Long,blocked:Boolean){
        val old=byFile[file]?:return
        remove(file);add(old.copy(next=next,blocked=blocked))
    }
    private fun release(now:Long){
        while(delayed.isNotEmpty() && delayed.first().next<=now){
            val item=delayed.pollFirst()!!
            ready.getValue(item.kind).add(item)
        }
    }
    fun telemetry(now:Long):List<File>{
        release(now)
        val loc=ready.getValue("location");val health=ready.getValue("status")
        val result=linkedSetOf<File>()
        if(loc.isNotEmpty())result.add(loc.last().file)
        if(health.isNotEmpty())result.add(health.last().file)
        (ready.getValue("clock_anchor").take(4)+loc.take(16)+health.take(16)).sortedWith(byTime).forEach{if(result.size<16)result.add(it.file)}
        return result.toList()
    }
    fun audio(now:Long,count:Int):List<File>{release(now);return ready.getValue("audio").take(count).map{it.file}}
    fun audioPressure(now:Long):Pair<Int,Long> = unblockedAudio.size to
        (unblockedAudio.firstOrNull()?.let{(now-it.observed.toEpochMilli()).coerceAtLeast(0)} ?: 0L)
}
