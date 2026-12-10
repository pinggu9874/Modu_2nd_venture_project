package safety.delivery
import android.app.Instrumentation
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.widget.TextView
import android.widget.Button
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

internal object NoticePagesChecks78 {
 fun run(ins:Instrumentation):String {
  val ctx=ins.targetContext
  check(Build.HARDWARE in setOf("ranchu","goldfish"))
  check(!FieldRuntime.running)
  val cfg=JSONObject(File(ctx.noBackupFilesDir,"pages78-config.json").readText())
  check(cfg.getString("origin")=="http://127.0.0.1:18467")
  FieldStore(ctx).importConfig(cfg)
  val activity=ins.startActivitySync(Intent(ctx,Review71ForegroundActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  var dialog:AlertDialog?=null
  fun main(block:()->Unit)=ins.runOnMainSync(block)
  fun text():String {var value="";main{val view=dialog!!.window!!.decorView.findViewWithTag<TextView>("pages78-body");if(view.isShown&&view.height>0)value=view.text.toString()};return value}
  fun click(tag:String){main{val b=dialog!!.window!!.decorView.findViewWithTag<Button>(tag);check(b.isEnabled);b.performClick()}}
  fun waitFor(test:()->Boolean){val end=SystemClock.elapsedRealtime()+12000;while(!test()){check(SystemClock.elapsedRealtime()<end){"page_render_timeout"};Thread.sleep(25)}}
  val ids=mutableSetOf<Int>();val checks=JSONArray()
  try{
   main{dialog=NoticePages78.show(activity)}
   repeat(5){page->
    waitFor{text().contains("합성학생-"+(250-page*50))}
    val found=Regex("합성학생-([0-9]+)").findAll(text()).map{it.groupValues[1].toInt()}.toList()
    check(found.size==50&&found.toSet().size==50);check(found.none{it in ids});ids.addAll(found)
    if(page<4)click("pages78-next")
   }
   check(ids==(1..250).toSet());checks.put("250_names_in_five_actual_Android_dialog_pages")
   main{check(!dialog!!.window!!.decorView.findViewWithTag<Button>("pages78-next").isEnabled)}
   checks.put("last_page_next_disabled")
   click("pages78-first");waitFor{text().contains("조회하지 못했습니다")}
   check(!text().contains("합성학생-"));checks.put("HTTP403_discards_previous_page")
   return JSONObject().put("checks",checks).put("unique",ids.size).put("physical",false).put("mock_api",true).toString()
  }finally{main{dialog?.dismiss();activity.finish()}}
 }
}
