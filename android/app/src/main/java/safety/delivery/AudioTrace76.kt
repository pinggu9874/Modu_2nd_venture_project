package safety.delivery

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Diagnostic counters only. Never include audio bytes, credentials or locations. */
internal object AudioTrace76 {
    private val counts=ConcurrentHashMap<String,AtomicLong>()
    private val executor=Executors.newSingleThreadScheduledExecutor()
    @Volatile private var journal:File?=null
    private var started=false
    @Synchronized fun start(ctx:Context,session:String){
        val folder=File(ctx.noBackupFilesDir,"audio-stages-v076/$session")
        check(folder.mkdirs() || folder.isDirectory)
        if(journal?.parentFile!=folder){counts.clear();journal=File(folder,java.util.UUID.randomUUID().toString()+".jsonl")}
        if(!started){started=true;executor.scheduleWithFixedDelay({runCatching{persist()}},1,5,TimeUnit.SECONDS)}
    }
    fun hit(name:String,n:Long=1){counts.getOrPut(name){AtomicLong()}.addAndGet(n)}
    fun snapshot():JSONObject=JSONObject().apply{counts.toSortedMap().forEach{(k,v)->put(k,v.get())}}
    @Synchronized fun persist(){
        val file=journal?:return
        val row=JSONObject().put("at",System.currentTimeMillis()).put("elapsed_ms",android.os.SystemClock.elapsedRealtime()).put("counters",snapshot()).toString()+"\n"
        FileOutputStream(file,true).use{it.write(row.toByteArray(Charsets.UTF_8));it.fd.sync()}
    }
}
