package safety.delivery

import android.app.AlertDialog
import android.content.Context
import android.widget.*
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** On-demand history, bounded to 50 rows. Does not alter the live notice feed or any receipt. */
object NoticePages78 {
    fun show(ctx:Context):AlertDialog?{
        val initial=FieldStore(ctx).config()?:return null
        val identity=initial.toString()
        val area=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;setPadding(24,12,24,12)}
        val body=TextView(ctx).apply{tag="pages78-body";text="조회 준비 중";textSize=18f}
        val scroll=ScrollView(ctx).apply{addView(body)}
        area.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        val next=Button(ctx).apply{tag="pages78-next";text="다음 50건";isEnabled=false};area.addView(next)
        val first=Button(ctx).apply{tag="pages78-first";text="최신부터 다시 조회"};area.addView(first)
        val dialog=AlertDialog.Builder(ctx).setTitle("SOS·호출 이력 · 조회만 수행").setView(area).setNegativeButton("닫기",null).create()
        val io=Executors.newSingleThreadExecutor();val ui=Handler(Looper.getMainLooper())
        val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).callTimeout(9,TimeUnit.SECONDS).build()
        var active=true;var cursor:String?=null;var busy=false;var generation=0
        fun load(reset:Boolean){
            if(!active||busy)return
            busy=true;next.isEnabled=false;first.isEnabled=false;body.text="50건씩 조회 중…"
            if(reset)cursor=null
            val token=cursor;val gen=++generation
            io.execute{
                val result=runCatching{
                    check(FieldStore(ctx).config()?.toString()==identity){"scope_changed"}
                    val channel=initial.getJSONObject("channels").getJSONObject("location")
                    val address=initial.getString("origin").trimEnd('/')+"/api/device/events/"+initial.getString("event_id")+"/sources/"+channel.getString("source_id")+"/field-cases/"+(token?.let{"?cursor="+java.net.URLEncoder.encode(it,"UTF-8")}?:"")
                    http.newCall(Request.Builder().url(address).header("Authorization","Device "+channel.getString("token")).build()).execute().use{r->
                        check(r.code==200){"HTTP "+r.code}
                        val bytes=r.body?.byteStream()?.readNBytes(65537)?:error("empty")
                        check(bytes.size<=65536);val d=JSONObject(String(bytes,Charsets.UTF_8))
                        check(d.getString("event_id")==initial.getString("event_id")&&d.getString("session_id")==initial.getString("session_id"))
                        check(d.getJSONArray("results").length()<=50);d
                    }
                }
                ui.post{
                    if(!active||gen!=generation)return@post
                    busy=false
                    if(FieldStore(ctx).config()?.toString()!=identity){body.text="행사·계정 설정이 바뀌었습니다. 창을 닫고 다시 확인하세요.";cursor=null;return@post}
                    result.onSuccess{d->
                        val rows=d.getJSONArray("results")
                        body.text="조회 시각 "+d.getString("server_time")+"\n최신 50건 제한 없이 다음 페이지로 볼 수 있습니다.\n조회는 인지·직접 확인이 아닙니다.\n\n"+(0 until rows.length()).joinToString("\n\n"){
                            val row=rows.getJSONObject(it)
                            row.getString("name")+" · "+row.getString("origin")+" · "+row.getString("state")+"\n"+row.getString("received_at")+(if(row.optBoolean("removed"))"\n명단 해제됨 · "+row.optString("removed_at") else "")
                        }.ifBlank{"표시할 기록 없음"}
                        cursor=if(d.isNull("next_cursor"))null else d.getString("next_cursor")
                        next.isEnabled=cursor!=null;first.isEnabled=true;scroll.scrollTo(0,0)
                    }.onFailure{
                        cursor=null;body.text="조회하지 못했습니다. 연결·권한을 확인하고 최신부터 다시 조회하세요. 이전 내용은 숨겼습니다.";first.isEnabled=true
                    }
                }
            }
        }
        next.setOnClickListener{load(false)};first.setOnClickListener{load(true)}
        dialog.setOnDismissListener{active=false;generation++;http.dispatcher.cancelAll();io.shutdownNow();body.text=""}
        dialog.show();dialog.window?.setLayout(-1,(ctx.resources.displayMetrics.heightPixels*.8).toInt());load(true);return dialog
    }
}
