package safety.delivery

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.webkit.WebView
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** Emulator-only integration checks; no camera, account, phone or external server is accessed. */
class DemoChecks74:Instrumentation() {
    override fun onCreate(args:Bundle?){super.onCreate(args);start()}
    override fun onStart(){
        val result=Bundle()
        var activity:StudentPortalActivity?=null
        try{
            check(Build.HARDWARE in setOf("ranchu","goldfish"))
            val ctx=targetContext
            val intent=Intent(ctx,StudentPortalActivity::class.java).putExtra("student_entry",true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity=startActivitySync(intent) as StudentPortalActivity
            val host=activity
            fun send(name:String){
                val bitmap=BitmapFactory.decodeFile(File(ctx.noBackupFilesDir,name).absolutePath)
                check(bitmap!=null)
                val method=StudentPortalActivity::class.java.getDeclaredMethod("onActivityResult",Integer.TYPE,Integer.TYPE,Intent::class.java)
                method.isAccessible=true
                runOnMainSync{method.invoke(host,741,Activity.RESULT_OK,Intent().putExtra("data",bitmap))}
            }
            fun portal():String?{
                var url:String?=null
                runOnMainSync{
                    val field=StudentPortalActivity::class.java.getDeclaredField("web");field.isAccessible=true
                    url=(field.get(host) as? WebView)?.url
                }
                return url
            }
            send("qr74-wrong.png");SystemClock.sleep(1500);check(portal()==null)
            send("qr74-valid.png")
            val limit=SystemClock.elapsedRealtime()+20000
            while(portal()?.startsWith("http://127.0.0.1:18467/#join=")!=true){check(SystemClock.elapsedRealtime()<limit){"signed format camera handoff"};SystemClock.sleep(150)}
            result.putString("camera_result","wrong origin refused, trusted QR opened")
            check(!DemoSpeech.permitted("학생 SOS, 홍길동"));check(DemoSpeech.permitted("학생 SOS, 1조 합성가"))
            val id="demo74:"+UUID.randomUUID()
            val manager=ctx.getSystemService(AudioManager::class.java)
            result.putInt("media_volume",manager.getStreamVolume(AudioManager.STREAM_MUSIC))
            FieldOutput.enqueue(ctx,id,-99999,"학생 SOS, 1조 합성가")
            val until=SystemClock.elapsedRealtime()+13000
            var state=FieldOutput.state(ctx,id)
            while(!state.has("human_ack")&&!state.has("focus_granted") && state.optString("state") !in setOf("media_muted","focus_denied") && SystemClock.elapsedRealtime()<until){
                SystemClock.sleep(150);state=FieldOutput.state(ctx,id)
            }
            result.putString("output",state.toString())
            check(state.optBoolean("speaker_fallback") && state.optBoolean("rendered")&&!state.optBoolean("human_ack")){"speaker rendering"}
            check(FieldOutput.enqueue(ctx,id,-99999)==state.optString("state"))
            result.putString("passed","true");finish(-1,result)
        }catch(t:Throwable){result.putString("reason",t.javaClass.simpleName+":"+(t.message?:"").take(120));result.putString("passed","false");finish(0,result)}
        finally{activity?.let{runOnMainSync{it.finish()}}}
    }
}
