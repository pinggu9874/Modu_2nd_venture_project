package safety.delivery

import android.app.Activity
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.media.*
import android.widget.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/** Emulator-only API experiment; no network, microphone, permissions or real student data. */
class SpeechOrder77Activity:Activity(){
 override fun onCreate(saved:Bundle?){
  super.onCreate(saved)
  check(Build.HARDWARE in setOf("ranchu","goldfish"))
  check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
  val box=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL};setContentView(box)
  val status=TextView(this);box.addView(status)
  box.addView(Button(this).apply{text="재생 순서 비교";setOnClickListener{
   isEnabled=false
   Thread{
    val result=JSONObject().put("real_device",false).put("human_hearing_verified",false)
    val manager=getSystemService(AudioManager::class.java)
    val attrs=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).build()
    var held=false
    try{
     val route=manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).first{it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}
     held=manager.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
     check(held){"focus_not_granted"}
     val rate=16000;val count=9600;val bytes=count*2
     val wav=ByteBuffer.allocate(44+bytes).order(ByteOrder.LITTLE_ENDIAN)
     wav.put("RIFF".toByteArray()).putInt(36+bytes).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
     wav.putInt(rate).putInt(rate*2).putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
     repeat(count){i->wav.putShort((kotlin.math.sin(2*kotlin.math.PI*660*i/rate)*3000).toInt().toShort())}
     val file=File.createTempFile("order77-", ".wav",cacheDir);file.writeBytes(wav.array())
     val before=MediaPlayer()
     try{before.setAudioAttributes(attrs);result.put("before_route_accepted",before.setPreferredDevice(route))}finally{before.release()}
     val after=MediaPlayer()
     try{
      after.setAudioAttributes(attrs);after.setDataSource(file.absolutePath);after.prepare()
      val accepted=after.setPreferredDevice(route);result.put("after_route_accepted",accepted);check(accepted)
      after.start();val until=SystemClock.elapsedRealtime()+4000;var matched=false
      while(after.isPlaying && SystemClock.elapsedRealtime()<until){
       val actual=after.routedDevice
       check(actual==null || actual.id==route.id){"unexpected_route"}
       matched=matched || actual?.id==route.id;Thread.sleep(15)
      }
      result.put("actual_route_type",after.routedDevice?.type ?: -1).put("route_matched",matched).put("completed",!after.isPlaying)
      result.put("passed",!result.getBoolean("before_route_accepted") && matched && !after.isPlaying)
     }finally{after.release()}
    }catch(e:Exception){result.put("passed",false).put("error",e.javaClass.simpleName+":"+e.message?.take(100))}
    finally{
     if(held)manager.abandonAudioFocusRequest(focus)
     val out=File(noBackupFilesDir,"speech-order77-"+java.util.UUID.randomUUID()+".json");check(out.createNewFile());out.writeText(result.toString())
     runOnUiThread{status.text=result.toString()}
    }
   }.start()
  }})
  box.addView(Button(this).apply{text="안내음 세 경로";setOnClickListener{startActivity(android.content.Intent(this@SpeechOrder77Activity,AudioTrial76Activity::class.java))}})
 }
}
