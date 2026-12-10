package safety.delivery

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Read-only server lookup of an inactive notice. Never creates a new notification or human ACK. */
internal object NoticeRecovery83 {
    private val lane=Executors.newSingleThreadExecutor()
    private val busy=AtomicBoolean()
    private var next=0L
    private var cursor=""
    private val lastLookup=object:LinkedHashMap<String,Long>(64,0.75f,true){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Long>?)=size>128
    }
    fun schedule(store:FieldStore,config:JSONObject,active:JSONArray,valid:()->Boolean,
                 lookup:(JSONObject)->Pair<Int,JSONObject?>) {
        val now=SystemClock.elapsedRealtime()
        if(now<next || !busy.compareAndSet(false,true))return
        next=now+10000
        val live=(0 until active.length()).mapNotNull{active.optJSONObject(it)?.optString("id")}.toSet()
        lane.execute{
            try {
                if(!valid())return@execute
                val folder=File(store.root,"alerts/"+config.getString("session_id"))
                val files=folder.listFiles{f->f.name.endsWith(".command.enc") &&
                    !File(f.path.removeSuffix("command.enc")+"result.enc").exists()}?.sortedBy{it.name}.orEmpty()
                if(files.isEmpty())return@execute
                val first=files.indexOfFirst{it.name>cursor}.let{if(it<0)0 else it}
                val f=files[first];cursor=f.name
                val original=store.read(f)
                if(original.getString("action")!="ack_notice" || original.getJSONObject("data").getString("notice_id") in live)return@execute
                val checked=File(f.path.removeSuffix("command.enc")+"checked.enc")
                if(checked.exists() && System.currentTimeMillis()-checked.lastModified() in 0 until 600000L)return@execute
                val monotonic=SystemClock.elapsedRealtime()
                if(monotonic<(lastLookup[f.path]?:0L))return@execute
                lastLookup[f.path]=monotonic+600000
                val query=JSONObject().put("lookup_notice_receipt",JSONObject().put("session_id",config.getString("session_id")).put("command",original))
                val (status,answer)=lookup(query)
                if(status!=200 || answer==null || !valid())return@execute
                val id=original.getString("request_id");val digest=FieldStore.digest(original);val event=config.getString("event_id")
                val source=config.getJSONObject("channels").getJSONObject("location").getString("source_id")
                if(answer.optString("event_id")!=event || answer.optString("session_id")!=config.getString("session_id") ||
                    answer.optString("source_id")!=source || answer.optString("request_id")!=id || answer.optString("command_digest")!=digest)return@execute
                val receipt=answer.optJSONObject("receipt")
                if(answer.optString("state")=="received" && receipt!=null && receipt.optString("event_id")==event &&
                    receipt.optString("request_id")==id && receipt.optString("command_digest")==digest){
                    val done=File(f.path.removeSuffix("command.enc")+"result.enc")
                    if(!done.exists())store.write(done,receipt)
                }else if(answer.optString("state")=="no_matching_receipt" && answer.has("receipt") && answer.isNull("receipt")){
                    // This is a negative observation, never a delivery receipt. Keep the full command.
                    if(!checked.exists())store.write(checked,answer)
                }
            }catch(_:Exception){/* Failed or unsupported lookup leaves the original pending. */}
            finally{busy.set(false)}
        }
    }
}
