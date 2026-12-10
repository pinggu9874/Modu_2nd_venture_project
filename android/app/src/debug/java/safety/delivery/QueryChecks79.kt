package safety.delivery
import android.app.Instrumentation
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.widget.TextView
import android.widget.EditText
import android.widget.Button
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

internal object QueryChecks79 {
 fun run(ins:Instrumentation):String {
  val ctx=ins.targetContext;check(Build.HARDWARE in setOf("ranchu","goldfish"));check(!FieldRuntime.running)
  val cfg=JSONObject(File(ctx.noBackupFilesDir,"query79-config.json").readText());check(cfg.getString("origin")=="http://127.0.0.1:18467")
  FieldStore(ctx).importConfig(cfg)
  val activity=ins.startActivitySync(Intent(ctx,Review71ForegroundActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  var dialog:AlertDialog?=null
  fun main(block:()->Unit)=ins.runOnMainSync(block)
  fun text():String {var value="";main{value=dialog!!.window!!.decorView.findViewWithTag<TextView>("query79-answer").text.toString()};return value}
  fun waitFor(predicate:()->Boolean){val end=SystemClock.elapsedRealtime()+12000;while(!predicate()){check(SystemClock.elapsedRealtime()<end){"query_render_timeout"};Thread.sleep(30)}}
  fun ask(q:String){main{val root=dialog!!.window!!.decorView;root.findViewWithTag<EditText>("query79-input").setText(q);val button=root.findViewWithTag<Button>("query79-send");check(button.isEnabled);button.performClick()}}
  val passed=JSONArray()
  try{
   main{dialog=QueryHelper79.show(activity)}
   for((q,expected) in listOf("아직 응답하지 않은 학생 누구야?" to "합성 미응답", "미확인 사건 있어?" to "합성 미확인", "합성 학생 마지막 위치" to "합성 위치", "동명이인 마지막 위치" to "구분해 주세요")){
    ask(q);waitFor{text().contains(expected)};check(text().contains("근거 시각"));passed.put(q)
   }
   ask("미확인 사건 있어?");waitFor{text().contains("조회하지 못했습니다")};check(!text().contains("합성 미확인"));passed.put("권한 거절 시 이전 답변 숨김")
   // Configuration change while an answer dialog remains open must hide private text.
   FieldStore(ctx).importConfig(JSONObject(cfg.toString()).put("session_id",UUID.randomUUID().toString()))
   waitFor{text().contains("행사·계정이 바뀌었습니다")};passed.put("설정 변경 시 즉시 답변 숨김")
   check(!FieldRuntime.running);return JSONObject().put("checks",passed).put("physical",false).put("mock_api",true).toString()
  }finally{main{dialog?.dismiss();activity.finish()}}
 }
}
