package safety.delivery

import android.content.Context
import safety.sender.*
import safety.sender.http.LocalHttpTransport
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

data class DeliveryView(val pending:Int,val delivered:Int,val blocked:Int,val running:Boolean,val error:String?,val compacted:Int=0,val liveBodyBytes:Long=0,val legacy:Int=0,val storage:StorageSnapshot=StorageSnapshot())

/** Foreground/process-bound sender. Android may kill this process; SQLite survives, auto-resume does not. */
class JournalAdmissionExpired:IllegalStateException("journal_admission_expired")
class AndroidDeliveryRuntime(private val context:Context,val binding:SourceBinding,private val endpoint:LocalEndpoint,catalogClosed:Boolean=false) {
    private var media:NativeMediaRelay?=null
    @Volatile private var mediaCapacityMessage="서버 영상 한도: 아직 조회하지 않음"
    fun refreshMediaCapacity(){
        valid();val auth=vault.read()?.takeIf{it.binding==binding}?.credential()?.authorization() ?: error("credential_missing")
        val client=okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(8,java.util.concurrent.TimeUnit.SECONDS).build()
        try {
            val request=okhttp3.Request.Builder().url("${endpoint.base}/api/device/events/${binding.eventId}/sources/${binding.sourceId}/media/")
                .header("Authorization",auth).header("Accept-Encoding","identity").get().build()
            client.newCall(request).execute().use { response ->
                check(response.code==200 && response.header("Content-Encoding","identity")=="identity"){"Server capacity unavailable"}
                val body=response.body ?: error("capacity_missing");check(body.contentLength()<=4096)
                val input=body.byteStream();val out=java.io.ByteArrayOutputStream();val bytes=ByteArray(1024)
                while(true){val n=input.read(bytes);if(n<0)break;check(out.size()+n<=4096);out.write(bytes,0,n)}
                val result=safety.media.MediaCapacity.parse(out.toByteArray(),binding);valid();check(vault.read()?.credential()?.authorization()==auth)
                mediaCapacityMessage=result.message()+"\n수동 조회 결과이며 다른 기기의 수집에 따라 남은 공간은 바뀔 수 있습니다."
            }
        }catch(e:Exception){mediaCapacityMessage="서버 영상 한도 확인 실패 · 기존 자료 보존";throw e}
        finally{client.connectionPool.evictAll();client.dispatcher.executorService.shutdown()}
    }
    private fun videoRelay():NativeMediaRelay {
        return media ?: NativeMediaRelay(context,binding,endpoint.base,{canCollect()},
            {if(active.get())vault.read()?.takeIf{it.binding==binding}?.credential()?.authorization() else null},capacity).also{media=it}
    }
    @Synchronized fun resumeSavedVideoOnOpen():Boolean{
        valid()
        if(binding.modality!=Modality.VIDEO)return false
        media?.let { return it.replayingSaved() }
        val directory=File(AndroidQueueStore.directory(context.noBackupFilesDir,binding),"media-v055")
        if(!directory.isDirectory || vault.read()?.binding!=binding)return false
        val relay=videoRelay()
        relay.resumeSavedOnOpen()
        return relay.replayingSaved()
    }
    @Synchronized fun replayingSavedVideo()=active.get() && media?.replayingSaved()==true
    @Synchronized fun startMedia(){
        valid();check(canCollect());check(binding.modality==Modality.VIDEO)
        videoRelay().enable()
    }
    @Synchronized fun pauseMedia(){media?.pause();SavedVideoTransfer.cancelJob(context,binding)}
    @Synchronized fun resumePendingMedia(causeChecked:Boolean){
        valid();check(binding.modality==Modality.VIDEO)
        videoRelay().resumePending(causeChecked)
        if(replayingSavedVideo()) SavedVideoTransfer.start(context,this)
    }
    fun mediaStatus()=(media?.status() ?: "영상 전송 꺼짐 · HIGH 720×1280 요청 · 자동 삭제 없음")+"\n"+mediaCapacityMessage
    fun mediaDrained()=media?.drainedAfterEnd()==true
    fun videoRecentlySaved()=media?.recentlySaved()==true
    fun videoLive()=media?.liveStatus()?:"폰 저장 대기\n서버 수신 대기"
    fun gateSummary()="active="+active.get()+" closed="+closed+" contact="+canContact()+" field="+FieldRuntime.allowed()+
        " feed="+OfflineCapture.connected()+" capacity="+capacity.snapshot().reason+" relay="+(media?.wantsFrames() ?: false)+
        " control="+(error ?: "ok")+" control_age_ms="+(android.os.SystemClock.elapsedRealtime()-checkedAt)+" "+media?.liveStatus()
    fun videoArmed()=canCollect() && media?.wantsFrames()==true
    fun mediaFrame(id:UUID?,bytes:ByteArray,pts:Long,width:Int,height:Int,config:Boolean){media?.offer(id,bytes,pts,width,height,config)}
    fun mediaEnd(){media?.end()}
    val active=AtomicBoolean(true)
    private val capacity=StorageCapacity.get(context)
    private val store=AndroidQueueStore(AndroidQueueStore.directory(context.noBackupFilesDir,binding),binding,RetentionClock.provider(context),commitGuard={valid()})
    private val vault=CredentialVault(context)
    private val http=LocalHttpTransport(nativeSource=true)
    private val controlHttp=LocalHttpTransport(nativeSource=true)
    private val guarded=object:QueueStore {
        override val eventId=binding.eventId
        override fun <T> transaction(block:(MutableList<QueueEntry>)->T):T = store.transaction {
            valid();val result=block(it);valid();result
        }
        override fun enqueue(binding:SourceBinding,requestId:UUID,body:String,digest:String):Long {
            valid();return store.enqueue(binding,requestId,body,digest)
        }
    }
    private val sender=SenderCore(guarded,CredentialProvider { requested ->
        valid();vault.read()?.takeIf{it.binding==requested}?.credential()
    },TransportPort { request ->valid();val reply=http.exchange(request);valid();reply },endpoint)
    private val terminal=File(AndroidQueueStore.directory(context.noBackupFilesDir,binding),"event-closed")
    @Volatile private var closed=catalogClosed || terminal.exists() || File(terminal.path+".bak").exists() || File(terminal.path+".new").exists()
    @Volatile private var checkedAt=0L
    @Volatile private var admission=false
    @Volatile private var nextControl=0L
    @Volatile private var controlCode79=0
    @Volatile private var controlTimeout79=false
    private val sending=AtomicBoolean(false)
    fun canContact():Boolean=active.get() && !closed && admission && android.os.SystemClock.elapsedRealtime()-checkedAt < 5000
    fun traceControl81()="http=$controlCode79/age_ms=${android.os.SystemClock.elapsedRealtime()-checkedAt}/admitted=$admission/active=${active.get()}/closed=$closed/capacity=${capacity.snapshot().collectionAllowed}"
    val previewFence81=java.util.concurrent.atomic.AtomicLong()
    fun canWaitForControl81()=active.get() && !closed && capacity.snapshot().collectionAllowed &&
        checkedAt>0 && android.os.SystemClock.elapsedRealtime()-checkedAt in 0..15000L &&
        (controlCode79==200 && admission || controlCode79==0 || controlCode79 in 500..599)
    fun canCollect():Boolean=active.get() && !closed && capacity.snapshot().collectionAllowed && (
        canContact() && FieldRuntime.allowed() || FieldRuntime.offline("audio") || FieldRuntime.offline("video"))
    private fun hint79()=CollectionHint79.resolve(closed,active.get(),controlCode79,controlTimeout79 || (admission && android.os.SystemClock.elapsedRealtime()-checkedAt>=5000),canContact(),FieldRuntime.allowed())
    fun collectionMessage()=if(hint79().code=="ready")capacity.message() else hint79().message
    fun collectionAction79()=hint79().action
    fun collectionCode79()=hint79().code
    fun retryControl79(){valid();if(!closed)nextControl=0L}
    fun refreshStorage()=capacity.refresh()
    fun reconciliationSummary()=store.reconciliationSummary()
    fun storageStatus()=capacity.snapshot()
    fun resumeCollection(){valid();check(canContact());capacity.resumeByUser();check(canContact())}
    fun <T> journalWrite(terminal:Boolean=false,action:()->T):T {
        valid()
        if(terminal){capacity.requireMaintenanceSpace();return action()}
        if(!canCollect())throw JournalAdmissionExpired()
        return capacity.fieldCollection(StorageCapacity.NEW_WRITE_RESERVE,action)
    }
    private fun control() {
        if(closed){sender.closeEvent();return}
        val credential=vault.read()?.takeIf{it.binding==binding}?.credential() ?: error("missing")
        val started=android.os.SystemClock.elapsedRealtime();nextControl=started+2000
        val observer=AndroidDeliveryHub.controlTiming
        val startWall=if(observer!=null)System.currentTimeMillis() else 0L
        val reply=try {controlHttp.exchange(SendRequest("${endpoint.base}/api/device/events/${binding.eventId}/sources/${binding.sourceId}/control/","{}",credential.authorization()))} catch(e:Exception) {
            controlCode79=0;controlTimeout79=generateSequence(e as Throwable?){it.cause}.any{it is java.net.SocketTimeoutException || it is java.util.concurrent.TimeoutException}
            observer?.invoke(startWall,android.os.SystemClock.elapsedRealtime()-started,0)
            throw e
        }
        observer?.invoke(startWall,android.os.SystemClock.elapsedRealtime()-started,reply.status)
        valid()
        controlCode79=reply.status;controlTimeout79=false
        val body=reply.decodedBody
        if(reply.status!=200 || body?.get("event_id")!=binding.eventId.toString() || body["source_id"]!=binding.sourceId.toString() || body["policy_version"]!="closure-v031" || body["state"] !in setOf("open","closed")) {
            if(reply.status !in 500..599)previewFence81.incrementAndGet()
            admission=false;sending.set(false);error="control_unconfirmed";return
        }
        if(body["state"]=="closed") closeEvent()
        else {checkedAt=started;admission=true}
    }
    @Synchronized private fun closeEvent() {
        admission=false;sending.set(false);closed=true
        val file=android.util.AtomicFile(terminal);val stream=file.startWrite()
        try{stream.write("closed-v031".toByteArray());file.finishWrite(stream)}catch(e:Exception){file.failWrite(stream);throw e}
        sender.closeEvent();error="event_closed"
    }
    @Volatile private var error:String?=null
    private var lastMaintenance=-60000L
    private var lastStorage=-1000L
    private val thread=Thread({loop()},"android-delivery-worker").apply{isDaemon=true}
    private val controlThread=Thread({
        while(active.get()){
            try{
                if(!closed && android.os.SystemClock.elapsedRealtime()>=nextControl)control()
                Thread.sleep(250)
            }catch(e:InterruptedException){break}
            catch(e:Exception){admission=false;if(active.get())try{Thread.sleep(250)}catch(_:InterruptedException){break}}
        }
    },"video-event-control").apply{isDaemon=true}
    init {try{sender.snapshot();controlThread.start();thread.start()}catch(e:Exception){active.set(false);controlHttp.close();http.close();store.close();throw e}}
    private fun valid(){if(!active.get() || Thread.currentThread().isInterrupted)throw CancellationException("Delivery stopped")}
    private fun loop(){
        while(active.get()) {
            try {
                if(android.os.SystemClock.elapsedRealtime()-lastStorage>=60000){capacity.refreshIfDue();lastStorage=android.os.SystemClock.elapsedRealtime()}
                if(closed){sender.closeEvent();error="event_closed"}
                else if(sending.get() && canContact() && store.usage().pending>0) {
                    capacity.requireMaintenanceSpace()
                    val sent=sender.flush(true,1)
                    if(sent.any{it.state==DeliveryState.DELIVERED})store.checkpointAges()
                    if(sent.any{it.code=="event_closed"})closeEvent() else error=null
                }
                val now=android.os.SystemClock.elapsedRealtime()
                if(now-lastMaintenance>=60000){maintenance();lastMaintenance=now}
                Thread.sleep(250)
            }catch(e:InterruptedException){break}
            catch(e:CancellationException){if(!active.get())break}
            catch(e:Exception){admission=false;error=(e as? DeliveryFailure)?.code ?: "delivery_failed";sending.set(false);if(!active.get())break;try{Thread.sleep(250)}catch(_:InterruptedException){break}}
        }
    }
    fun capture(records:List<String>)=captureInternal(records,false)
    internal fun replayCommittedJournal(records:List<String>)=captureInternal(records,true)
    @Synchronized private fun captureInternal(records:List<String>,committedJournal:Boolean) {
        valid();check(!closed){"event_closed"}
        records.forEach { raw->
            val envelope=MetaStatusEnvelope.parse(raw,binding)
            val body=envelope.body()
            if(store.knownIdentity(envelope.requestId,SenderCore.digest(binding,envelope.requestId,body),body))return@forEach
            if(committedJournal){capacity.requireMaintenanceSpace();sender.enqueue(binding,envelope)}
            else {check(canContact());capacity.newCollection{sender.enqueue(binding,envelope)}}
        }
    }
    /** Maintenance has no collection/control admission requirement, including CLOSED scopes. */
    fun confirmed(raw:String):Boolean {
        valid();val envelope=runCatching{MetaStatusEnvelope.parse(raw,binding)}.getOrNull() ?: return false
        return store.confirmed(envelope.requestId,SenderCore.digest(binding,envelope.requestId,envelope.body()))
    }
    @Synchronized fun maintenance(dryRun:Boolean=false):RetentionResult {
        valid()
        if(!dryRun){
            capacity.requireMaintenanceSpace()
            store.checkpointAges()
            val directory=File(AndroidQueueStore.directory(context.noBackupFilesDir,binding),"sdk-journal")
            if(File(directory,"callbacks.bin").exists()) {
                try{safety.capture.CallbackJournal(directory,recoverOnOpen=false).use{j->j.pruneConfirmed({confirmed(it)})}}
                catch(_:safety.capture.JournalBusyException){/* Active writer performs its own serial cleanup. */}
            }
        }
        return store.archiveDelivered(dryRun)
    }
    fun startSending(){valid();check(!store.reconciliationSummary().getBoolean("pending")){"Resolve pending teacher reconciliation first"};check(canContact()){ "행사 상태 확인이 필요하거나 종료된 행사입니다." };capacity.requireMaintenanceSpace();check(vault.read()?.binding==binding);sending.set(true)}
    fun pause(){sending.set(false);http.cancelInFlight()}
    fun retryBlocked(causeChecked:Boolean){
        require(causeChecked);valid();check(!closed);check(!sending.get());check(!store.reconciliationSummary().getBoolean("pending"));check(vault.read()?.binding==binding)
        sender.snapshot().filter{it.state==DeliveryState.BLOCKED}.forEach{sender.resume(it.seq)}
    }
    fun view():DeliveryView {val u=store.usage();return DeliveryView(u.pending,u.deliveredLive+u.compacted,u.blocked,sending.get(),error,u.compacted,u.bodyBytes,u.legacy,capacity.snapshot())}
    fun rowsForChecks():List<QueueEntry> {valid();val rows=sender.snapshot();valid();return rows} // never display/log bodies
    fun stop(){
        val relay=synchronized(this){active.set(false);media.also{media=null}}
        SavedVideoTransfer.cancelJob(context,binding)
        relay?.close()
        sending.set(false);controlHttp.cancelInFlight();http.cancelInFlight();thread.interrupt();controlThread.interrupt();thread.join(7500);controlThread.join(7500)
        if(thread.isAlive || controlThread.isAlive)throw DeliveryFailure("stop_unconfirmed")
        controlHttp.close();http.close();store.close()
    }
}

/** Single selected device-source scope; does not impersonate teacher login or Android account auth. */
object AndroidDeliveryHub {
    // A bounded debug collector can attach during a measured session. No identifiers or bodies.
    @Volatile internal var controlTiming:((Long,Long,Int)->Unit)?=null
    @Synchronized fun changeEndpoint(context:Context,value:String){
        check(captures==0){"Close glasses screen first"}
        LocalEndpoint(value.trim(),allowRemoteTls=true)
        runtime?.stop();runtime=null
        EndpointSettings.save(context,value)
        restore(context,EndpointSettings.load(context))
    }
    @Synchronized fun mediaFrame(id:UUID?,bytes:ByteArray,pts:Long,width:Int,height:Int,config:Boolean){runtime?.mediaFrame(id,bytes,pts,width,height,config)}
    @Synchronized fun mediaEnd(){runtime?.mediaEnd()}
    @Synchronized fun diagnoseOperatorRecovery(context:Context):JSONObject {
        check(captures==0){"Close capture before read-only diagnosis"}
        runtime?.stop();runtime=null
        StorageCapacity.get(context).pauseForOperatorRecovery()
        return OperatorRecovery(context.noBackupFilesDir).diagnose()
    }
    @Synchronized fun prepareOperatorRecovery(context:Context,confirmed:Boolean,checkpoint:(String)->Unit={}):JSONObject {
        check(confirmed && captures==0){"Close capture and confirm preservation"}
        runtime?.stop();runtime=null
        val capacity=StorageCapacity.get(context);capacity.pauseForOperatorRecovery();capacity.requireRecoverySpace()
        return OperatorRecovery(context.noBackupFilesDir,checkpoint).prepare(true)
    }
    @Synchronized fun commitOperatorRecovery(context:Context,id:String,confirmed:Boolean,checkpoint:(String)->Unit={}):JSONObject {
        check(confirmed && captures==0);check(runtime==null)
        val capacity=StorageCapacity.get(context);capacity.pauseForOperatorRecovery();capacity.requireRecoverySpace()
        capacity.recoverAuditByUser(true,id,checkpoint)
        return OperatorRecovery(context.noBackupFilesDir,checkpoint).commit(id,true)
    }
    @Synchronized fun importRecoveredCredential(context:Context,bytes:ByteArray,endpoint:LocalEndpoint=EndpointSettings.load(context)) {
        check(captures==0 && RecoveryPaths.status(context.noBackupFilesDir).getString("phase")=="complete")
        val value=ImportedCredential.parse(bytes);val b=value.binding
        check(!AndroidQueueStore.directory(context.noBackupFilesDir,b).exists()){"New source required; existing records preserved"}
        LocalHttpTransport().use { http->
            val r=http.exchange(SendRequest("${endpoint.base}/api/device/events/${b.eventId}/sources/${b.sourceId}/control/","{}",value.credential().authorization()))
            val body=r.decodedBody
            check(r.status==200 && body?.get("event_id")==b.eventId.toString() && body["source_id"]==b.sourceId.toString() && body["policy_version"]=="closure-v031" && body["state"]=="open"){"New configuration not verified"}
        }
        importCredential(context,bytes,endpoint,true)
    }
    @Synchronized fun storedScopes(context:Context,offset:Int=0)=StoredHistory(context.noBackupFilesDir).list(offset)
    @Synchronized fun storedRecords(context:Context,key:String,offset:Int=0,unconfirmedOnly:Boolean=true)=
        StoredHistory(context.noBackupFilesDir).snapshot(key,offset,unconfirmedOnly)
    @Synchronized fun reconcileStored(context:Context,key:String,selected:UUID,username:String,password:CharArray,
        endpoint:LocalEndpoint=EndpointSettings.load(context)):JSONObject {
        try {
            check(captures==0){"Close capture screen before reconciliation"}
            val history=StoredHistory(context.noBackupFilesDir);val binding=history.inactive(key,true)
            check(runtime?.binding!=binding){"Inactive scope required"}
            // A browse never migrates. Old schemas require a separately reviewed migration.
            check(history.snapshot(key).getInt("schema_version")==3){"history_migration_required"}
            val capacity=StorageCapacity.get(context);capacity.pauseForTransition();runtime?.pause();capacity.requireMaintenanceSpace()
            return AndroidQueueStore(AndroidQueueStore.directory(context.noBackupFilesDir,binding),binding,
                RetentionClock.provider(context),commitGuard={history.inactive(key,true)}).use{
                TeacherReconciliation.run(it,endpoint,username,password,selected)
            }
        } finally {password.fill('\u0000')}
    }
    @Synchronized fun reconcile(context:Context,username:String,password:CharArray,selected:UUID?=null,
        endpoint:LocalEndpoint=EndpointSettings.load(context),checkpoint:(String)->Unit={},expectedBinding:SourceBinding?=null):JSONObject {
        try {
            check(captures==0){"Close capture screen before reconciliation"}
            val transition=ScopeTransition(context);val credential=transition.restorable() ?: error("No scope")
            check(expectedBinding==null || credential.binding==expectedBinding){"reconciliation_scope_changed"}
            val capacity=StorageCapacity.get(context);capacity.pauseForTransition();capacity.requireMaintenanceSpace()
            runtime?.stop();runtime=null
            try {
                return AndroidQueueStore(AndroidQueueStore.directory(context.noBackupFilesDir,credential.binding),credential.binding,
                    RetentionClock.provider(context),checkpoint=checkpoint).use{store->TeacherReconciliation.run(store,endpoint,username,password,selected,checkpoint)}
            } finally {
                app=context.applicationContext
                runtime=AndroidDeliveryRuntime(context.applicationContext,credential.binding,endpoint,transition.closed(credential.binding))
            }
        } finally {password.fill('\u0000')}
    }
    class CaptureScope internal constructor(internal val runtime:AndroidDeliveryRuntime,val directory:File)
    @Volatile private var runtime:AndroidDeliveryRuntime?=null
    private var captures=0
    private var app:Context?=null
    @Synchronized fun current()=runtime
    /** Read the published binding without waiting behind a video frame's disk I/O. */
    fun audioBindingMatches(event:String?,source:String):Boolean {
        val selected=runtime ?: return false
        val binding=selected.binding
        return binding.eventId.toString()==event && binding.sourceId.toString()==source &&
                selected.active.get() && runtime===selected
    }
    @Synchronized fun isCurrent(value:AndroidDeliveryRuntime)=runtime===value && value.active.get()
    @Synchronized fun canCollect()=runtime?.canCollect()==true
    @Synchronized fun collectionMessage()=runtime?.collectionMessage() ?: "기기 설정과 행사 상태를 확인해 주세요. 기존 기록은 보존됩니다."
    fun <T> journalWrite(scope:CaptureScope?,terminal:Boolean=false,action:()->T):T {
        check(scope!=null)
        synchronized(this){check(runtime===scope.runtime && scope.runtime.active.get())}
        return scope.runtime.journalWrite(terminal,action)
    }
    @Synchronized fun restore(context:Context,endpoint:LocalEndpoint=EndpointSettings.load(context)):Boolean {
        RecoveryPaths.requireReady(context.noBackupFilesDir)
        if(runtime!=null)return true
        app=context.applicationContext
        val transitions=ScopeTransition(context)
        val credential=transitions.restorable() ?: return false
        runtime=AndroidDeliveryRuntime(context.applicationContext,credential.binding,endpoint,transitions.closed(credential.binding));return true
    }
    /** Must leave the camera screen first. Old journal namespaces can never be relabelled to a new source. */
    @Synchronized fun importCredential(context:Context,bytes:ByteArray,endpoint:LocalEndpoint=EndpointSettings.load(context),preservationConfirmed:Boolean=false) {
        val value=ImportedCredential.parse(bytes);check(captures==0){"Close capture screen before changing source"}
        check(preservationConfirmed){"Confirm preservation before switching"}
        val capacity=StorageCapacity.get(context);capacity.pauseForTransition();capacity.requireMaintenanceSpace()
        val transitions=ScopeTransition(context)
        // The old worker also takes the callback journal lock for maintenance.
        // Quiesce it before switch validates the old catalog and snapshots the journal.
        runtime?.stop();runtime=null
        val selected=transitions.switch(value,true){}
        app=context.applicationContext
        runtime=AndroidDeliveryRuntime(context.applicationContext,selected.binding,endpoint,transitions.closed(selected.binding))
    }
    @Synchronized fun recoverTransition(context:Context,endpoint:LocalEndpoint=EndpointSettings.load(context)):Boolean {
        check(captures==0){"Close capture screen before recovery"}
        val capacity=StorageCapacity.get(context);capacity.pauseForTransition();capacity.requireMaintenanceSpace()
        val transitions=ScopeTransition(context);val selected=transitions.recover{runtime?.stop();runtime=null} ?: return false
        app=context.applicationContext;runtime=AndroidDeliveryRuntime(context.applicationContext,selected.binding,endpoint,transitions.closed(selected.binding));return true
    }
    @Synchronized fun attach():CaptureScope? {
        val owner=runtime ?: return null;check(owner.canCollect()){ "행사 상태 확인이 필요합니다." };captures++
        return CaptureScope(owner,File(AndroidQueueStore.directory(app!!.noBackupFilesDir,owner.binding),"sdk-journal"))
    }
    @Synchronized fun release(scope:CaptureScope?){if(scope!=null){check(captures>0);captures--}}
    fun record(scope:CaptureScope?,records:List<String>){
        if(scope==null)return // unbound diagnostics remain local; never import them into a later source
        synchronized(this){if(runtime!==scope.runtime || !scope.runtime.active.get())throw CancellationException("Old capture scope")}
        scope.runtime.replayCommittedJournal(records)
    }
    fun confirmed(scope:CaptureScope?,raw:String):Boolean {
        if(scope==null)return false
        synchronized(this){if(runtime!==scope.runtime || !scope.runtime.active.get())return false}
        return scope.runtime.confirmed(raw)
    }
    @Synchronized fun logout(context:Context){
        // Revoke scope before waiting. In-flight late response cannot commit locally.
        check(captures==0){"Close capture screen before logout"}
        val old=runtime;old?.active?.set(false)
        ScopeTransition(context).logout{old?.stop();runtime=null}
    }
    @Synchronized fun closeForProcess(){runtime?.stop();runtime=null}
}
