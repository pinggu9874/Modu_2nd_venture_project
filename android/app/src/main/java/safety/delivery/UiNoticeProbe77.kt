package safety.delivery

import android.content.Context
import android.os.SystemClock
import android.widget.TextView
import android.view.ViewTreeObserver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Debug evidence: next UI pre-draw while visible/focused. Never claims human reading. */
internal object UiNoticeProbe77 {
    private val seen=ConcurrentHashMap.newKeySet<String>()
    private val writer=Executors.newSingleThreadExecutor()
    private val boot=UUID.randomUUID().toString()
    private val generations=java.util.WeakHashMap<TextView,Long>()
    private val received=ConcurrentHashMap.newKeySet<String>()
    fun feed(ctx:Context,notices:JSONArray){
        if(!com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)return
        val wall=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
        for(i in 0 until notices.length()){
            val id=notices.optJSONObject(i)?.optString("id")?:continue
            if(!id.startsWith("case:")||id.length>100||!received.add(id))continue
            val row=JSONObject().put("notice_id",id).put("wall_ms",wall).put("elapsed_ms",elapsed)
                .put("evidence","validated_field_feed_received_not_UI_or_human_ack")
            val app=ctx.applicationContext
            writer.execute{runCatching{
                FileOutputStream(File(app.noBackupFilesDir,"ui-feed77-$boot.jsonl"),true).use{out->
                    out.write((row.toString()+"\n").toByteArray());out.fd.sync()
                }
            }.onFailure{received.remove(id)}}
        }
    }
    private fun visible(view:TextView):Boolean{
        val rect=android.graphics.Rect()
        return view.isShown && view.hasWindowFocus() && view.getGlobalVisibleRect(rect) && rect.height()>=view.height && rect.width()>=view.width
    }
    fun bind(view:TextView,notices:JSONArray){
        if(!com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)return
        // Main-thread view binding: an earlier snapshot must not be credited on a later frame.
        val generation=(generations[view]?:0L)+1L
        generations[view]=generation
        val ids=(0 until notices.length()).mapNotNull{notices.optJSONObject(it)?.optString("id")}.filter{it.startsWith("case:") && it.length<=100 && it !in seen}
        if(ids.isEmpty() || !visible(view))return
        val observer=view.viewTreeObserver
        observer.addOnPreDrawListener(object:ViewTreeObserver.OnPreDrawListener{
            override fun onPreDraw():Boolean{
                if(observer.isAlive)observer.removeOnPreDrawListener(this)
                if(generations[view]!=generation || !visible(view))return true
                val at=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
                for(id in ids)if(seen.add(id)){
                    val row=JSONObject().put("notice_id",id).put("wall_ms",at).put("elapsed_ms",elapsed)
                        .put("evidence","visible_focused_UI_pre_draw_not_human_ack")
                    val ctx=view.context.applicationContext
                    writer.execute{runCatching{
                        val file=File(ctx.noBackupFilesDir,"ui-notices77-$boot.jsonl")
                        FileOutputStream(file,true).use{out->out.write((row.toString()+"\n").toByteArray());out.fd.sync()}
                    }.onFailure{seen.remove(id)}}
                }
                return true
            }
        })
    }
}
