package safety.delivery

import android.content.Context
import android.media.*
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Offline synthesis of allowlisted synthetic labels; diagnostics do not assert human hearing. */
object DemoSpeech {
    fun permitted(text:String)=Regex("학생 SOS, [1-9]조 합성[가나다라]").matches(text)
    fun play(context:Context,text:String,route:AudioDeviceInfo,attributes:AudioAttributes,active:()->Boolean):JSONObject {
        val report=JSONObject().put("rendered",false).put("state","not_requested")
        if(!permitted(text)||!active())return report
        val begin=SystemClock.elapsedRealtime()
        val ready=CountDownLatch(1);val ok=AtomicBoolean(false)
        val tts=TextToSpeech(context.applicationContext){status->ok.set(status==TextToSpeech.SUCCESS);ready.countDown()}
        val file=File.createTempFile("demo-speech-", ".wav",context.cacheDir)
        val player=MediaPlayer()
        fun fail(state:String):JSONObject=report.put("state",state)
        try{
            if(!ready.await(4000,TimeUnit.MILLISECONDS))return fail("initialization_timeout")
            report.put("initialization_ms",SystemClock.elapsedRealtime()-begin)
            if(!ok.get()||!active())return fail("initialization_failed_or_stopped")
            val voice=tts.voices.orEmpty().firstOrNull{it.locale.language=="ko"&&!it.isNetworkConnectionRequired}?:return fail("offline_korean_voice_missing")
            if(tts.setVoice(voice)!=TextToSpeech.SUCCESS)return fail("voice_selection_failed")
            val made=CountDownLatch(1);ok.set(false)
            tts.setOnUtteranceProgressListener(object:UtteranceProgressListener(){
                override fun onStart(id:String){}
                override fun onDone(id:String){ok.set(true);made.countDown()}
                @Deprecated("Android callback") override fun onError(id:String){made.countDown()}
            })
            val synthesis=SystemClock.elapsedRealtime()
            if(tts.synthesizeToFile(text,Bundle(),file,"demo")!=TextToSpeech.SUCCESS || !made.await(4,TimeUnit.SECONDS)||!ok.get()||!active())return fail("synthesis_failed_or_timeout")
            report.put("synthesis_ms",SystemClock.elapsedRealtime()-synthesis)
            player.setAudioAttributes(attributes)
            player.setDataSource(file.absolutePath);player.prepare()
            if(!active())return fail("stopped")
            // The native player is created by setDataSource. An idle MediaPlayer rejects routing.
            if(!player.setPreferredDevice(route))return fail("route_request_rejected")
            player.start();var matched=false
            val deadline=SystemClock.elapsedRealtime()+5000
            while(active() && player.isPlaying && SystemClock.elapsedRealtime()<deadline){
                val actual=player.routedDevice
                if(actual!=null && actual.id!=route.id)return fail("route_changed")
                matched=matched || actual?.id==route.id
                Thread.sleep(20)
            }
            val rendered=matched && active() && !player.isPlaying
            return report.put("rendered",rendered).put("state",if(rendered)"rendered" else "playback_unconfirmed")
        }catch(e:Exception){return fail("exception_"+e.javaClass.simpleName)}
        finally{
            player.release();tts.shutdown()
            report.put("total_ms",SystemClock.elapsedRealtime()-begin).put("human_ack",false)
            // Newly synthesized trial cache remains local. Never export its media bytes.
        }
    }
}
