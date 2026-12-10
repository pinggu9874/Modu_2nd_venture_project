package safety.delivery

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/** Slots are write-once. Publish the length only after the complete authenticated ciphertext.
 * MAP_SHARED survives application process death. Hardware power loss before force() is a different boundary. */
private const val SLOTS=128
private const val STRIDE=2092
private const val OLD_SIZE=128*8192
private const val SIZE=SLOTS*STRIDE
private const val MAX_PCM=8000
internal class AudioSegment(val id:UUID,private val key:SecretKeySpec,private val map:MappedByteBuffer){
    private val stride=map.capacity()/SLOTS
    var next=0
    private fun cipher(mode:Int,i:Int):Cipher {
        // Each file has a random 256-bit key. A slot is never reused, even after restart.
        val iv=ByteBuffer.allocate(12).putLong(0).putInt(i).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply{
            init(mode,key,GCMParameterSpec(128,iv))
            updateAAD(ByteBuffer.allocate(20).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putInt(i).array())
        }
    }
    @Synchronized fun append(input:ByteBuffer,n:Int,pts:Long):Int {
        val i=next++
        val at=i*stride
        check(n in 2..(stride-44) && n%2==0 && i in 0 until SLOTS && map.getInt(at)==0)
        map.putInt(at,-1)
        val plain=ByteBuffer.allocate(24+n).putLong(pts).putLong(System.currentTimeMillis()).putLong(SystemClock.elapsedRealtime())
        input.get(plain.array(),24,n)
        val sealed=try{cipher(Cipher.ENCRYPT_MODE,i).doFinal(plain.array())}finally{plain.array().fill(0)}
        map.duplicate().apply{position(at+4);put(sealed)}
        map.putInt(at,sealed.size)
        AudioTrace76.hit("slot_published")
        return i
    }
    @Synchronized fun length(i:Int)=map.getInt(i*stride)
    fun packet(i:Int,session:String):JSONObject {
        val sealed=synchronized(this){
            val n=length(i);check(n in 42..minOf(stride-4,MAX_PCM+40) && n%2==0){"audio_incomplete_slot"}
            ByteArray(n).also{map.duplicate().apply{position(i*stride+4);get(it)}}
        }
        val plain=cipher(Cipher.DECRYPT_MODE,i).doFinal(sealed)
        try {
            val b=ByteBuffer.wrap(plain);val pts=b.long;val wall=b.long;val mono=b.long
            val p=JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
                .put("pcm",Base64.encodeToString(plain,24,plain.size-24,Base64.NO_WRAP))
                .put("presentation_time_us",pts).put("origin","glasses_dat")
            val request=UUID.nameUUIDFromBytes(("v063/"+id+"/"+i).toByteArray(Charsets.UTF_8))
            return JSONObject().put("request_id",request.toString()).put("session_id",session).put("boot_id",id.toString())
                .put("sequence",i).put("monotonic_ms",mono).put("observed_at",Instant.ofEpochMilli(wall).toString())
                .put("kind","audio").put("payload",p)
        }finally{plain.fill(0)}
    }
    fun flush(){if(!map.isReadOnly)map.force()}
}

internal class AudioInbox(private val store:FieldStore,private val cfg:JSONObject) {
    private val session=UUID.fromString(cfg.getString("session_id")).toString()
    private val source=UUID.fromString(cfg.getJSONObject("channels").getJSONObject("audio").getString("source_id")).toString()
    private val scope=listOf(cfg.getString("origin"),cfg.getString("event_id"),session,source).joinToString("|")
    private val dir=File(store.root,"audio-inbox-v063/$session/$source")
    private val capacity=StorageCapacity.get(store.context)
    private val ready=ConcurrentLinkedQueue<AudioSegment>()
    private var current:AudioSegment?=null
    private val known=java.util.concurrent.ConcurrentHashMap<UUID,AudioSegment>()
    private val preparationGate=Any()
    private val preparationScheduled=AtomicBoolean()
    private val cursors=mutableMapOf<UUID,Int>()
    private val completed=mutableSetOf<UUID>()
    private val held=mutableSetOf<UUID>()
    @Volatile private var capturing=false
    private val scheduled=AtomicBoolean()
    @Volatile var problem:String?=null
        private set
    companion object {
        private val io=Executors.newSingleThreadScheduledExecutor()
        // Preparing the next durable slot must not wait for queue publication or recovery.
        private val allocator=Executors.newSingleThreadExecutor()
        @Volatile private var lane:AudioInbox?=null
        @Volatile private var debugHoldUntil=0L
        internal fun debugHoldPromotion(ms:Long){
            check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
            require(ms in 0..600000)
            debugHoldUntil=SystemClock.elapsedRealtime()+ms
        }
        // Debug harness only. This flag is process local and expires without operator intervention.
        @Volatile var delayAfterWindow=false
        @Volatile private var firstNs=0L
        @Volatile private var lastInputNs=0L
        fun hasRecentInput()=lastInputNs>0 && SystemClock.elapsedRealtimeNanos()-lastInputNs in 0..5_000_000_000L
        @Volatile var notice=""
        fun start(ctx:Context,c:JSONObject){
            val new=AudioInbox(FieldStore(ctx.applicationContext),c)
            new.capturing=true
            allocator.submit{new.provision();new.provision()}.get()
            lane=new;firstNs=0L;lastInputNs=0L;notice="";new.kick()
        }
        fun stop(){lane?.let{it.stopInput();it.kick()}}
        fun receive(b:ByteBuffer,pts:Long){
            val l=lane?:run{AudioTrace76.hit("drop_no_lane");return}
            val t=SystemClock.elapsedRealtimeNanos()
            if(firstNs==0L)firstNs=t
            if(!FieldRuntime.audioEnabled()){AudioTrace76.hit("drop_inbox_policy");return}
            if(l.problem!=null){AudioTrace76.hit("drop_latched_problem");return}
            try{l.offer(b,pts,t);lastInputNs=t}catch(e:Exception){AudioTrace76.hit("drop_callback_exception");l.fail(e);l.stopInput()}
        }
        fun cleanupSegments(ctx:Context):Int=io.submit<Int>{
            check(!FieldRuntime.running && lane?.capturing!=true)
            val store=FieldStore(ctx);val cfg=checkNotNull(store.config())
            AudioInbox(store,cfg).eraseApprovedSegments()
        }.get()
        fun recover(ctx:Context){
            io.execute {
                try{
                    val store=FieldStore(ctx.applicationContext);val c=store.config()?:return@execute
                    if(!c.getJSONObject("channels").has("audio"))return@execute
                    val recovery=AudioInbox(store,c)
                    // Capture, recovery and restart all use the same serial promotion executor.
                    if(lane?.capturing!=true && recovery.dir.exists()){
                        val previous=lane
                        if(previous!=null && previous.scope==recovery.scope && previous.problem==null)previous.kick()
                        else{lane=recovery;recovery.kick()}
                    }
                }catch(e:Exception){notice="음성 복구 확인 필요 · 원본 보존"}
            }
        }
        private fun holding():Boolean {
            val delta=SystemClock.elapsedRealtimeNanos()-firstNs
            return delayAfterWindow && firstNs!=0L && delta in 30_000_000_000L..100_000_000_000L
        }
    }
    private fun fail(e:Exception){AudioTrace76.hit("fault_"+(e.message?.takeIf{it.matches(Regex("[a-z_]{1,55}"))}?:e.javaClass.simpleName));problem=e.javaClass.simpleName;notice="음성 인계·복구 확인 필요 · 원본 보존";Log.w("SafetyInbox","fault "+problem+" at "+e.stackTrace.firstOrNull{it.className.startsWith("safety.")}+" reason="+e.message?.takeIf{it.matches(Regex("[a-z_]{1,55}"))})}
    @Synchronized private fun stopInput(){capturing=false}
    private fun provision()=synchronized(preparationGate){
        val id=UUID.randomUUID();val folder=File(dir,id.toString())
        val segment=capacity.fieldCollection(SIZE.toLong()+65536){
            check(folder.mkdirs());val key=ByteArray(32).also{SecureRandom().nextBytes(it)}
            val map=RandomAccessFile(File(folder,"slots"),"rw").use{f->
                // Physically allocate the bound before admitting samples.
                val zeros=ByteArray(65536);repeat(SIZE/zeros.size){f.write(zeros)};f.write(zeros,0,SIZE%zeros.size);f.fd.sync()
                f.channel.map(FileChannel.MapMode.READ_WRITE,0,SIZE.toLong())
            }
            val secret=SecretKeySpec(key,"AES")
            try{store.write(File(folder,"key.enc"),JSONObject().put("scope",scope).put("key",Base64.encodeToString(key,Base64.NO_WRAP)))}
            finally{key.fill(0)}
            AudioSegment(id,secret,map)
        }
        known[id]=segment;ready.add(segment);AudioTrace76.hit("segments_prepared")
    }
    private fun prepareAhead(){
        if(!capturing || ready.size>=2 || !preparationScheduled.compareAndSet(false,true))return
        allocator.execute{
            try{while(capturing && ready.size<2)provision()}
            catch(e:Exception){fail(e);stopInput()}
            finally{preparationScheduled.set(false)}
        }
    }
    @Synchronized private fun offer(buffer:ByteBuffer,pts:Long,t:Long){
        if(!capturing||problem!=null){AudioTrace76.hit("drop_not_capturing");return}
        check(capacity.snapshot().collectionAllowed){"audio_capacity_paused"}
        val input=buffer.duplicate();val total=input.remaining()
        require(total>0 && total%2==0 && total<=MAX_PCM*SLOTS)
        var offset=0
        while(input.hasRemaining()){
            var s=current
            if(s==null || s.next==SLOTS){
                s=ready.poll()
                if(s==null){
                    // A rare allocator stall may delay this callback, but never discard it
                    // solely because promotion is slow. Capacity failures remain explicit.
                    AudioTrace76.hit("slot_prepare_wait")
                    synchronized(preparationGate){if(ready.isEmpty())provision()}
                    s=ready.poll()?:error("audio_slot_prepare_failed")
                }
                current=s;prepareAhead()
            }
            val n=minOf(STRIDE-44,input.remaining());val p=pts+offset*1000000L/32000
            val digest=if(delayAfterWindow){
                val d=java.security.MessageDigest.getInstance("SHA-256")
                d.update(input.duplicate().apply{limit(position()+n)})
                Base64.encodeToString(d.digest(),Base64.NO_WRAP)
            }else null
            AudioTrace76.hit("encode_attempts")
            val i=s.append(input,n,p)
            if(digest!=null)Log.i("SafetyInbox","commit "+s.id+" "+i+" "+t+" "+p+" "+n+" "+digest)
            offset+=n
        }
        kick()
    }
    private fun load(folder:File,id:UUID):AudioSegment {
        val k=store.read(File(folder,"key.enc"));check(k.getString("scope")==scope)
        val key=Base64.decode(k.getString("key"),Base64.NO_WRAP);check(key.size==32)
        val data=File(folder,"slots");check(data.isFile && data.length() in setOf(SIZE.toLong(),OLD_SIZE.toLong()))
        val map=RandomAccessFile(data,"r").use{it.channel.map(FileChannel.MapMode.READ_ONLY,0,data.length())}
        return try{AudioSegment(id,SecretKeySpec(key,"AES"),map)}finally{key.fill(0)}
    }
    private fun eraseApprovedSegments():Int{
        check(!capturing && !FieldRuntime.running)
        var removed=0
        for(folder in dir.listFiles().orEmpty()){
            val id=UUID.fromString(folder.name)
            val audit=File(store.root,"cleanup-segments/$session/$id.intent.enc")
            val done=File(audit.path+".done.enc")
            if(done.exists()){store.read(done);continue}
            val slots=File(folder,"slots")
            if(!slots.exists()){
                if(audit.exists()){store.read(audit);store.write(done,JSONObject().put("at",Instant.now().toString()))}
                continue
            }
            val segment=load(folder,id)
            var count=0
            var eligible=true
            var ended=false
            for(i in 0 until SLOTS){
                val n=segment.length(i)
                if(n==0){ended=true;continue}
                if(n<0 || ended){eligible=false;break}
                val body=segment.packet(i,session)
                val intent=store.tomb(session,body.getString("request_id"))
                val finished=File(intent.path+".done.enc")
                if(!finished.exists()||!intent.exists()){eligible=false;break}
                val row=store.read(intent)
                check(row.getString("local_digest")==FieldStore.digest(body) && store.read(finished).getString("approval")==row.getString("approval"))
                count++
            }
            if(!eligible || count==0)continue
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(slots.readBytes()).joinToString(""){"%02x".format(it)}
            if(audit.exists())check(store.read(audit).getString("sha256")==digest)
            else store.write(audit,JSONObject().put("sha256",digest).put("relative_path",slots.relativeTo(store.root).path).put("count",count).put("at",Instant.now().toString()))
            check(slots.delete())
            store.write(done,JSONObject().put("at",Instant.now().toString()))
            completed.add(id);known.remove(id);removed++
        }
        return removed
    }

    private fun kick(delayMs:Long=120){
        prepareAhead()
        if(!scheduled.compareAndSet(false,true))return
        io.schedule({
            var more=false
            try{
                more=if(holding())true else promote()
            }catch(e:Exception){fail(e);stopInput()}
            finally{scheduled.set(false);if(capturing||more)kick(if(more && !holding())0 else 120)}
        },delayMs,TimeUnit.MILLISECONDS)
    }
    private fun promote():Boolean{
        while(SystemClock.elapsedRealtime()<debugHoldUntil)Thread.sleep(20)
        var budget=48
        // Do not inspect a directory until its slot file and encrypted key are committed.
        val folders=synchronized(preparationGate){dir.listFiles()}?:error("audio_directory_unreadable")
        val pending=folders.map{it to UUID.fromString(it.name)}.filter{(_,id)->id !in completed && id !in held}
        for((folder,id) in pending.sortedBy{it.first.lastModified()}){

            if(!File(folder,"slots").exists()){
                val intent=File(store.root,"cleanup-segments/$session/$id.intent.enc")
                if(intent.exists()){store.read(intent);completed.add(id);continue}
            }
            try{
            val s=known.computeIfAbsent(id){load(folder,id)}
            var pos=cursors[id]?:0
            if(pos<SLOTS && s.length(pos)!=0){
                s.flush()
                val until=minOf(SLOTS,pos+budget)
                val potential=(until-pos)*16384L
                capacity.retainedWrite(potential){
                    while(pos<until && s.length(pos)!=0){
                        val body=s.packet(pos,session)
                        store.publishAudio(session,body)
                        AudioTrace76.hit("queue_published")
                        pos++;cursors[id]=pos;budget--
                    }
                }
            }
            if(pos==SLOTS){completed.add(id);known.remove(id)}
            }catch(e:Exception){
                // Retain ambiguous bytes and continue with independently authenticated segments.
                held.add(id);fail(e);stopInput()
            }
            if(budget==0)return true
        }
        return false
    }
}
