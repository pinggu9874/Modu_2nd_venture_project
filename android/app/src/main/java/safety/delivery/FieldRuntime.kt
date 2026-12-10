package safety.delivery

import android.content.Context
import android.media.*
import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONArray
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import android.net.ConnectivityManager
import android.net.Network
import java.net.URL
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import android.util.Base64

/** Explicitly armed only by visible teacher action. Process restart never starts sensors. */
object FieldRuntime {
    @Volatile var running=false
    @Volatile var admission=false
    @Volatile var wantGlassesAudio=false
    @Volatile var status="중지 · 실기기 검증 대기"
    @Volatile var notices=JSONArray()
        private set
    private val noticeSignal=NoticeSignal77()
    internal fun addNoticeObserver(observer:()->Unit){noticeSignal.add(observer)}
    internal fun removeNoticeObserver(observer:()->Unit){noticeSignal.remove(observer)}
    internal fun clearUnauthorizedNotices(expectedEpoch:Long,code:Int):Boolean{
        if(code !in setOf(401,403,404,410))return false
        return publishNotices(expectedEpoch,JSONArray())
    }
    @Synchronized private fun publishNotices(expectedEpoch:Long?,value:JSONArray):Boolean{
        if(expectedEpoch!=null && (expectedEpoch!=epoch || !running))return false
        notices=value
        if(expectedEpoch!=null)context?.let{UiNoticeProbe77.feed(it,value)}
        noticeSignal.changed()
        return true
    }
    @Volatile var outputDeviceId=0
    private var context:Context?=null
    private var config:JSONObject?=null
    private val seq=AtomicLong(0)
    @Volatile private var epoch=0L
    @Volatile private var videoSource=""
    @Volatile private var clockAnchorSupported=false
    @Volatile private var storageFault=false
    val captureGeneration=AtomicLong()
    val previewFence81=AtomicLong()
    private var boot=UUID.randomUUID().toString()
    private val io=Executors.newSingleThreadScheduledExecutor()
    private val packetIo=Executors.newSingleThreadScheduledExecutor()
    @Volatile internal var benchHttpNs=0L
    private val packetGate=Any()
    private val teleGate=Any()
    private val offlineIo=Executors.newSingleThreadScheduledExecutor()
    private val telemetryIo=Executors.newSingleThreadScheduledExecutor()
    private val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(4,java.util.concurrent.TimeUnit.SECONDS).readTimeout(5,java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(9,java.util.concurrent.TimeUnit.SECONDS).build()
    private val suspects=linkedSetOf<File>()
    private var lastNoticeCount=0
    @Volatile private var online=true
    @Volatile private var connectivity:ConnectivityManager.NetworkCallback?=null
    private fun watchNetwork(ctx:Context){
        val cm=ctx.getSystemService(ConnectivityManager::class.java)
        online=cm.activeNetwork!=null
        if(connectivity!=null)return
        val callback=object:ConnectivityManager.NetworkCallback(){
            private val route=DefaultRoute(cm.activeNetwork)
            private fun changed(){
                previewFence81.incrementAndGet()
                admission=false
                http.connectionPool.evictAll()
                OfflineCapture.disconnect()
                online=route.selected!=null
                if(online && running)io.execute{if(running && connectivity===this)cycle()}
            }
            override fun onAvailable(network:Network){if(connectivity===this && route.transition(network))changed()}
            override fun onLost(network:Network){if(connectivity===this && route.lost(network,cm.activeNetwork))changed()}
        }
        connectivity=callback
        try{cm.registerDefaultNetworkCallback(callback)}catch(e:Exception){connectivity=null;throw e}
    }
    @Volatile private var telemetryInput=false
    fun telemetryInputEnabled()=telemetryInput
    // Complete any in-flight location/status enqueue before returning. Issued receipts
    // and existing senders remain active so the final real fix can still be confirmed.
    @Synchronized fun quiesceTelemetry(){telemetryInput=false}
    @Volatile private var profileReady=false
    @Volatile private var requestedMiB=256
    private var profileRequest=""
    @Volatile private var startProblem=""
    private var sampledAt=0L
    private var lastBytes=0L
    @Volatile private var eta="측정 중"
    private var warned=false
    private var warnedTime=false
    private var capacityRate=0.0
    private val storageIo=Executors.newSingleThreadScheduledExecutor()
    fun profileLabel():String{
        if(!running)return ""
        val snap=context?.let{StorageCapacity.get(it).snapshot()}?:return ""
        val marker=if(snap.bytes>=PhoneProfile.limit(requestedMiB))" · 한도 도달 · 신규 수집 중지" else if(snap.bytes>=PhoneProfile.warning(requestedMiB))" · 80% 이상 저장 경고" else ""
        return "프로필 ${PhoneProfile.label(requestedMiB)} · 사용 ${snap.bytes/PhoneProfile.MIB}MiB · 남은 수집 시간 "+eta+
            marker+(if(startProblem.isEmpty())"" else " · "+startProblem)
    }
    @Synchronized fun observeCapacity(ctx:Context){
        if(!profileReady)return
        val snap=StorageCapacity.get(ctx).snapshot()
        val t=SystemClock.elapsedRealtime()
        if(sampledAt==0L){sampledAt=t;lastBytes=snap.bytes}
        if(t-sampledAt>=30000 && snap.bytes!=lastBytes){
            val rate=(snap.bytes-lastBytes)*1000.0/(t-sampledAt)
            if(rate>0){
                capacityRate=if(capacityRate==0.0)rate else .6*rate+.4*capacityRate
                ctx.getSharedPreferences("field-capacity-forecast",Context.MODE_PRIVATE).edit()
                    .putFloat("bytes_per_second",capacityRate.toFloat()).putLong("sampled_at",System.currentTimeMillis()).apply()
            }
            val usable=minOf(PhoneProfile.limit(requestedMiB)-snap.bytes,(snap.freeBytes-64*PhoneProfile.MIB).coerceAtLeast(0))
            val mins=if(wantGlassesAudio && !AudioInbox.hasRecentInput())null else PhoneProfile.minutesLeft(usable,0,capacityRate)
            eta=mins?.let{"약 ${it}분"}?:"측정 중"
            if(mins!=null && mins<=30 && !warnedTime){FieldService.notifyAlert(ctx,1);warnedTime=true}
            sampledAt=t;lastBytes=snap.bytes
        }
        if(snap.bytes>=PhoneProfile.warning(requestedMiB) && !warned){FieldService.notifyStorage(ctx,requestedMiB);warned=true}
        if(snap.bytes>=PhoneProfile.limit(requestedMiB)){eta="0분 · 신규 수집 중지"}
    }
    private fun refreshCapacity(){
        if(!running || !profileReady)return
        val ctx=context?:return
        StorageCapacity.get(ctx).refreshIfDue()
        observeCapacity(ctx)
    }
    private fun armProfile(ctx:Context,c:JSONObject,feed:JSONObject,gen:Long):Boolean{
        val selected=feed.optJSONObject("storage_profile")
        val advertised=feed.optJSONObject("capabilities")
        if(selected==null || (advertised!=null && !advertised.optBoolean("storage_start",false))){
            startProblem="서버가 수집 전 저장 프로필 확인을 지원하지 않습니다 · 호환 서버 연결 필요 · 보존 자료 유지"
            return false
        }
        val mib=selected.getInt("mib")
        if(profileReady){check(requestedMiB==mib);return true}
        requestedMiB=mib
        val cap=StorageCapacity.get(ctx);val free=cap.availableForStart()
        if(!PhoneProfile.canStart(mib,free)){
            startProblem="시작 차단 · 필요 ${PhoneProfile.required(mib)/PhoneProfile.MIB}MiB / 여유 ${free/PhoneProfile.MIB}MiB"
            return false
        }
        val id=profileRequest
        val req=JSONObject().put("request_id",id).put("session_id",c.getString("session_id")).put("mib",mib).put("free_bytes",free)
        val (code,r)=request(c,"location","storage-start",req)
        if(code!=200 || r==null || r.optInt("mib")!=mib || r.optString("event_id")!=c.getString("event_id") ||
            r.optString("session_id")!=c.getString("session_id") || r.optString("source_id")!=c.getJSONObject("channels").getJSONObject("location").getString("source_id") || r.optString("request_id")!=id){
            startProblem="시작 전 서버 확인 필요 ($code)";return false
        }
        if(!running || epoch!=gen || id!=profileRequest)return false
        // Only the feed executor activates a profile. Stop can invalidate this generation immediately.
        cap.activateProfile(mib)
        synchronized(this){
            if(!running || epoch!=gen || id!=profileRequest)return false
            if(wantGlassesAudio)AudioInbox.start(ctx,c)
            startProblem="";profileReady=true
        }
        return true
    }
    private val indexGate=Any()
    private val rebuildIo=Executors.newSingleThreadExecutor()
    private var indexGeneration=0L
    private var building:File?=null
    private val touched=mutableSetOf<File>()
    private var indexScope:File?=null
    private var queue=DispatchQueue()
    internal fun audioPressure(event:String,source:String,origin:String):Pair<Int,Long>{
        val c=config?:return 0 to 0L
        if(!running || c.optString("event_id")!=event || videoSource!=source ||
            c.optString("origin").trimEnd('/')!=origin.trimEnd('/'))return 0 to 0L
        return synchronized(indexGate){queue.audioPressure(System.currentTimeMillis())}
    }

    private fun entry(file:File, body:JSONObject, retry:JSONObject?=null) = DispatchQueue.Entry(file,
        body.getString("kind"), Instant.parse(body.getString("observed_at")), retry?.getLong("next") ?: 0L,
        retry?.getBoolean("blocked") ?: false)
    internal fun published(file:File,body:JSONObject){
        val scope=if(file.parentFile?.name in setOf("location","audio"))file.parentFile?.parentFile else file.parentFile
        // Existing recovered audio may already have an acknowledgement. New publications cannot.
        val item=entry(file,body)
        synchronized(indexGate){
            if(building==scope)touched.add(file)
            if((indexScope==scope || building==scope) && file !in suspects)queue.add(item)
        }
    }
    private fun resetIndex()=synchronized(indexGate){
        indexGeneration++;indexScope=null;building=null;touched.clear();queue=DispatchQueue();suspects.clear()
    }
    private fun scheduleIndex(store:FieldStore,c:JSONObject) {
        val dir=store.base(c)
        synchronized(indexGate) {
            if(indexScope==dir || building==dir)return
            val generation=indexGeneration
            building=dir
            touched.clear()
            rebuildIo.execute {
                try {
                    val files=(store.items(c).toSet()+store.ledger.paths(dir)).sortedBy { it.parentFile?.name!="location" }
                    for(file in files) {
                        if(synchronized(indexGate){generation!=indexGeneration || building!=dir})return@execute
                        var damaged=false
                        val pending=try {
                            if(!file.exists() && store.tomb(c.getString("session_id"),file.name.removeSuffix(".enc")).exists())null
                            else {
                                val item=store.read(file)
                                val body=item.getJSONObject("body")
                                check(body.getString("request_id")+".enc"==file.name && body.getString("session_id")==c.getString("session_id") &&
                                      item.getString("digest")==FieldStore.digest(body))
                                if(store.confirmed(c,file,body,item.getString("channel")))null else entry(file,body,store.retry(file))
                            }
                        }catch(_:Exception){damaged=true;null}
                        synchronized(indexGate) {
                            if(generation!=indexGeneration || building!=dir)return@execute
                            if(file !in touched){
                                if(damaged)suspects.add(file) else if(pending!=null)queue.add(pending)
                            }
                        }
                    }
                    synchronized(indexGate){
                        if(generation==indexGeneration && building==dir){indexScope=dir;building=null;touched.clear()}
                    }
                }catch(_:Exception){
                    synchronized(indexGate){if(generation==indexGeneration){
                        building=null;senderHealthy=false;admission=false
                        status="기존 보관함 목록 확인 필요 · 원본 보존"
                    }}
                }
            }
        }
    }

    private fun loadIndex(store:FieldStore,c:JSONObject) {
        scheduleIndex(store,c)
        // Maintenance commands operate on a complete inventory. Live telemetry
        // can run immediately and the old authenticated inventory joins it in order.
        rebuildIo.submit {}.get()
        check(synchronized(indexGate){indexScope==store.base(c)}){"queue_inventory_incomplete"}
    }

    @Volatile private var senderHealthy=true
    @Volatile private var queueSummary="미확인 대조 중"
    @Volatile private var workerStarted=false
    @Volatile private var feedAt=0L
    @Volatile private var intentValid:()->Boolean={true}
    @Synchronized fun start(c:Context,glassesAudio:Boolean,active:()->Boolean={true}){
        if(!active())return
        intentValid=active
        check(!running);context=c.applicationContext;config=FieldStore(c).config()?:error("configuration_required")
        AudioTrace76.start(c,config!!.getString("session_id"))
        watchNetwork(c);sampledAt=0;capacityRate=0.0;warned=false;warnedTime=false;startProblem="";eta="측정 중";requestedMiB=256;profileReady=false;profileRequest=UUID.randomUUID().toString();resetIndex();wantGlassesAudio=glassesAudio;check(!glassesAudio||config!!.getJSONObject("channels").has("audio")){"audio_channel_required"}
        epoch++;senderHealthy=true;queueSummary="미확인 대조 중";storageFault=false;videoSource="";boot=UUID.randomUUID().toString();seq.set(0);admission=false;telemetryInput=true;running=true;status="서버 수집 허용 확인 중"
        if(!workerStarted){workerStarted=true;io.scheduleWithFixedDelay({cycle()},0,2,java.util.concurrent.TimeUnit.SECONDS)
            storageIo.scheduleWithFixedDelay({runCatching{refreshCapacity()}},1,2,java.util.concurrent.TimeUnit.SECONDS)
            scheduleLane(false,0);scheduleLane(true,10);offlineIo.scheduleWithFixedDelay({if(running && online)runCatching{context?.let{drainOffline(it)}}},2,2,java.util.concurrent.TimeUnit.SECONDS)}
    }
    @Synchronized fun stop(){telemetryInput=false;captureGeneration.incrementAndGet();profileReady=false;OfflineCapture.clear();connectivity?.let{context?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it)};connectivity=null;AudioInbox.stop();epoch++;running=false;publishNotices(null,JSONArray());admission=false;wantGlassesAudio=false;status="수집 중지 · 미확인 기록 보존"}
    fun audioEnabled()=wantGlassesAudio&&allowed()&&AndroidDeliveryHub.audioBindingMatches(config?.optString("event_id"),videoSource)
    fun traceGate81()="generation=${captureGeneration.get()} running=$running online=$online profile=$profileReady storage_fault=$storageFault admission=$admission healthy=$senderHealthy feed_age_ms=${SystemClock.elapsedRealtime()-feedAt} feed_fresh=${OfflineCapture.connected()}"
    fun canWaitForFeed81()=intentValid() && running && online && profileReady && senderHealthy && !storageFault &&
        feedAt>0 && SystemClock.elapsedRealtime()-feedAt in 0..15000L
    fun allowed()=intentValid()&&running&&profileReady&&!storageFault&&admission&&online&&OfflineCapture.connected() && context?.let{StorageCapacity.get(it).snapshot().collectionAllowed}==true
    fun offline(ch:String)=intentValid()&&running&&profileReady&&!storageFault&&senderHealthy&&OfflineCapture.allowed(ch) && context?.let{StorageCapacity.get(it).snapshot().collectionAllowed}==true
    fun transportLabel()=if(running)OfflineCapture.label() else "수집 중지"
    private fun body(kind:String,payload:JSONObject,observed:String=Instant.now().toString())=JSONObject().put("request_id",UUID.randomUUID().toString()).put("session_id",config!!.getString("session_id")).put("boot_id",boot).put("sequence",seq.getAndIncrement()).put("monotonic_ms",SystemClock.elapsedRealtime()).put("observed_at",observed).put("kind",kind).put("payload",payload)
    @Synchronized fun location(lat:Double,lon:Double,accuracy:Double,wallTime:Long){if(!telemetryInput || (!allowed() && !offline("location")))return;check(FieldPolicy.validLocation(lat,lon,accuracy));try{val packet=body("location",JSONObject().put("lat",lat).put("lon",lon).put("accuracy_m",accuracy),Instant.ofEpochMilli(wallTime).toString());if(allowed())FieldStore(context!!).enqueue(config!!,"location",packet) else OfflineCapture.capture("location"){packet}}catch(_:Exception){storageFault=true;admission=false;status="저장 실패 · 수집 차단 · 원본 보존"}}
    @Synchronized fun health(battery:Int,permission:String,connection:String,details:JSONObject=JSONObject()){
        if(!telemetryInput || (!allowed() && !offline("status")))return
        try{
            val payload=JSONObject(details.toString()).put("battery_percent",battery.coerceIn(0,100)).put("permission",permission).put("connection",connection)
            val packet=body("status",payload)
            if(allowed())FieldStore(context!!).enqueue(config!!,"location",packet) else OfflineCapture.capture("status"){packet}
        }catch(_:Exception){admission=false;status="상태 저장 실패 · 수집 차단"}
    }
    fun pcm(buffer:java.nio.ByteBuffer,pts:Long){
        AudioTrace76.hit("callback")
        if(!wantGlassesAudio){AudioTrace76.hit("drop_not_requested");return}
        if(allowed())AudioInbox.receive(buffer,pts)
        else if(offline("audio") && AndroidDeliveryHub.audioBindingMatches(config?.optString("event_id"),videoSource)){
            try{OfflineCapture.pcm(buffer,pts){body("audio",it)};AudioTrace76.hit("offline_stored")}catch(_:Exception){AudioTrace76.hit("drop_offline_exception");storageFault=true;status="오프라인 음성 저장 실패 · 수집 중지"}
        }else AudioTrace76.hit("drop_policy")
    }
    @Synchronized fun clockAnchor(eventId:String,sourceId:String,streamId:String,pts:Long,wallMs:Long,elapsedMs:Long){
        if(!clockAnchorSupported||!allowed()||config?.optString("event_id")!=eventId||videoSource!=sourceId)return
        try{
            val payload=JSONObject().put("video_source_id",sourceId).put("stream_id",streamId)
                .put("first_pts_us",pts).put("phone_elapsed_ms",elapsedMs).put("anchor_error_ms",1)
                .put("basis","phone_callback_receipt")
            val packet=body("clock_anchor",payload,Instant.ofEpochMilli(wallMs).toString()).put("monotonic_ms",elapsedMs)
            FieldStore(context!!).enqueue(config!!,"location",packet)
        }catch(_:Exception){storageFault=true;admission=false;status="영상 시각 기준 저장 실패 · 원본 보존"}
    }
    fun drainOffline(ctx:Context):Int{
        val store=FieldStore(ctx);val c=store.config()?:return 0
        return OfflineCapture.drain(store,c){b,ticket->request(c,"location","offline-deposit",b,ticket=ticket)}
    }
    private fun request(c:JSONObject,channel:String,suffix:String,body:JSONObject?=null,mediaType:String="application/json",ticket:String?=null,encoded:String?=null):Pair<Int,JSONObject?>{
        val ch=c.getJSONObject("channels").getJSONObject(channel);val path="/api/device/events/${c.getString("event_id")}/sources/${ch.getString("source_id")}/$suffix/"
        val builder=Request.Builder().url(c.getString("origin").trimEnd('/')+path).header("Authorization","Device "+ch.getString("token"))
        if(body!=null){
            val raw=encoded ?: body.toString();builder.post(raw.toRequestBody(mediaType.toMediaType()))
            if(ticket!=null)builder.header("X-Offline-Ticket",ticket)
            if(ticket!=null||suffix=="field-packets-batch")builder.header("X-Content-SHA256",FieldStore.wire(raw))
        }
        if(suffix=="field-packets-batch")benchHttpNs=System.nanoTime()
        return http.newCall(builder.build()).execute().use{res->
            val bytes=res.body?.byteStream()?.readNBytes(65537) ?: ByteArray(0);check(bytes.size<=65536)
            res.code to runCatching{JSONObject(String(bytes))}.getOrNull()
        }
    }
    private fun cycle(){if(!running)return;val generation=epoch;val c=config?:return;val ctx=context?:return;val store=FieldStore(ctx)
        val networkGeneration=OfflineCapture.generation
        try{
            val sent=SystemClock.elapsedRealtime()
            val (code,feed)=request(c,"location","field-feed")
            if(generation!=epoch||!running||networkGeneration!=OfflineCapture.generation)return
            if(code==200&&feed!=null&&feed.optString("session_id")==c.getString("session_id")&&feed.optString("event_id")==c.getString("event_id")){
                val permit=feed.getBoolean("collect_allowed")
                if(!permit)captureGeneration.incrementAndGet()
                if(permit && !profileReady){
                    // Allocation, key access and recovery can outlast a permission heartbeat.
                    // Do not publish an online or offline grant acquired before that work.
                    admission=false
                    if(armProfile(ctx,c,feed,generation)){
                        status="저장 준비 완료 · 서버 수집 허용 재확인 중"
                        io.execute{if(running && epoch==generation)cycle()}
                    }else status="새 수집 차단 · "+startProblem
                    return
                }
                OfflineCapture.feed(ctx,c,feed,sent,networkGeneration)
                videoSource=feed.optString("video_source_id")
                clockAnchorSupported=feed.optInt("clock_anchor_version",0)==1
                feedAt=SystemClock.elapsedRealtime()
                admission=senderHealthy && !storageFault && permit && armProfile(ctx,c,feed,generation) &&
                    OfflineCapture.connected() && StorageCapacity.get(ctx).snapshot().collectionAllowed
                status=(if(admission)"수집 허용" else "새 수집 차단")+" · "+queueSummary+(if(wantGlassesAudio&&!audioEnabled())" · 영상 출처·행사 연결 확인 필요" else "")
                if(!publishNotices(generation,feed.getJSONArray("notices")))return
                NoticeRecovery83.schedule(store,c,notices,{running && epoch==generation && config===c}){query->request(c,"location","field-feed",query)}
                deliverAlerts(ctx,c,store)
            }else{if(code !in 500..599)previewFence81.incrementAndGet();if(code in setOf(401,403,404,410)){captureGeneration.incrementAndGet();OfflineCapture.clear();clearUnauthorizedNotices(generation,code)} else OfflineCapture.disconnect();admission=false;status="인증·연결 확인 필요 ($code) · 기록 보존"}
        }catch(e:Exception){
            if(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))android.util.Log.w("Demo74Field","feed failed "+e.javaClass.simpleName+" at "+e.stackTrace.firstOrNull{it.className.startsWith("safety.")}?.methodName)
            if(generation!=epoch||!running||networkGeneration!=OfflineCapture.generation)return
            OfflineCapture.disconnect();admission=false;status="연결·보관함 확인 필요 · 기록 보존"
        }
    }
    private fun scheduleLane(audio:Boolean,delay:Long){
        val lane=if(audio)packetIo else telemetryIo
        lane.schedule({val more=sendCycle(audio);scheduleLane(audio,if(more)0 else 350)},delay,java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    private fun sendCycle(audio:Boolean):Boolean{
        if(!intentValid() || !running || !online || !OfflineCapture.connected())return false
        val gen=epoch;val c=config?:return false;val ctx=context?:return false
        return try{synchronized(if(audio)packetGate else teleGate){
            val store=FieldStore(ctx);scheduleIndex(store,c)
            if(gen!=epoch || !running)return false
            val count=synchronized(indexGate){suspects.size}
            if(count>=10){senderHealthy=false;admission=false;status="확인 필요 ${count}건 · 수집 중지";return false}
            val selected=synchronized(indexGate){if(audio)queue.audio(System.currentTimeMillis(),16) else queue.telemetry(System.currentTimeMillis())}
            if(selected.isNotEmpty()){
                if(audio)sendAudio(store,c,selected) else for(file in selected){
                    if(!online || !running || epoch!=gen)break
                    sendPacket(store,c,file)
                }
            }
            synchronized(indexGate){
                val blocked=queue.blocked
                queueSummary=(if(building!=null)"기존 기록 대조 중 · 현재 " else "")+"미확인 ${queue.size} · 차단 ${blocked} · 확인 필요 ${suspects.size} "+suspects.take(3).joinToString{it.name.removeSuffix(".enc")}
                if(blocked+suspects.size>lastNoticeCount)FieldService.notifyAlert(ctx,1)
                lastNoticeCount=blocked+suspects.size
            }
            selected.isNotEmpty()
        }}catch(_:java.io.IOException){false}catch(_:Exception){if(gen==epoch){senderHealthy=false;admission=false;status="전송 보관함 확인 필요 · 기록 보존"};false}
    }
    fun drainAudio(ctx:Context,limit:Int):Int=synchronized(packetGate){
        require(limit in 1..64);check(!running)
        val store=FieldStore(ctx);val c=store.config()?:error("missing_audio_scope")
        loadIndex(store,c)
        val selected=synchronized(indexGate){queue.audio(System.currentTimeMillis(),limit)}
        for(group in selected.chunked(16))sendAudio(store,c,group)
        val attempted=selected.size
        AudioInbox.notice="보존 음성 전송 시도 ${attempted}건 · 원본 보존"
        attempted
    }
    fun checkPending(ctx:Context,ids:JSONArray,resend:Boolean):JSONArray=synchronized(packetGate){
        check(!running && ids.length() in 1..32)
        val store=FieldStore(ctx);val c=store.config()?:error("missing_config")
        val out=JSONArray()
        for(i in 0 until ids.length()){
            val id=UUID.fromString(ids.getString(i)).toString()
            val f=store.locate(c,id)
            val item=store.read(f);val b=item.getJSONObject("body");val digest=FieldStore.digest(b)
            check(digest==item.getString("digest") && b.getString("request_id")==id && b.getString("session_id")==c.getString("session_id"))
            val ch=item.getString("channel");val source=c.getJSONObject("channels").getJSONObject(ch).getString("source_id")
            val ack=File(f.path+".receipt.enc")
            if(resend && store.receipt(f)==null)sendPacket(store,c,f)
            var serverDigest=""
            if(store.receipt(f)!=null){
                val r=store.receipt(f)!!;val wire=java.security.MessageDigest.getInstance("SHA-256").digest(b.toString().toByteArray()).joinToString(""){"%02x".format(it)}
                // The server's sorted JSON and Android JSONObject.quote can escape strings differently.
                // wire_sha256 binds the actual transmitted bytes. Compare the server digest to the DB receipt.
                serverDigest=r.getString("digest")
                check(serverDigest.matches(Regex("[0-9a-f]{64}")) && r.getString("wire_sha256")==wire && r.getString("request_id")==id && r.getString("source_id")==source && r.getString("session_id")==c.getString("session_id"))
            }
            out.put(JSONObject().put("id",id).put("source",source).put("kind",b.getString("kind")).put("digest",digest).put("server_digest",serverDigest).put("received",store.receipt(f)!=null))
        }
        out
    }
    private data class Attempt(val file:File,val channel:String,val body:JSONObject,val retry:JSONObject){val wire=body.toString()}
    private fun retryState(store:FieldStore, a:Attempt){
        store.ledger.retries(listOf(a.file to a.retry))
        synchronized(indexGate){if(building!=null)touched.add(a.file);queue.retry(a.file,a.retry.getLong("next"),a.retry.getBoolean("blocked"))}
    }
    private fun prepare(store:FieldStore,c:JSONObject,file:File,states:Map<File,FieldLedger.DispatchState>?=null):Attempt? {
        val saved=states?.get(file)
        val receipt=if(states==null)store.receipt(file) else store.receipt(file,saved?.ack)
        if(receipt!=null){
            synchronized(indexGate){if(building!=null)touched.add(file);queue.remove(file)}
            return null
        }
        val prior=if(states==null)store.retry(file) else saved?.retry ?: store.legacyRetry(file)
        val retry=prior ?: JSONObject().put("next",0).put("attempt",0).put("blocked",false)
        if(retry.getBoolean("blocked") || retry.getLong("next")>System.currentTimeMillis())return null
        val item=store.read(file)
        val body=item.getJSONObject("body")
        if(android.os.Build.HARDWARE in setOf("ranchu","goldfish") && body.getString("kind")!="audio")android.util.Log.i("Field68Fixture","selected "+body.getString("kind")+" "+body.getLong("sequence"))
        check(body.getString("session_id")==c.getString("session_id") && file.name==body.getString("request_id")+".enc"
                && item.getString("digest")==FieldStore.digest(body))
        val attempt=retry.getInt("attempt")+1
        retry.put("attempt",attempt.coerceAtMost(1000000)).put("next",System.currentTimeMillis()+FieldPolicy.retryDelay(attempt)).put("blocked",false)
        return Attempt(file,item.getString("channel"),body,retry)
    }
    private fun validReceipt(c:JSONObject,a:Attempt,r:JSONObject){
        val wire=FieldStore.wire(a.wire)
        check(r.getString("request_id")==a.body.getString("request_id") && r.getString("session_id")==c.getString("session_id")
                && r.getString("source_id")==c.getJSONObject("channels").getJSONObject(a.channel).getString("source_id")
                && r.getString("wire_sha256")==wire && Regex("[0-9a-f]{64}").matches(r.getString("digest")))
        UUID.fromString(r.getString("packet_id"))
        Instant.parse(r.getString("received_at"))
    }
    private fun deliver(store:FieldStore,c:JSONObject,attempts:List<Attempt>,batch:Boolean){
        if(attempts.isEmpty())return
        val first=attempts.first()
        val body=if(batch)audioEnvelope(attempts) else first.body
        val encoded=if(batch)body.toString() else first.wire
        if(batch && encoded.toByteArray().size>256*1024){
            if(attempts.size==1){deliver(store,c,attempts,false);return}
            val mid=attempts.size/2
            deliver(store,c,attempts.subList(0,mid),true)
            deliver(store,c,attempts.subList(mid,attempts.size),true)
            return
        }
        store.ledger.retries(attempts.map{it.file to it.retry})
        synchronized(indexGate){attempts.forEach{queue.retry(it.file,it.retry.getLong("next"),false)}}
        if(first.channel=="audio")AudioTrace76.hit("transmit_attempts",attempts.size.toLong())
        val response=request(c,first.channel,if(batch)"field-packets-batch" else "field-packets",body,encoded=encoded)

        val code=response.first
        if(code !in 200..299){
            for(a in attempts){
                if(batch && code in setOf(404,405,413,415)){
                    // Isolate conflicting pieces, or fall back when a legacy server rejects the envelope.
                    // The exact single request is independently authenticated and validated.
                    a.retry.put("single",true)
                    retryState(store,a)
                }else if(!FieldPolicy.retryable(code)){
                    a.retry.put("blocked",true);retryState(store,a)
                }
            }
            return
        }
        val receipts=try{
            val result=checkNotNull(response.second)
            val list=if(batch){
                check(result.getInt("version")==2 && result.getString("wire_sha256")==FieldStore.wire(encoded))
                val rows=result.getJSONArray("receipts")
                check(rows.length()==attempts.size)
                (0 until rows.length()).map{rows.getJSONObject(it)}
            }else listOf(result)
            val byId=list.associateBy{it.getString("request_id")}
            check(byId.size==attempts.size && list.filter{it.optString("status")!="rejected"}.map{it.getString("packet_id")}.distinct().size==list.count{it.optString("status")!="rejected"})
            attempts.map{a->byId.getValue(a.body.getString("request_id")).also{r->
                if(batch && r.optString("status")=="rejected")check(r.getString("wire_sha256")==FieldStore.wire(a.wire) && r.getInt("http_status") in 400..599)
                else {check(!batch || r.getString("status")=="received");validReceipt(c,a,r)}
            }}
        }catch(_:Exception){
            attempts.forEach{it.retry.put("blocked",true);retryState(store,it)}
            return
        }
        // Validate the entire response before committing any acknowledgement. On a crash the
        // remaining pieces replay with the same IDs and the server returns their original receipts.
        val accepted=mutableListOf<Pair<File,ByteArray>>()
        for((a,r) in attempts.zip(receipts)){
            if(batch && r.optString("status")=="rejected"){a.retry.put("blocked",!FieldPolicy.retryable(r.getInt("http_status")));retryState(store,a);continue}
            accepted.add(a.file to store.seal(a.file,r))
        }
        if(accepted.isNotEmpty()){
            store.ledger.acknowledgeBatch(accepted)
            if(first.channel=="audio")AudioTrace76.hit("receipts",accepted.size.toLong())
            synchronized(indexGate){accepted.forEach{if(building!=null)touched.add(it.first);queue.remove(it.first)}}
        }
    }
    private fun sendPacket(store:FieldStore,c:JSONObject,file:File){
        prepare(store,c,file)?.let{deliver(store,c,listOf(it),false)}
    }
    private fun audioEnvelope(group:List<Attempt>):JSONObject {
        val wires=JSONArray()
        group.forEach { a->
            check(a.channel=="audio" && a.body.getString("kind")=="audio")
            wires.put(a.wire)
        }
        return JSONObject().put("packets",wires)
    }
    private fun sendAudio(store:FieldStore,c:JSONObject,files:List<File>){
        if(files.isEmpty())return
        val states=store.ledger.dispatchState(files)
        val attempts=files.mapNotNull{prepare(store,c,it,states)}
        val (single,batch)=attempts.partition{it.retry.optBoolean("single")}
        // Count the actual UTF-8 envelope, including JSON escaping. Some PCM blocks contain many slashes.
        if(batch.isNotEmpty())deliver(store,c,batch,true)
        for(a in single)deliver(store,c,listOf(a),false)
    }

    private fun deliverAlerts(ctx:Context,c:JSONObject,store:FieldStore){
        val dir=File(store.root,"alerts/${c.getString("session_id")}").apply{mkdirs()}
        val activeFile=File(dir,"active.enc");val old=if(activeFile.exists())store.read(activeFile) else JSONObject();val active=JSONObject()
        for(i in 0 until notices.length()){val n=notices.getJSONObject(i);val id=n.getString("id");active.put(id,if(old.has(id))old.getString(id) else UUID.randomUUID().toString())}
        if(FieldStore.canonical(active)!=FieldStore.canonical(old))store.write(activeFile,active,true)
        var effects=0
        for(i in 0 until notices.length()){
            if(!running||effects>=5)break
            val n=notices.getJSONObject(i);val id=n.getString("id");val f=File(dir,active.getString(id)+".enc")
            if(!f.exists()){
                // Durable first: a crash in the output window is uncertain, never human confirmation.
                store.write(f,JSONObject().put("id",id).put("state","received_not_human_ack").put("at",Instant.now().toString()))
                FieldService.notifyAlert(ctx,n.optInt("priority"));effects++
            }
            val outputId=c.getString("session_id")+":"+active.getString(id)
            FieldOutput.enqueue(ctx,outputId,outputDeviceId,n.optString("demo_speech"))
            val cf=File(f.path+".command.enc");val done=File(f.path+".result.enc");val rf=File(f.path+".attempt.enc")
            if(!cf.exists()){
                val received=JSONObject().put("request_id",UUID.randomUUID().toString()).put("action","ack_notice").put("expected_revision",0)
                    .put("data",JSONObject().put("notice_id",id).put("stage","received"))
                store.write(cf,received)
            }
            if(FieldOutput.state(ctx,outputId).optBoolean("rendered")){
                val outputCommand=File(f.path+".output.command.enc")
                val outputDone=File(f.path+".output.result.enc")
                if(!outputCommand.exists())store.write(outputCommand,JSONObject().put("request_id",UUID.randomUUID().toString()).put("action","ack_notice").put("expected_revision",0).put("data",JSONObject().put("notice_id",id).put("stage","output_reported")))
                if(!outputDone.exists()){
                    val cmd=store.read(outputCommand)
                    val (code,result)=request(c,"location","field-feed",cmd)
                    if(code==200 && result!=null && result.optString("event_id")==c.getString("event_id") && result.optString("request_id")==cmd.getString("request_id") && result.optString("command_digest")==FieldStore.digest(cmd))store.write(outputDone,result)
                }
            }
            if(done.exists())continue
            val a=if(rf.exists())store.read(rf) else JSONObject().put("attempt",0).put("next",0)
            if(a.getInt("attempt")>=12||a.getLong("next")>System.currentTimeMillis())continue
            val count=a.getInt("attempt")+1;store.write(rf,JSONObject().put("attempt",count).put("next",System.currentTimeMillis()+FieldPolicy.retryDelay(count)),true)
            val cmd=store.read(cf);val (code,result)=request(c,"location","field-feed",cmd)
            if(code==200 && result!=null && result.optString("event_id")==c.getString("event_id") && result.optString("request_id")==cmd.getString("request_id") && result.optString("command_digest")==FieldStore.digest(cmd))store.write(done,result)
        }
    }
    fun recoverReceipt(ctx:Context,id:String)=synchronized(packetGate){synchronized(teleGate){
        check(!running)
        val store=FieldStore(ctx);val cfg=checkNotNull(store.config());val file=store.locate(cfg,id)
        val item=store.read(file);val body=item.getJSONObject("body");val ch=item.getString("channel")
        check(body.getString("request_id")==id && body.getString("session_id")==cfg.getString("session_id") && FieldStore.digest(body)==item.getString("digest"))
        val (code,response)=request(cfg,ch,"field-packets",body);check(code==200 && response!=null)
        validReceipt(cfg,Attempt(file,ch,body,JSONObject()),response)
        val old=store.ledger.ack(file)
        if(old!=null)store.write(File(store.root,"recovery/"+UUID.randomUUID()+".enc"),JSONObject().put("saved_ack",Base64.encodeToString(old,Base64.NO_WRAP)).put("id",id))
        store.ledger.receipt(file,store.seal(file,response),true)
        resetIndex()
    }}
    fun cleanup(ctx:Context,id:String,approval:String):String=synchronized(packetGate){synchronized(teleGate){
        check(!running);UUID.fromString(approval)
        val store=FieldStore(ctx);val cfg=checkNotNull(store.config());val sid=cfg.getString("session_id")
        val intent=store.tomb(sid,id);val done=File(intent.path+".done.enc")
        if(done.exists()){check(store.read(done).has("approval"));return@synchronized "이미 정리 완료"}
        val prior=if(intent.exists())store.read(intent) else null
        val file=if(prior!=null)File(store.root,prior.getString("relative_path")) else store.locate(cfg,id)
        check(file.canonicalPath.startsWith(store.base(cfg).canonicalPath+File.separator) && file.name==UUID.fromString(id).toString()+".enc")
        if(file.exists()){
            val row=store.read(file);val body=row.getJSONObject("body");val ch=row.getString("channel")
            check(store.confirmed(cfg,file,body,ch) && FieldStore.digest(body)==row.getString("digest"))
            val ack=checkNotNull(store.receipt(file))
            val query=JSONObject().put("body",body).put("approval",approval)
            for(k in listOf("session_id","request_id","packet_id","digest"))query.put(k,ack.get(k))
            val (code,match)=request(cfg,ch,"verify-cleanup",query);check(code==200 && match!=null)
            for(k in listOf("source_id","session_id","request_id","packet_id","digest","received_at"))check(match.getString(k)==ack.getString(k))
            check(match.getString("approval")==approval && Instant.parse(match.getString("expires_at")).isAfter(Instant.now()))
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString(""){"%02x".format(it)}
            if(prior==null)store.write(intent,JSONObject().put("approval",approval).put("actor",match.get("actor")).put("wire_sha256",ack.getString("wire_sha256")).put("digest",ack.getString("digest"))
                .put("cipher_sha256",hash).put("local_digest",row.getString("digest")).put("relative_path",file.relativeTo(store.root).path).put("at",Instant.now().toString()))
            else {
                check(prior.getString("cipher_sha256")==hash)
                if(prior.getString("approval")!=approval){
                    store.write(File(intent.path+"."+prior.getString("approval")+".previous.enc"),prior)
                    store.write(intent,JSONObject(prior.toString()).put("approval",approval).put("actor",match.get("actor")),true)
                }
            }
            check(file.delete())
        }else check(prior!=null && prior.getString("approval")==approval)
        store.write(done,JSONObject().put("approval",approval).put("finished_at",Instant.now().toString()))
        resetIndex()
        "확인된 폰 본문 1건 정리 완료 · 영수증과 감사 이력 보존"
    }}

    fun resumePending(ctx:Context)=synchronized(packetGate){synchronized(teleGate){
        val store=FieldStore(ctx);val c=store.config()?:return;check(!running);resetIndex()
        store.ledger.retries(store.items(c).filter{runCatching{store.receipt(it)==null}.getOrDefault(false)}.map{it to JSONObject().put("attempt",0).put("next",0).put("blocked",false)})
    }}
}
