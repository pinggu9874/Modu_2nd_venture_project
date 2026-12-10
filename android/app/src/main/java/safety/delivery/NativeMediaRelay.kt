package safety.delivery

import android.content.Context
import android.net.ConnectivityManager
import android.system.Os
import android.system.OsConstants
import safety.media.*
import safety.sender.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import java.net.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** New frames require explicit arming. A teacher cold start can drain previously committed bytes. */
class NativeMediaRelay(context:Context,private val binding:SourceBinding,private val base:String,
    private val admission:()->Boolean,private val credential:()->String?,private val capacity:StorageCapacity) {
    private data class Item(val stream:UUID,val frame:NativeFrame?,val wallMs:Long=System.currentTimeMillis(),val elapsedMs:Long=android.os.SystemClock.elapsedRealtime(),val missingPts:Long?=null)
    // At 24 fps this admits a bounded disk stall of about eight seconds.
    // Keep one slot for end-of-stream and cap memory independently of frame count.
    private val queue=LinkedBlockingQueue<Item>(193)
    private val bufferedBytes=java.util.concurrent.atomic.AtomicLong(0)
    private val maxBufferedBytes=12L*1024*1024
    private val root=File(AndroidQueueStore.directory(context.noBackupFilesDir,binding),"media-v055")
    private val spool=MediaSpool(root){dir->val fd=Os.open(dir.path,OsConstants.O_RDONLY,0);try{Os.fsync(fd)}finally{Os.close(fd)}}
    private val retry=MediaRetry(File(root.parentFile,"media-retry-v056.log"),syncDirectory={dir->val fd=Os.open(dir.path,OsConstants.O_RDONLY,0);try{Os.fsync(fd)}finally{Os.close(fd)}})
    private val running=AtomicBoolean(true)
    private val connectivity=context.getSystemService(ConnectivityManager::class.java)
    private val needsNetwork=java.net.URI(base).host !in setOf("localhost","127.0.0.1","[::1]")
    @Volatile private var enabled=false
    @Volatile private var collectionEnabled=false
    @Volatile private var requestInFlight=false
    @Volatile private var retainedBytes=root.walkTopDown().filter{it.isFile && it.name.endsWith(".ssv")}.sumOf{it.length()}
    @Volatile private var capture:UUID?=null
    private var pressureEndedStream:UUID?=null
    @Volatile private var error:String?=null
    @Volatile private var committed=0L
    @Volatile private var confirmed=0L
    @Volatile private var rejected=0L
    @Volatile private var lastSave=0L
    @Volatile private var lastReceipt=0L
    private val probe=VideoRelayProbe()
    private val audioPriority=AudioPriority76()
    @Volatile private var audioDeferred=false
    fun wantsFrames()=enabled && collectionEnabled && running.get()
    @Volatile private var dimensions="실측 대기"
    private val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(6,TimeUnit.SECONDS)
        .eventListenerFactory { call -> MediaWireTrace.forCall(call, context) }.build()
    private val disk=Thread({writeLoop()},"native-media-disk").apply{isDaemon=true;start()}
    private val sender=Thread({sendLoop()},"native-media-send").apply{isDaemon=true;start()}
    private var cold=true
    private fun recoverCold(){
        if(!cold)return
        val n=spool.recoverInterrupted{capacity.requireMaintenanceSpace(4096)}
        retainedBytes+=31L*n
        val state=retry.snapshot()
        if(!state.blocked && state.key!="-" && spool.hasConfirmedDigest(state.key))retry.succeeded(state.key)
        cold=false
    }
    @Synchronized fun resumeSavedOnOpen(){
        check(running.get() && !enabled && !collectionEnabled && credential()!=null)
        if(retry.snapshot().blocked){error="retry_review_required";return}
        try {
            recoverCold()
            if(spool.nextPending()==null)return
            capacity.requireMaintenanceSpace(4096)
            // Leave capture off and keep the persisted retry deadline and attempt budget.
            enabled=true
        }catch(e:Exception){error="media_local_recovery_required";throw e}
    }
    fun replayingSaved() = running.get() && enabled && !collectionEnabled
    @Synchronized fun enable(){check(running.get() && admission());check((error==null || error=="waiting_for_admission" || error=="memory_backpressure" && queue.isEmpty() && capture==null) && !retry.snapshot().blocked){"Media recovery required"};recoverCold();spool.pending();error=null;enabled=true;collectionEnabled=true}
    /** Explicit recovery drains committed bytes without admitting any new camera frames. */
    @Synchronized fun resumePending(causeChecked:Boolean){
        if(causeChecked && running.get() && enabled && !collectionEnabled && error==null)return
        check(causeChecked && running.get() && !enabled && !requestInFlight && capture==null && queue.isEmpty()){"Pause transmission before recovery"};check(credential()!=null)
        check(error==null || error=="collection_paused" || error=="retry_review_required"){"Media file recovery required"}
        capacity.requireMaintenanceSpace(4096);recoverCold();spool.pending();retry.resumeByUser(causeChecked)
        error=null;enabled=true;collectionEnabled=false
    }
    @Synchronized fun pause(){enabled=false;collectionEnabled=false;end();client.dispatcher.cancelAll()}
    @Synchronized fun offer(id:UUID?,bytes:ByteArray,pts:Long,width:Int,height:Int,config:Boolean) {
        if(!enabled || !collectionEnabled || id==null)return
        if(!FieldRuntime.allowed()){
            if(admission() && FieldRuntime.offline("video"))try{OfflineCapture.video(binding.eventId.toString(),binding.sourceId.toString(),id,bytes,pts,width,height,config)}catch(_:Exception){fail("offline_capture_storage")}
            return
        }
        if(!admission()){error="waiting_for_admission";return}
        if(id==pressureEndedStream){error="preview_restart_required";return}
        if(pressureEndedStream!=null){pressureEndedStream=null;if(error=="preview_restart_required")error=null}
        if(error=="waiting_for_admission")error=null
        if(bytes.isEmpty() || bytes.size>MediaPacket.MAX-48){fail("frame_size");return}
        if(capture!=null && capture!=id){fail("stream_changed_without_end");return}
        capture=id
        // Own immutable bytes; callback returns immediately, disk/network never execute here.
        val size=bytes.size.toLong()
        val total=bufferedBytes.addAndGet(size)
        if(queue.remainingCapacity()<=1 || total>maxBufferedBytes ||
            !queue.offer(Item(id,NativeFrame(pts,width,height,config,bytes.copyOf())))){
            bufferedBytes.addAndGet(-size)
            rejected++
            // A rejected input is a real gap. Close its stream and drain already
            // admitted frames/receipts even when collection cannot continue.
            pressureEndedStream=id;collectionEnabled=false;error="memory_backpressure";enqueueEnd(pts)
        }
        dimensions="${width}×${height}"
        probe.depth(queue.size)
    }
    @Synchronized fun end()=enqueueEnd(null)
    private fun enqueueEnd(missingPts:Long?){
        val id=capture ?: return;capture=null
        // A full queue is retained. Disk writer also flushes on timeout; an absent terminal remains explicit.
        if(!queue.offer(Item(id,null,missingPts=missingPts))){error="terminal_unconfirmed";enabled=false}
    }
    private fun fail(code:String){error=code;enabled=false;collectionEnabled=false;end()}
    @Volatile private var terminalSaved:UUID?=null
    @Volatile private var terminalConfirmed:UUID?=null
    fun drainedAfterEnd():Boolean {
        val terminal=terminalSaved ?: return false
        return capture==null && queue.isEmpty() && !requestInFlight &&
            terminalConfirmed==terminal && spool.indexedPending()?.first==0
    }
    fun recentlySaved():Boolean=lastSave>0L && android.os.SystemClock.elapsedRealtime()-lastSave in 0..5000
    fun liveStatus()="폰 저장 "+age(lastSave)+" · "+committed+"조각\n서버 수신 "+age(lastReceipt)+" · "+confirmed+"조각"+(if(audioDeferred)"\n음성 우선 전송 · 영상은 폰에 보존 중" else "")+when(error){null->"";"waiting_for_admission"->"\n행사·저장 허용 재확인 중";else->"\n송신 점검 · "+error}
    private fun age(t:Long)=if(t==0L)"대기" else ((android.os.SystemClock.elapsedRealtime()-t)/1000).toString()+"초 전"
    fun status():String {
        val r=retry.snapshot()
        val pending=spool.indexedPending()?.let{"미확인 ${it.first}조각 / ${it.second}바이트"} ?: "미확인 영상 집계 전"
        return "영상 HIGH · $dimensions\n이번 실행 저장 ${committed}조각 · 수신 확인 ${confirmed}조각\n$pending · 영상 보존 ${retainedBytes}바이트\n"+
            liveStatus()+"\n"+probe.summary()+" buffered_bytes="+bufferedBytes.get()+" rejected_frames="+rejected+"\n"+(error ?: if(enabled)if(collectionEnabled)"전송 준비/진행 중" else "기존 영상만 재전송 중" else "전송 일시정지")+
            "\n재시도 ${r.attempts}/${MediaRetry.MAX_ATTEMPTS} · ${r.reason} · 다음 시도 ${retry.waitMillis()/1000}초"+"\n자동 삭제 없음"
    }
    private fun writeLoop(){
        var stream:UUID?=null;var seq=0L;val batch=mutableListOf<NativeFrame>();var size=31;var since=System.nanoTime();var anchored=false
        fun flush(terminal:Boolean=false){
            val id=stream ?: return
            if(batch.isEmpty() && !terminal)return
            val p=MediaPacket(id,seq,terminal,batch.toList())
            // Already admitted callback bytes are persisted as maintenance even if closure arrives.
            val t=System.nanoTime()
            val fast=capacity.videoWriteSpace((if(terminal)31L else size.toLong())+4096);val checked=System.nanoTime()
            val saved=spool.commit(p);val done=System.nanoTime()
            if(saved.length()>32768)AudioTrace76.hit("video_new_large_packets")
            if(terminal)terminalSaved=id
            probe.write(checked-t,done-checked,fast)
            retainedBytes+=saved.length();committed++;lastSave=android.os.SystemClock.elapsedRealtime();seq++;batch.clear();size=31;since=done
        }
        try {
            while(running.get() || queue.isNotEmpty()) {
                val item=queue.poll(50,TimeUnit.MILLISECONDS)
                if(item!=null){
                    item.frame?.let{bufferedBytes.addAndGet(-it.bytes.size.toLong())}
                    if(stream!=item.stream){check(batch.isEmpty());stream=item.stream;seq=0;anchored=false}
                    if(item.frame==null){
                        flush()
                        if(seq>0)flush(true)
                        if(item.missingPts!=null){
                            // A terminal with no frames cannot describe a rejected input.
                            // Preserve the first missing PTS separately; it has no receipt.
                            val dir=File(root.parentFile,"media-gap-v071")
                            capacity.requireMaintenanceSpace(4096)
                            check(dir.isDirectory || dir.mkdirs())
                            val marker=File(dir,UUID.randomUUID().toString()+".json")
                            val audit=org.json.JSONObject().put("stream_id",item.stream.toString())
                                .put("first_rejected_pts",item.missingPts).put("reason","memory_backpressure")
                                .put("elapsed_ms",item.elapsedMs).put("received",false)
                            java.io.FileOutputStream(marker).use{out->out.write(audit.toString().toByteArray());out.fd.sync()}
                            val fd=Os.open(dir.path,OsConstants.O_RDONLY,0)
                            try{Os.fsync(fd)}finally{Os.close(fd)}
                        }
                        stream=null
                    }
                    else {
                        val frame=item.frame
                        if(!anchored&&!frame.config){
                            FieldRuntime.clockAnchor(binding.eventId.toString(),binding.sourceId.toString(),item.stream.toString(),frame.pts,item.wallMs,item.elapsedMs)
                            anchored=true
                        }
                        // Frame bytes are indivisible. Only new packet boundaries change.
                        if(batch.isNotEmpty() && (size+17+frame.bytes.size>32768 || batch.size>=32))flush()
                        check(size+17+frame.bytes.size<=MediaPacket.MAX)
                        batch.add(frame);size+=17+frame.bytes.size
                        if(size>=32768)flush()
                    }
                }
                if(batch.isNotEmpty() && System.nanoTime()-since>=250000000L)flush()
            }
            flush()
        }catch(_:Exception){error="media_write_unconfirmed";enabled=false}
    }
    private fun sendLoop(){
        var sawOffline=false
        while(running.get()) {
            var confirmedThisPass=false
            try {
                if(enabled) {
                    val pressure=FieldRuntime.audioPressure(binding.eventId.toString(),binding.sourceId.toString(),base)
                    audioDeferred=audioPriority.defer(pressure.first,pressure.second)
                    // Storage/closure gates new capture; the server still decides whether exact
                    // retries of already committed data are eligible. Never relabel old bytes.
                    val next=spool.nextPending()
                    if(next==null && !collectionEnabled){
                        synchronized(this){if(!collectionEnabled && spool.nextPending()==null)enabled=false}
                    }
                    if(retry.snapshot().blocked){error="retry_review_required";collectionEnabled=false;end();enabled=false;continue}
                    if(next!=null && !collectionEnabled && needsNetwork){
                        // Local Wi-Fi may reach the server even without validated public internet.
                        if(connectivity.activeNetwork==null){
                            sawOffline=true
                            Thread.sleep(500)
                            continue
                        }
                        if(sawOffline){
                            retry.onTransportRestored()
                            sawOffline=false
                        }
                    }
                    if(retry.waitMillis()>0){Thread.sleep(250);continue}
                    if(audioDeferred && next!=null){
                        if(!audioPriority.probeAllowed(android.os.SystemClock.elapsedRealtime(),next.length())){
                            AudioTrace76.hit("video_deferred_for_audio");Thread.sleep(100);continue
                        }
                        AudioTrace76.hit("video_priority_probe");AudioTrace76.hit("video_probe_bytes",next.length())
                        if(next.length()>32768)AudioTrace76.hit("video_probe_large")
                    }
                    val file=next
                    if(file!=null){
                        val bytes=spool.read(file);val p=MediaPacket.decode(bytes);val digest=MediaPacket.digest(bytes)
                        if(!retry.beforeAttempt(digest))continue
                        val auth=credential() ?: error("credential_missing")
                        val request=Request.Builder().url("$base/api/device/events/${binding.eventId}/sources/${binding.sourceId}/media/")
                            .tag(MediaAttempt::class.java, MediaAttempt(p.sequence))
                            .header("Authorization",auth).header("X-Content-SHA256",digest).header("Accept-Encoding","identity")
                            .post(bytes.toRequestBody("application/vnd.student-safety.hevc".toMediaType())).build()
                        val maySend=synchronized(this){if(!enabled || !running.get())false else {requestInFlight=true;true}}
                        if(!maySend)continue
                        try {client.newCall(request).execute().use{r->
                            if(r.code==200 || r.code==201){
                                try {
                                check(r.header("Content-Encoding","identity")=="identity")
                                val type=r.header("Content-Type")?.toMediaTypeOrNull()
                                check(type?.type=="application" && type.subtype=="json")
                                check(r.body!=null && r.body!!.contentLength()<=8192)
                                val input=r.body!!.byteStream();val out=java.io.ByteArrayOutputStream();val buf=ByteArray(1024)
                                while(true){val n=input.read(buf);if(n<0)break;check(out.size()+n<=8192);out.write(buf,0,n)}
                                check(MediaReceipt.matches(out.toByteArray(),binding,p,bytes))
                                }catch(e:java.io.IOException){throw e}
                                catch(_:Exception){retry.failed(digest,r.code,invalidReceipt=true);return@use}
                                if(enabled && running.get() && credential()==auth){capacity.videoWriteSpace(4096);spool.confirm(file,digest);retry.succeeded(digest);if(p.terminal)terminalConfirmed=p.stream;confirmedThisPass=true;confirmed++;lastReceipt=android.os.SystemClock.elapsedRealtime()}
                            } else retry.failed(digest,r.code,r.header("Retry-After"))
                        }}catch(e:java.io.IOException){if(enabled && running.get())retry.failed(digest,null)}
                        finally {requestInFlight=false}
                    }
                }
                if(!confirmedThisPass || spool.indexedPending()?.first==0)Thread.sleep(80)
            }catch(_:InterruptedException){break}
            catch(_:Exception){if(!running.get())break;error="media_local_recovery_required";collectionEnabled=false;enabled=false;end()}
        }
    }
    fun close(){pause();running.set(false);client.dispatcher.cancelAll();sender.interrupt();disk.join(7000);sender.join(7000);check(!disk.isAlive && !sender.isAlive){"media_stop_unconfirmed"}}
}
