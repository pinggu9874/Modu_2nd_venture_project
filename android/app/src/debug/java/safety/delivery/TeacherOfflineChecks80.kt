package safety.delivery
import android.app.Instrumentation
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.CheckBox
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

internal object TeacherOfflineChecks80 {
 fun run(ins:Instrumentation,phase:String):String {
  check(Build.HARDWARE in setOf("ranchu","goldfish"));val ctx=ins.targetContext
  check(!FieldRuntime.running)
  val cfg=JSONObject(File(ctx.noBackupFilesDir,"offline80-config.json").readText())
  check(cfg.getString("origin")=="http://127.0.0.1:18467")
  val store=FieldStore(ctx)
  if(phase=="warm")store.importConfig(cfg)
  check(store.config()!=null)
  val activity=ins.startActivitySync(Intent(ctx,Review71ForegroundActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  var dialog:AlertDialog?=null;val checks=JSONArray()
  fun main(block:()->Unit)=ins.runOnMainSync(block)
  fun waitFor(test:()->Boolean){val end=SystemClock.elapsedRealtime()+30000;while(!test()){check(SystemClock.elapsedRealtime()<end){"offline80_timeout_"+phase+":"+TeacherOffline80.banner()};Thread.sleep(100)}}
  fun files(suffix:String)=File(store.root,"teacher-offline80").walkTopDown().filter{it.isFile&&it.name.endsWith(suffix)}.toList()
  fun views(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{views(v.getChildAt(it))} else emptyList())
  fun text():String {var result="";main{result=views(dialog!!.window!!.decorView).filterIsInstance<TextView>().joinToString("\n"){it.text.toString()}};return result}
  fun open(){main{dialog?.dismiss();dialog=TeacherOffline80.show(activity)}}
  try {
   TeacherOffline80.observe(ctx,true)
   if(phase=="warm"){
    waitFor{TeacherOffline80.banner().contains("서버 미반영 0건")&&!TeacherOffline80.banner().contains("미동기화")}
    open();waitFor{text().contains("합성가")&&text().contains("집합 장소: 합성 운동장")}
    check(files(".command.enc").isEmpty());checks.put("real_api_snapshot_native_readonly_names_groups_place")
    TeacherOffline80.observe(ctx,true);Thread.sleep(1200);check(files(".enc").count{it.name.startsWith("snapshot-")}==1);checks.put("unchanged_roster_not_rewritten_each_poll")
   } else if(phase in listOf("offline","restart")){
    waitFor{TeacherOffline80.banner().startsWith("오프라인 —")}
    check(TeacherOffline80.banner().contains("SOS 수신 불가 — 직접 확인"));open();waitFor{text().contains("합성가")}
    val boxes=mutableListOf<CheckBox>();main{boxes.addAll(views(dialog!!.window!!.decorView).filterIsInstance<CheckBox>())};check(boxes.size==2)
    if(phase=="offline"){
     for(box in boxes){main{check(box.isEnabled);box.performClick()};waitFor{var yes=false;main{yes=box.isEnabled};yes}}
     waitFor{files(".command.enc").size==2};checks.put("two_manual_checks_encrypted_durable_while_server_down")
    }else{main{check(boxes.all{it.isChecked})};checks.put("process_restart_restores_cached_roster_and_checks")}
    waitFor{TeacherOffline80.banner().contains("서버 미반영 2건")};check(files(".receipt.enc").isEmpty());check(files(".command.enc").all{!it.readBytes().toString(Charsets.UTF_8).contains("snapshot_token")})
   } else if(phase=="recover"){
    waitFor{TeacherOffline80.observe(ctx,true);files(".receipt.enc").size==2}
    val ids=mutableSetOf<String>();val proofs=JSONArray()
    for(file in files(".command.enc")){
     val wrapper=store.read(file);val wire=wrapper.getString("wire");val b=JSONObject(wire);val ack=store.read(file.parentFile!!.listFiles()!!.first{it.name.startsWith(file.name+".")&&it.name.endsWith(".receipt.enc")})
     val sha=MessageDigest.getInstance("SHA-256").digest(wire.toByteArray()).joinToString(""){"%02x".format(it)}
     check(ack.getString("request_id")==b.getString("request_id")&&ack.getString("wire_sha256")==sha);check(!ack.getBoolean("attendance_mutated"));check(ids.add(ack.getString("request_id")))
     proofs.put(JSONObject().put("id",ack.getString("request_id")).put("wire_sha256",sha).put("command_digest",ack.getString("command_digest")))
    }
    File(ctx.noBackupFilesDir,"offline80-receipts.json").writeText(proofs.toString());checks.put("lost_response_retry_409_exact_two_receipts_originals_preserved")
   } else if(phase=="denied"||phase=="deniedrestart"){
    waitFor{TeacherOffline80.banner().contains("권한 확인 필요")};open();check(!text().contains("합성가"));check(files(".command.enc").size==2);checks.put("revoked_device_hides_cache_without_deleting_evidence")
   } else error("Unknown phase")
   return JSONObject().put("phase",phase).put("checks",checks).put("physical",false).put("mock_api",false).toString()
  }finally{main{dialog?.dismiss();activity.finish()}}
 }
}
