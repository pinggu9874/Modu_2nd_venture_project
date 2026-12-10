package safety.delivery

import android.app.Activity
import android.app.Application
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.*
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Column
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Preview status composable, synthetic idle stream; no real glasses or sensor claims. */
class PreviewHarness79Activity:ComponentActivity(){
 override fun onCreate(s:Bundle?){super.onCreate(s);check(Build.HARDWARE in setOf("ranchu","goldfish"));setContent{MaterialTheme{Column{Text("가상 Preview · 센서 수집 없음");VideoStatusPanel(this@PreviewHarness79Activity,VideoContinuation(),false,false,false,false,false,false,false,{},{},{})}}}}
}
class OutputChoice79Activity:Activity(){
 override fun onCreate(s:Bundle?){super.onCreate(s);FieldUi.present(this,TextView(this).apply{text="가상 Bluetooth 선택 시나리오 · 실제 출력 없음"})}
}

internal object UiChecks79 {
 fun run(ctx:Context,backlog:Boolean=false):String {
  check(Build.HARDWARE in setOf("ranchu","goldfish"));check(!FieldRuntime.running)
  val app=ctx.applicationContext as Application
  val handler=Handler(Looper.getMainLooper())
  val current=java.util.concurrent.atomic.AtomicReference<Activity?>()
  val callbacks=object:Application.ActivityLifecycleCallbacks{
   override fun onActivityResumed(a:Activity){current.set(a)}
   override fun onActivityCreated(a:Activity,s:Bundle?){}
   override fun onActivityStarted(a:Activity){}
   override fun onActivityPaused(a:Activity){current.compareAndSet(a,null)}
   override fun onActivityStopped(a:Activity){}
   override fun onActivitySaveInstanceState(a:Activity,s:Bundle){}
   override fun onActivityDestroyed(a:Activity){}
  }
  app.registerActivityLifecycleCallbacks(callbacks)
  fun main(action:()->Unit){val done=CountDownLatch(1);var failure:Throwable?=null;handler.post{try{action()}catch(e:Throwable){failure=e}finally{done.countDown()}};check(done.await(8,TimeUnit.SECONDS));failure?.let{throw it}}
  fun waitFor(label:String,condition:()->Boolean){val until=SystemClock.elapsedRealtime()+10000;while(!condition()&&SystemClock.elapsedRealtime()<until)Thread.sleep(30);check(condition()){label}}
  fun show(type:Class<out Activity>):Activity {ctx.startActivity(Intent(ctx,type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));waitFor("Activity resume "+type.simpleName){current.get()?.javaClass==type};Thread.sleep(250);return checkNotNull(current.get())}
  fun views(view:View):List<View> = listOf(view)+(if(view is ViewGroup)(0 until view.childCount).flatMap{views(view.getChildAt(it))}else emptyList())
  val publish=FieldRuntime::class.java.getDeclaredMethod("publishNotices",java.lang.Long::class.java,JSONArray::class.java).apply{isAccessible=true}
  val prior=FieldRuntime.notices
  val beforeCapture=FieldRuntime.captureGeneration.get()
  fun send(rows:JSONArray){check(publish.invoke(FieldRuntime,null,rows)==true)}
  fun seen(id:String)=ctx.noBackupFilesDir.listFiles().orEmpty().filter{it.name.startsWith("ui-notices77-")&&it.name.endsWith(".jsonl")}.flatMap{it.readLines()}.mapNotNull{runCatching{JSONObject(it)}.getOrNull()}.firstOrNull{it.optString("notice_id")==id}
  val results=JSONArray();val output=JSONArray()
  val progress=java.io.File(ctx.noBackupFilesDir,"p0-ui79-progress-${UUID.randomUUID()}.jsonl")
  fun checkpoint(value:JSONObject){java.io.FileOutputStream(progress,true).use{it.write((value.toString()+"\n").toByteArray());it.fd.sync()}}
  try{
   // P0-2 first: actual AlertDialog and durable preference checks with fake device lists.
   val activity=show(OutputChoice79Activity::class.java)
   val fixture=OutputPolicy79.Device(79,"RB Meta a1b2",8)
   val prefs=ctx.getSharedPreferences("audio-route79",Context.MODE_PRIVATE)
   val previous=prefs.getString("selected_name_hash_0",null);val previousType=prefs.getInt("selected_type_0",-1)
   try{
    for((name,rows) in listOf("single" to listOf(fixture),"zero" to emptyList(),"multiple" to listOf(fixture,fixture.copy(id=80,name="RB Meta c3d4")))){
     var dialog:AlertDialog?=null
     main{dialog=OutputSelection79.show(activity,0,rows)}
     Thread.sleep(200)
     main{
      val d=checkNotNull(dialog);check(d.isShowing)
      if(rows.isEmpty())check(d.findViewById<TextView>(android.R.id.message).text.contains("없습니다"))
      else {check(d.listView.count==rows.size);d.listView.performItemClick(d.listView.getChildAt(0),0,d.listView.adapter.getItemId(0));check(OutputSelection79.selected(ctx,0)==OutputPolicy79.nameHash(fixture.name))}
      d.dismiss()
     }
     val choice=OutputPolicy79.choose(rows,true,false)
     check(choice.needsSelection==(rows.size!=1))
     output.put(JSONObject().put("scenario",name).put("dialog_verified",true).put("automatic_choice",choice.id?:JSONObject.NULL).put("actual_bluetooth",false))
     checkpoint(JSONObject().put("audio_scenario",output.getJSONObject(output.length()-1)))
    }
   }finally{prefs.edit().apply{if(previous==null)remove("selected_name_hash_0")else putString("selected_name_hash_0",previous);if(previousType<0)remove("selected_type_0")else putInt("selected_type_0",previousType)}.commit()}
   // Four requested screens, 80 distinct publications each. No hidden list credit.
   for((name,type) in listOf("Preview" to PreviewHarness79Activity::class.java,"Field" to FieldActivity::class.java,"Delivery" to DeliveryActivity::class.java,"Settings" to DeliveryActivity::class.java)){
    send(JSONArray());val a=show(type)
    if(name=="Settings")main{val button=views(a.window.decorView).filterIsInstance<Button>().first{it.text.toString()=="관리"};button.performClick()}
    val times=mutableListOf<Long>()
    val open=JSONArray()
    repeat(if(backlog)3 else 80){
     if(backlog && name=="Preview" && it>0)Thread.sleep(if(it==1)120000 else 180000)
     val id="case:${UUID.randomUUID()}:1";val at=SystemClock.elapsedRealtime()
     val row=JSONObject().put("id",id).put("text","합성 학생 SOS $name ${it+1}").put("priority",3)
         .put("created_at",java.time.Instant.now().toString())
     open.put(row)
     send(if(backlog)JSONArray(open.toString()) else JSONArray().put(row))
     try{waitFor("$name draw ${it+1}"){seen(id)!=null}}catch(e:Exception){
      var diagnostics=""
      main{diagnostics=views(a.window.decorView).filter{it.tag=="teacher-sos-banner79"}.joinToString{v->val r=android.graphics.Rect();"shown=${v.isShown} focus=${v.hasWindowFocus()} size=${v.width}x${v.height} rect=${v.getGlobalVisibleRect(r)}:$r"}}
      throw IllegalStateException("$name draw missing; $diagnostics",e)
     }
     times.add(checkNotNull(seen(id)).getLong("elapsed_ms")-at)
    }
    val sorted=times.sorted();val p95=sorted[kotlin.math.ceil(sorted.size*.95).toInt()-1];check(p95<=3000)
    results.put(JSONObject().put("screen",name).put("count",times.size).put("p95_ms",p95).put("max_ms",sorted.last()).put("samples_ms",JSONArray(times)))
    checkpoint(JSONObject().put("screen",results.getJSONObject(results.length()-1)))
   }
   // Student identity boundary: same current teacher snapshot must not be projected.
   val student=show(StudentPortalActivity::class.java)
   main{check(views(student.window.decorView).none{it.tag=="teacher-sos-banner79"})}
   check(!FieldRuntime.running && beforeCapture==FieldRuntime.captureGeneration.get())
   return JSONObject().put("passed",true).put("audio_scenarios",output).put("screens",results).put("student_boundary",true).put("capture_unchanged",true).put("physical_glasses",false).put("network_used",false).put("limit","publish-to-draw only; Preview status composable uses an idle synthetic stream; not human hearing").toString()
  }finally{send(prior);app.unregisterActivityLifecycleCallbacks(callbacks)}
 }
}
