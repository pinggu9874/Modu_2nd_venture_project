package safety.delivery

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.*
import org.json.JSONObject
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Explicit read-only text query; no audio input, AI request or command execution. */
object QueryHelper79 {
 fun show(ctx:Context):AlertDialog? {
  val config=FieldStore(ctx).config()?:return null;val identity=config.toString()
  val box=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;setPadding(24,20,24,20)}
  val input=EditText(ctx).apply{tag="query79-input";hint="미확인 사건 있어?";filters=arrayOf(android.text.InputFilter.LengthFilter(200))};box.addView(input)
  val button=Button(ctx).apply{tag="query79-send";text="근거 확인 · 조회만"};box.addView(button)
  val body=TextView(ctx).apply{tag="query79-answer";textSize=17f;text="미응답 학생 / 미확인 사건 / 학생 이름 마지막 위치. 인지·호출·종료를 실행하지 않습니다."}
  box.addView(ScrollView(ctx).apply{addView(body)},LinearLayout.LayoutParams(-1,0,1f))
  val dialog=AlertDialog.Builder(ctx).setTitle("교사 질의 도우미").setView(box).setNegativeButton("닫기",null).create()
  val io=Executors.newSingleThreadExecutor();val ui=Handler(Looper.getMainLooper())
  val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).callTimeout(8,TimeUnit.SECONDS).build()
  var active=true;var generation=0
  button.setOnClickListener {
   val query=input.text.toString().trim();if(query.isBlank())return@setOnClickListener
   val gen=++generation;button.isEnabled=false;body.text="최신 근거 확인 중…"
   io.execute {
    val result=runCatching {
     check(FieldStore(ctx).config()?.toString()==identity){"scope_changed"}
     val channel=config.getJSONObject("channels").getJSONObject("location")
     val url=config.getString("origin").trimEnd('/')+"/api/device/events/"+config.getString("event_id")+"/sources/"+channel.getString("source_id")+"/query/"
     val request=Request.Builder().url(url).header("Authorization","Device "+channel.getString("token")).post(JSONObject().put("query",query).toString().toRequestBody("application/json".toMediaType())).build()
     client.newCall(request).execute().use { r->
      check(r.code==200){"HTTP "+r.code};val raw=r.body?.byteStream()?.readNBytes(65537)?:error("empty");check(raw.size<=65536)
      val d=JSONObject(String(raw,Charsets.UTF_8));check(d.getString("event_id")==config.getString("event_id")&&d.getString("session_id")==config.getString("session_id")&&!d.getBoolean("mutated"))
      check(d.getString("status") in setOf("answer","ambiguous","unsupported"));val evidence=d.getJSONArray("evidence");check(evidence.length()<=51)
      d.getString("answer")+"\n\n조회 기준 "+d.getString("generated_at")+"\n"+(0 until evidence.length()).joinToString("\n"){evidence.getString(it)}+"\n\n"+d.getString("limitations")
     }
    }
    ui.post {
     if(!active||gen!=generation)return@post
     if(FieldStore(ctx).config()?.toString()!=identity){body.text="행사·계정이 바뀌었습니다. 창을 닫고 다시 확인하세요.";return@post}
     body.text=result.getOrElse{"조회하지 못했습니다. 연결·권한을 확인하세요. 이전 답변은 숨겼습니다."};button.isEnabled=true
    }
   }
  }
  val scopeTick=object:Runnable{override fun run(){
   if(!active)return
   if(FieldStore(ctx).config()?.toString()!=identity){generation++;client.dispatcher.cancelAll();body.text="행사·계정이 바뀌었습니다. 창을 닫고 다시 확인하세요.";button.isEnabled=false;input.isEnabled=false}
   else ui.postDelayed(this,500)
  }}
  ui.postDelayed(scopeTick,500)
  dialog.setOnDismissListener{active=false;generation++;ui.removeCallbacks(scopeTick);client.dispatcher.cancelAll();io.shutdownNow();body.text="";input.setText("")}
  dialog.show();dialog.window?.setLayout(-1,(ctx.resources.displayMetrics.heightPixels*.75).toInt());return dialog
 }
}
