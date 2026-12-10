package safety.delivery

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

/** A grant is RAM-only for collection. Captured originals retain the exact server ticket for recovery. */
internal object OfflineCapture {
    private data class State(val ctx:Context,val cfg:JSONObject,val grant:JSONObject?,val anchor:Long,val uncertainty:Long)
    @Volatile private var state:State?=null
    @Volatile private var lost=true
    @Volatile var generation=0L
        private set
    private var lastClock=0L
    val channels=listOf("location","status","audio","video")
    @Synchronized fun disconnect(){lost=true;generation++}
    @Synchronized fun clear(){state=null;lost=true;generation++}
    @Synchronized fun feed(ctx:Context,cfg:JSONObject,data:JSONObject,start:Long,g:Long){
        if(g!=generation)return
        if(!data.getBoolean("collect_allowed") || data.getString("session_id")!=cfg.getString("session_id")){clear();return}
        val grant=data.optJSONObject("offline_grant")
        if(grant!=null)check(grant.getString("event")==cfg.getString("event_id") && grant.getString("session")==cfg.getString("session_id") &&
            grant.getString("loc")==cfg.getJSONObject("channels").getJSONObject("location").getString("source_id"))
        val now=SystemClock.elapsedRealtime()
        state=State(ctx.applicationContext,cfg,grant,now,(now-start).coerceAtLeast(0));lastClock=now;lost=false
    }
    fun connected()=!lost && state!=null && SystemClock.elapsedRealtime()-lastClock<5000
    private fun remaining(s:State,ch:String):Long {
        val spec=s.grant?.optJSONObject("channels")?.optJSONObject(ch)?:return 0
        return (spec.getLong("ms").coerceIn(0,600000)-(SystemClock.elapsedRealtime()-s.anchor)-s.uncertainty).coerceAtLeast(0)
    }
    fun allowed(ch:String)=state?.let{!connected() && remaining(it,ch)>0}==true
    fun label():String{
        val s=state?:return "서버 허용 확인 대기"
        if(connected())return ""
        val names=listOf("위치","상태","음성","영상")
        return "오프라인 · "+channels.mapIndexed{i,ch->val sec=(remaining(s,ch)+999)/1000;names[i]+if(sec==0L)" 중지" else " ${sec/60}분 ${sec%60}초"}.joinToString(" / ")
    }
    private val gate=Any()
    fun capture(ch:String,build:()->JSONObject):Boolean=synchronized(gate){
        val s=state?:return@synchronized false
        if(!FieldRuntime.running || connected() || remaining(s,ch)<=0 || !StorageCapacity.get(s.ctx).snapshot().collectionAllowed)return@synchronized false
        val at=SystemClock.elapsedRealtime();val payload=build()
        if(state!==s || remaining(s,ch)<=0)return@synchronized false
        val id=if(ch=="video")UUID.randomUUID().toString() else payload.getString("request_id")
        val record=JSONObject().put("id",id).put("offset_ms",at-s.anchor).put("uncertainty_ms",s.uncertainty)
            .put("channel",ch).put("payload",payload)
        val evidence=JSONObject().put("body",record).put("ticket",s.grant!!.getString("ticket"))
            .put("source",s.grant.getJSONObject("channels").getJSONObject(ch).getString("src"))
        val store=FieldStore(s.ctx);val dst=File(store.root,"offline/"+s.cfg.getString("session_id")+"/"+id+".enc")
        StorageCapacity.get(s.ctx).newCollection(evidence.toString().length*3L+65536){store.write(dst,evidence)}
        true
    }
    fun video(event:String,source:String,stream:UUID?,bytes:ByteArray,pts:Long,w:Int,h:Int,key:Boolean):Boolean{
        val s=state?:return false
        if(stream==null || bytes.isEmpty() || !allowed("video") || s.cfg.getString("event_id")!=event ||
            s.grant?.getJSONObject("channels")?.optJSONObject("video")?.optString("src")!=source)return false
        val parts=(bytes.size+119999)/120000;val frame=UUID.randomUUID().toString()
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        for(i in 0 until parts){
            val from=i*120000;val n=minOf(120000,bytes.size-from)
            if(!capture("video"){JSONObject().put("stream",stream.toString()).put("pts",pts).put("width",w).put("height",h)
                .put("config",key).put("frame",frame).put("part",i).put("parts",parts).put("frame_sha256",hash)
                .put("hevc",Base64.encodeToString(bytes,from,n,Base64.NO_WRAP))})return false
        }
        return true
    }
    fun pcm(buffer:ByteBuffer,pts:Long,make:(JSONObject)->JSONObject){
        val copy=buffer.duplicate();var offset=0
        while(copy.hasRemaining() && allowed("audio")){
            val n=minOf(copy.remaining(),8000);if(n%2!=0)return
            val raw=ByteArray(n);copy.get(raw)
            try{if(!capture("audio"){make(JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
                .put("pcm",Base64.encodeToString(raw,Base64.NO_WRAP)).put("origin","glasses_dat").put("presentation_time_us",pts+offset*1000000L/32000))})return}
            finally{raw.fill(0)}
            offset+=n
        }
    }
    private val relay=Any()
    fun drain(store:FieldStore,cfg:JSONObject,post:(JSONObject,String)->Pair<Int,JSONObject?>):Int=synchronized(relay){
        val dir=File(store.root,"offline/"+cfg.getString("session_id"));if(!dir.exists())return@synchronized 0
        var count=0
        for(f in dir.listFiles()?:error("offline_storage_unreadable")){
            if(!f.name.endsWith(".enc") || f.name.endsWith(".result.enc") || File(f.path+".result.enc").exists())continue
            val row=store.read(f);val b=row.getJSONObject("body");val (code,r)=post(b,row.getString("ticket"))
            if(code !in 200..299)break
            check(r!=null && r.getString("id")==b.getString("id") && r.getString("session_id")==cfg.getString("session_id")
                && r.getString("source_id")==row.getString("source") && r.getString("wire_sha256")==FieldStore.wire(b.toString())
                && r.getString("disposition") in setOf("verified_offline","quarantined"))
            store.write(File(f.path+".result.enc"),r);if(++count>=16)break
        }
        count
    }
}
