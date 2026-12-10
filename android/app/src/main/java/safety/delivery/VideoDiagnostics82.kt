package safety.delivery

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.SystemClock
import com.meta.wearable.dat.camera.types.VideoQuality
import org.json.JSONObject

object VideoDiagnostics82 {
    private val qualities=listOf(VideoQuality.HIGH,VideoQuality.MEDIUM,VideoQuality.LOW)
    private val rates=listOf(30,24,15)
    private fun prefs(c:Context)=c.getSharedPreferences("teacher-video-diagnostics",Context.MODE_PRIVATE)
    fun quality(c:Context)=qualities.firstOrNull{it.name==prefs(c).getString("quality","HIGH")}?:VideoQuality.HIGH
    fun fps(c:Context)=prefs(c).getInt("fps",24).takeIf{it in rates}?:24
    fun choose(a:Activity){
        val pairs=qualities.flatMap{q->rates.map{q to it}}
        val chosen=quality(a) to fps(a)
        AlertDialog.Builder(a).setTitle("다음 프리뷰의 영상 설정")
            .setSingleChoiceItems(pairs.map{"${it.first.name} · ${it.second} fps"}.toTypedArray(),pairs.indexOf(chosen)){dialog,i->
                val (q,f)=pairs[i];prefs(a).edit().putString("quality",q.name).putInt("fps",f).apply();dialog.dismiss()
            }.setNegativeButton("닫기",null).show()
    }
    private var since=0L
    private var frames=0L
    private var bytes=0L
    private var measuredAt=0L
    private var measured:JSONObject?=null
    @Synchronized fun reset(){since=0;frames=0;bytes=0;measuredAt=0;measured=null}
    @Synchronized fun frame(w:Int,h:Int,size:Int){
        val now=SystemClock.elapsedRealtime()
        if(since==0L || now-since>5000){since=now;frames=0;bytes=0}
        frames++;bytes+=size
        val ms=now-since
        if(ms>=1000){
            measured=JSONObject().put("width",w).put("height",h).put("fps_x100",frames*100000/ms)
                .put("bitrate_bps",bytes*8000/ms).put("window_ms",ms)
            measuredAt=now;since=now;frames=0;bytes=0
        }
    }
    @Synchronized fun snapshot():JSONObject?=measured?.takeIf{SystemClock.elapsedRealtime()-measuredAt<=3000}?.let{JSONObject(it.toString())}
    fun label(c:Context):String{
        val obs=snapshot()
        return "다음 프리뷰 ${quality(c).name} / ${fps(c)} fps · "+(obs?.let{
            "수신 ${it.getInt("width")}×${it.getInt("height")} · ${it.getInt("fps_x100")/100.0} fps · ${it.getLong("bitrate_bps")/1000} kbps"
        }?:"최근 수신 측정 대기")
    }
}
