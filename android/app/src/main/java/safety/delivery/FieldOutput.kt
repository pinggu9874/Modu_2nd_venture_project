package safety.delivery

import android.content.Context
import android.media.*
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Fixed tone queue. Rendered frames and selected route are recorded separately from human acknowledgement. */
object FieldOutput{
    private val executor=Executors.newSingleThreadExecutor()
    private val generation=AtomicLong()
    private val scheduled=mutableSetOf<String>()
    @Volatile private var playing:AudioTrack?=null
    @Volatile var status="알림 출력 대기"

    private fun path(store:FieldStore,id:String):File {
        val key=FieldStore.digest(JSONObject().put("id",id))
        return File(store.root,"output-v070/$key.enc")
    }
    fun enqueue(context:Context,id:String,deviceId:Int,speech:String="",trialMode:Int=0):String {
        require(trialMode in 0..2)
        check(trialMode==0 || com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        val store=FieldStore(context)
        val file=path(store,id)
        synchronized(this){
            val done=File(file.path+".result.enc")
            if(done.exists())return store.read(done).optString("state","uncertain")
            if(File(file.path+".started.enc").exists())return "interrupted_uncertain"
            if(!scheduled.add(file.path))return "queued"
            if(!file.exists())store.write(file,JSONObject().put("id",id).put("state","queued").put("at",Instant.now().toString()).put("device_id",deviceId).put("trial_mode",trialMode))
        }
        val epoch=generation.get()
        executor.execute{
            if(epoch!=generation.get()){
                store.write(File(file.path+".result.enc"),JSONObject().put("state","stopped").put("at",Instant.now().toString()))
                synchronized(this){scheduled.remove(file.path)}
                return@execute
            }
            try{
                store.write(File(file.path+".started.enc"),JSONObject().put("at",Instant.now().toString()))
                val result=render(context,deviceId,epoch,speech,trialMode)
                store.write(File(file.path+".result.enc"),result)
                status=when{
                    !result.optBoolean("rendered")->"안내음 실패 · ${result.optString("state")}"
                    result.optBoolean("speaker_fallback")->"안내음이 폰 스피커로 재생됨 · 진동 요청 · 안경 청취 미확인"
                    result.optBoolean("tts_requested") && !result.optBoolean("tts_rendered")->"안내음 출력 · 한국어 음성 안내 미확인"
                    else->"선택한 Bluetooth 장치 출력 확인 · 실제 안경 청취는 사람 확인 필요"
                }
                OutputSelection79.warning=if(result.optBoolean("speaker_fallback")&&result.optBoolean("rendered"))"안내음이 폰 스피커로 재생됨" else if(!result.optBoolean("rendered"))"안내음 실패 · "+result.optString("state") else ""
            }catch(_:Exception){status="안내음 실패 · 출력 기록 확인 필요 · 원본 보존"}
            finally{synchronized(this){scheduled.remove(file.path)}}
        }
        return "queued"
    }
    fun state(context:Context,id:String):JSONObject {
        val store=FieldStore(context);val file=path(store,id)
        val result=File(file.path+".result.enc")
        if(result.exists())return store.read(result)
        return JSONObject().put("state",if(File(file.path+".started.enc").exists())"interrupted_uncertain" else if(file.exists())"queued" else "missing").put("rendered",false)
    }
    fun stop(){generation.incrementAndGet();runCatching{playing?.stop()};status="알림음 중지"}
    fun repeat(context:Context,deviceId:Int){enqueue(context,"manual-repeat:"+UUID.randomUUID(),deviceId)}
    private fun render(context:Context,deviceId:Int,epoch:Long,speech:String,trialMode:Int):JSONObject {
        var track:AudioTrack?=null
        val manager=context.getSystemService(AudioManager::class.java)
        val probe=OutputProbe76(manager,trialMode)
        val usage=when(trialMode){1->AudioAttributes.USAGE_VOICE_COMMUNICATION;2->AudioAttributes.USAGE_ASSISTANCE_SONIFICATION;else->AudioAttributes.USAGE_MEDIA}
        val attributes=AudioAttributes.Builder().setUsage(usage).setContentType(if(trialMode==2)AudioAttributes.CONTENT_TYPE_SONIFICATION else AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val lost=java.util.concurrent.atomic.AtomicBoolean(false)
        val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener{if(it<0)lost.set(true)}.build()
        var held=false
        var outputStep="devices"
        return try{
            val devices=if(trialMode==1)manager.availableCommunicationDevices.toTypedArray() else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputStep="select_route"
            val bluetooth=devices.filter{it.type==if(trialMode==1)AudioDeviceInfo.TYPE_BLUETOOTH_SCO else AudioDeviceInfo.TYPE_BLUETOOTH_A2DP}
            val choice=OutputPolicy79.choose(bluetooth.map{OutputPolicy79.Device(it.id,it.productName.toString(),it.type)},OutputSelection79.sdkConnected(),trialMode==1,OutputSelection79.selected(context,trialMode),OutputSelection79.explicitId(trialMode))
            if(choice.needsSelection)OutputSelection79.request(choice.reason)
            val glasses=bluetooth.firstOrNull{it.id==choice.id}
            if(glasses==null)OutputSelection79.warning="안경 경로 미확인 · 폰 스피커 출력 시도 중"
            else OutputSelection79.warning=""
            val virtualCommunication=trialMode==1 && glasses==null && android.os.Build.HARDWARE in setOf("ranchu","goldfish")
            if(trialMode==1 && glasses==null && !virtualCommunication)return probe.finish(JSONObject().put("state","communication_glasses_unavailable").put("rendered",false))
            val target=glasses ?: devices.firstOrNull{it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER} ?: error("no_route")
            probe.select(target)
            if(trialMode==1 && !probe.communication(target){epoch==generation.get()})return probe.finish(JSONObject().put("state","communication_not_ready").put("rendered",false))
            outputStep="vibration"
            if(glasses==null)context.getSystemService(android.os.Vibrator::class.java).vibrate(android.os.VibrationEffect.createOneShot(350,android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            outputStep="focus"
            held=manager.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if(!held)return probe.finish(JSONObject().put("state","focus_denied").put("rendered",false))
            outputStep="volume"
            val volume=manager.getStreamVolume(when(trialMode){1->AudioManager.STREAM_VOICE_CALL;2->AudioManager.STREAM_SYSTEM;else->AudioManager.STREAM_MUSIC})
            if(volume==0)return probe.finish(JSONObject().put("state","media_muted").put("rendered",false))
            val rate=16000
            val warmup=if(trialMode==2)0 else 4000
            val tone=if(trialMode==2)4000 else 9600
            val samples=ShortArray(warmup+tone){i->if(i<warmup)0 else (kotlin.math.sin(2*kotlin.math.PI*660*(i-warmup)/rate)*4000).toInt().toShort()}
            outputStep="build_track"
            track=AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(samples.size*2).setTransferMode(AudioTrack.MODE_STATIC).build()
            outputStep="preferred_device"
            check(track.setPreferredDevice(target)){"route_missing"}
            outputStep="write_track"
            check(track.write(samples,0,samples.size)==samples.size)
            playing=track
            if(epoch!=generation.get())return probe.finish(JSONObject().put("state","stopped").put("rendered",false))
            outputStep="play_track"
            track.play()
            val deadline=SystemClock.elapsedRealtime()+1800
            while(track.playbackHeadPosition<samples.size && SystemClock.elapsedRealtime()<deadline && epoch==generation.get() && !lost.get())Thread.sleep(20)
            val route=track.routedDevice
            val rendered=epoch==generation.get() && track.playbackHeadPosition>=samples.size && route?.id==target.id && !lost.get()
            outputStep="speech"
            val speechResult=if(rendered && DemoSpeech.permitted(speech))DemoSpeech.play(context,speech,target,attributes){epoch==generation.get()&&!lost.get()} else JSONObject().put("rendered",false).put("state","tone_unconfirmed_or_not_requested")
            val spoken=speechResult.optBoolean("rendered")
            probe.finish(JSONObject().put("route_selection",choice.reason).put("emulator_speaker_communication",virtualCommunication).put("warmup_ms",warmup*1000/rate).put("tone_ms",tone*1000/rate).put("speech_diagnostics",speechResult).put("focus_granted",held).put("media_volume",volume).put("speaker_fallback",glasses==null).put("tts_requested",DemoSpeech.permitted(speech)).put("tts_rendered",spoken).put("state",if(rendered)"rendered" else "output_unconfirmed").put("rendered",rendered)
                .put("frames_rendered",track.playbackHeadPosition).put("requested_device_id",deviceId)
                .put("actual_device_id",route?.id ?: -1).put("actual_device_type",route?.type ?: -1)
                .put("actual_name_sha256",route?.let{OutputPolicy79.nameHash(it.productName.toString())}?:JSONObject.NULL)
                .put("human_ack",false).put("at",Instant.now().toString()),route)
        }catch(e:Exception){probe.finish(JSONObject().put("state","output_failed").put("rendered",false).put("error_type",e.javaClass.simpleName).put("error_step",outputStep).put("error_message",e.message?.take(180))) }
        finally{playing=null;track?.release();if(held)manager.abandonAudioFocusRequest(focus);probe.restore()}
    }
}
