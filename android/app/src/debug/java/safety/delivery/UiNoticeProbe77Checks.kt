package safety.delivery
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal object UiNoticeProbe77Checks {
 fun run(ctx:Context):String {
  check(Build.HARDWARE in setOf("ranchu","goldfish"));check(!FieldRuntime.running)
  val prior=FieldRuntime.notices;val one="case:"+UUID.randomUUID()+":1";val two="case:"+UUID.randomUUID()+":1"
  val publish=FieldRuntime::class.java.getDeclaredMethod("publishNotices",java.lang.Long::class.java,JSONArray::class.java).apply{isAccessible=true}
  fun set(value:JSONArray){check(publish.invoke(FieldRuntime,null,value)==true)}
  fun contains(id:String)=ctx.noBackupFilesDir.listFiles()?.filter{it.name.startsWith("ui-notices77-")&&it.name.endsWith(".jsonl")}?.any{it.readText().contains(id)}==true
  fun show(type:Class<*>)=ctx.startActivity(Intent(ctx,type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
  fun notice(id:String)=JSONArray().put(JSONObject().put("id",id).put("text","합성 학생 SOS"))
  fun await(id:String){val until=SystemClock.elapsedRealtime()+12000;while(!contains(id)&&SystemClock.elapsedRealtime()<until)Thread.sleep(100);check(contains(id)){"UI_pre_draw_record_missing"}}
  try {
   set(notice(one));show(FieldActivity::class.java);await(one)
   show(StudentJoinActivity::class.java);Thread.sleep(1000);set(notice(two));Thread.sleep(1600)
   check(!contains(two)){"hidden_UI_recorded_as_displayed"}
   show(FieldActivity::class.java);await(two)
   return JSONObject().put("visible_recorded",true).put("hidden_not_recorded",true).put("return_recorded",true).put("human_ack",false).toString()
  }finally{set(prior)}
 }
}
