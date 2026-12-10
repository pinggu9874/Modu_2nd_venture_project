package safety.delivery

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.*
import android.media.*
import android.os.*
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Explicit-start foreground sharing. Reopening the app never restarts sensors. */
class StudentShareService:Service(),LocationListener{
    private lateinit var config:JSONObject
    private lateinit var store:FieldStore
    private lateinit var folder:File
    private var manager:LocationManager?=null
    private var recorder:AudioRecord?=null
    private val guard=Executors.newSingleThreadScheduledExecutor()
    private val grants=Executors.newSingleThreadScheduledExecutor()
    private val sender=Executors.newSingleThreadScheduledExecutor()
    private val sensors=HandlerThread("student-location").apply{start()}
    private val boot=UUID.randomUUID().toString()
    private val sequence=AtomicLong()
    @Volatile private var running=false
    @Volatile private var until=0L
    @Volatile private var csrf=""
    private var clockTicket=""
    private var clockStart=0L
    private var clockRtt=0L
    private var replayOnly=false
    private var profileMiB=0
    @Volatile private var profileReady=false
    private var audioRequested=false
    private var locationRequested=false
    private var gpsActive=false
    private var audioTask:Thread?=null
    private val audioGeneration=AtomicLong()
    private val sensorGate=Any()
    private val gate=Any()

    companion object{
        @Volatile var status="학생 공유 중지"
        fun requestStop(context:Context,reason:String){
            context.startService(Intent(context,StudentShareService::class.java).setAction("stop").putExtra("reason",reason))
        }
    }
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(intent==null){stopSelf();return START_NOT_STICKY}
        if(intent.action=="stop"){halt(intent.getStringExtra("reason") ?: "student_stop",true);return START_NOT_STICKY}
        if(running){status="기존 공유를 먼저 중지하세요";return START_NOT_STICKY}
        try{
            val notificationManager=getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(NotificationChannel("student-share","학생 위치·음성 공유",NotificationManager.IMPORTANCE_LOW))
            startForeground(7001,Notification.Builder(this,"student-share").setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("학생 공유 권한 확인 중").setOngoing(true).build(),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            config=JSONObject(intent.getStringExtra("share") ?: error("missing_share"))
            replayOnly=intent.getBooleanExtra("replay_only",false)
            val origin=StudentTransport.origin(config.getString("origin"))
            UUID.fromString(config.getString("event_id"));UUID.fromString(config.getString("share_id"))
            check(config.getLong("actor_id")>0)
            store=FieldStore(this)
            folder=File(store.root,"student/${config.getLong("actor_id")}/${config.getString("share_id")}").apply{mkdirs()}
            val channels=config.getJSONArray("channels")
            val audio=!replayOnly&&(0 until channels.length()).any{channels.getString(it)=="audio"}
            val location=!replayOnly&&(0 until channels.length()).any{channels.getString(it)=="location"}
            audioRequested=audio;locationRequested=location
            check(replayOnly||audio||location)
            check(!audio||checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){"microphone_permission_required"}
            check(!location||checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED){"location_permission_required"}
            val nm=getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("student-share","학생 위치·음성 공유",NotificationManager.IMPORTANCE_LOW))
            val stop=PendingIntent.getService(this,7001,Intent(this,StudentShareService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification=Notification.Builder(this,"student-share").setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("학생안전망 공유 중")
                .setContentText("선택한 위치·마이크 · 중지 버튼으로 즉시 종료")
                .setOngoing(true).addAction(Notification.Action.Builder(null,"즉시 중지",stop).build()).build()
            val types=if(replayOnly)ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else (if(audio)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or (if(location)ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            startForeground(7001,notification,types)
            val anchor=File(folder,"scope.enc")
            if(anchor.exists()){
                val old=store.read(anchor)
                check(old.getString("origin")==origin && old.getString("event_id")==config.getString("event_id"))
            }else store.write(anchor,config)
            running=true
            if(StudentReviewInput.enabled&&locationRequestedForReview()){
                guard.scheduleWithFixedDelay({
                    if(allowed()&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED)
                        runCatching{record("location",StudentReviewInput.location())}
                },0,5,TimeUnit.SECONDS)
            }
            if(replayOnly){
                status="보존된 학생 자료 수신 대조 중 · 센서 중지"
                StudentQueue.retrySuspects(folder)
                sender.scheduleWithFixedDelay({try{
                    if(running){
                        val left=StudentQueue.drain(this,config,inventory=true){running}
                        val suspect=StudentQueue.suspects(folder)
                        status="대조 중 · 남은 $left · 개별 확인 필요 $suspect"
                        if(left==suspect){
                            running=false
                            status=if(suspect==0)"보존 자료 대조 완료 · 센서 중지" else "개별 확인 필요 $suspect · 원본 보존"
                            stopSelf()
                        }
                    }
                }catch(_:Exception){running=false;status="대조 실패 · 원본 보존";stopSelf()}},0,1,TimeUnit.SECONDS)
                return START_NOT_STICKY
            }
            grants.execute{grantTick()}
            guard.scheduleWithFixedDelay({if(running)reconcileSensors()},250,250,TimeUnit.MILLISECONDS)
            sender.scheduleWithFixedDelay({if(running)try{sendPending()}catch(_:Exception){status="전송 대조 대기 · 원본 보존"}},1,1,TimeUnit.SECONDS)
        }catch(error:Exception){
            android.util.Log.w("StudentShare","start failed "+error.javaClass.simpleName+" "+(error.message ?: "").take(160))
            halt("start_failed",false)
        }
        return START_NOT_STICKY
    }
    private fun path()="/api/work/events/${config.getString("event_id")}/shares/${config.getString("share_id")}"
    private fun allowed()=running && profileReady && SystemClock.elapsedRealtime()<until
    private fun grantTick(){
        if(!running)return
        var delay=3L
        try{renew()}
        catch(error:Exception){
            val retryable=if(error is StudentTransport.HttpError)error.retryable else error is java.io.IOException
            if(retryable){delay=1L;status=if(allowed())"연결 재확인 · 현재 허용 만료까지 ${maxOf(0,until-SystemClock.elapsedRealtime())/1000}초" else "학생 공유 일시 중지 · 같은 공유 재연결 대기"}
            else halt("server_or_permission_denied",false)
        }
        reconcileSensors()
        if(running)grants.schedule({grantTick()},delay,TimeUnit.SECONDS)
    }
    private fun renew(){
        var started=SystemClock.elapsedRealtime()
        var session=StudentTransport.session(config.getString("origin"),config.getLong("actor_id"))
        var feed=StudentTransport.request(config.getString("origin"),path()+"/feed/?boot=$boot&mono=$started",session.actor)
        check(feed.getBoolean("allowed"))
        val selected=feed.optJSONObject("storage_profile")?.optInt("mib",256) ?: 256
        check(profileMiB==0||profileMiB==selected){"student_profile_changed"}
        profileMiB=selected
        if(!profileReady){
            StorageCapacity.get(this).activateProfile(selected)
            started=SystemClock.elapsedRealtime()
            session=StudentTransport.session(config.getString("origin"),config.getLong("actor_id"))
            feed=StudentTransport.request(config.getString("origin"),path()+"/feed/?boot=$boot&mono=$started",session.actor)
            check(feed.getBoolean("allowed"))
            check((feed.optJSONObject("storage_profile")?.optInt("mib",256) ?: 256)==selected)
        }
        val duration=Instant.parse(feed.getString("capture_until")).toEpochMilli()-Instant.parse(feed.getString("server_time")).toEpochMilli()
        check(duration in 1..10000)
        if(SystemClock.elapsedRealtime()>=started+duration)throw java.io.IOException("expired_grant_response")
        synchronized(gate){
            if(!running)return
            StudentQueue.allowBatch(folder,feed.optInt("student_batch_version",0)==2)
            clockTicket=feed.optString("student_clock")
            clockStart=started
            clockRtt=SystemClock.elapsedRealtime()-started
            csrf=session.csrf
            until=started+duration
            profileReady=true
        }
        status="학생 공유 중 · 서버 허용 확인"
    }
    private fun reconcileSensors(){
        if(!running)return
        Handler(sensors.looper).post{
            synchronized(sensorGate){
                if(!running)return@synchronized
                if((audioRequested&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)||
                    (locationRequested&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED)){
                    halt("sensor_permission_denied",false)
                    return@synchronized
                }
                if(!allowed()){
                    manager?.let{runCatching{it.removeUpdates(this)}};gpsActive=false
                    audioGeneration.incrementAndGet()
                    runCatching{recorder?.stop()}
                    return@synchronized
                }
                try{
                    if(locationRequested&&!gpsActive){
                        check(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED)
                        manager=getSystemService(LocationManager::class.java)
                        for(provider in listOf(LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER))if(manager!!.isProviderEnabled(provider))
                            if(!StudentReviewInput.enabled)manager!!.requestLocationUpdates(provider,5000L,0f,this,sensors.looper)
                        gpsActive=true
                    }
                    if(audioRequested&&audioTask?.isAlive!=true){
                        check(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
                        startAudio()
                    }
                }catch(_:Exception){halt("sensor_permission_denied",false)}
            }
        }
    }
    private fun record(kind:String,payload:JSONObject,observed:String=Instant.now().toString(),mono:Long=SystemClock.elapsedRealtime()){
        synchronized(gate){
            if(!allowed())return
            if(clockTicket.isNotEmpty()&&mono<clockStart+clockRtt)return
            val body=JSONObject().put("request_id",UUID.randomUUID().toString())
                .put("session_id",config.getString("share_id")).put("boot_id",boot)
                .put("sequence",sequence.getAndIncrement()).put("monotonic_ms",mono)
                .put("observed_at",observed).put("kind",kind).put("payload",payload)
            if(clockTicket.isNotEmpty())body.put("clock",JSONObject().put("ticket",clockTicket).put("rtt_ms",clockRtt))
            val target=File(folder,"packets/${body.getString("request_id")}.enc")
            StorageCapacity.get(this).fieldCollection(body.toString().toByteArray().size*2L+4096){
                store.write(target,JSONObject().put("body",body).put("digest",FieldStore.digest(body)))
                StudentQueue.appended(folder,target)
            }
        }
    }
    private fun locationRequestedForReview():Boolean {
        val channels=config.getJSONArray("channels")
        return (0 until channels.length()).any{channels.getString(it)=="location"}
    }
    private fun startSyntheticReviewAudio(){
        val generation=audioGeneration.get()
        audioTask=Thread({
            try{
                while(allowed()&&generation==audioGeneration.get()){
                    check(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
                    record("audio",StudentReviewInput.audio())
                    Thread.sleep(250)
                }
            }catch(_:Exception){if(allowed()&&generation==audioGeneration.get())halt("synthetic_input_storage_failure",false)}
        },"synthetic-review-audio").also{it.start()}
    }
    private fun startAudio(){
        if(StudentReviewInput.enabled){startSyntheticReviewAudio();return}

        val generation=audioGeneration.get()
        audioTask=Thread({
            try{
                val rate=16000
                val min=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
                check(min>0)
                val audio=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(maxOf(min,32000)).build()
                recorder=audio
                check(audio.state==AudioRecord.STATE_INITIALIZED)
                audio.startRecording()
                val bytes=ByteArray(8000)
                while(allowed()&&generation==audioGeneration.get()){
                    val count=audio.read(bytes,0,bytes.size,AudioRecord.READ_BLOCKING)
                    check(count>0&&count%2==0)
                    if(!allowed()||generation!=audioGeneration.get())break
                    record("audio",JSONObject().put("codec","pcm_s16le").put("sample_rate",rate).put("channels",1)
                        .put("pcm",android.util.Base64.encodeToString(bytes,0,count,android.util.Base64.NO_WRAP))
                        .put("presentation_time_us",SystemClock.elapsedRealtimeNanos()/1000).put("origin","phone_microphone"))
                }
                bytes.fill(0)
            }catch(error:Exception){
                android.util.Log.w("StudentShare","audio or storage failed",error)
                if(running&&allowed()&&generation==audioGeneration.get())halt("audio_capture_or_storage_error",false)
            }
            finally{runCatching{recorder?.stop()};recorder?.release();recorder=null}
        },"student-audio-durable").also{it.start()}
    }
    private fun sendPending(){
        val remaining=StudentQueue.drain(this,config){running}
        if(running)status=(if(allowed())"학생 공유 중" else "학생 공유 일시 중지 · 재연결 대기")+" · 대조 대기 $remaining · 개별 확인 필요 ${StudentQueue.suspects(folder)}"
    }
    override fun onLocationChanged(value:Location){
        if(!value.hasAccuracy())return
        try{record("location",JSONObject().put("lat",value.latitude).put("lon",value.longitude).put("accuracy_m",value.accuracy.toDouble()),Instant.ofEpochMilli(value.time).toString(),value.elapsedRealtimeNanos/1000000)}
        catch(_:Exception){halt("location_storage_error",false)}
    }
    private fun halt(reason:String,notifyServer:Boolean){
        running=false;until=0
        status="학생 공유 중지 · $reason · 원본 보존"
        manager?.let{runCatching{it.removeUpdates(this)}}
        runCatching{recorder?.stop()}
        if(notifyServer&&::store.isInitialized&&::config.isInitialized){
            val command=JSONObject().put("request_id",UUID.randomUUID().toString()).put("action","stop_share")
                .put("data",JSONObject().put("share_id",config.getString("share_id")).put("reason",reason.take(48)))
            runCatching{store.write(File(folder,"stops/${command.getString("request_id")}.enc"),command)}
            Thread({
                // The drain verifies stop proofs and serializes both writers on this share.
                runCatching { StudentQueue.drain(this,config){true} }
            },"student-share-stop").start()
        }
        stopSelf()
    }
    override fun onDestroy(){
        running=false;until=0
        manager?.let{runCatching{it.removeUpdates(this)}}
        runCatching{recorder?.stop()}
        grants.shutdown();guard.shutdown();sender.shutdown();sensors.quitSafely()
        super.onDestroy()
    }
}
