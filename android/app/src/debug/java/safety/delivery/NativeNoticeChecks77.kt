package safety.delivery

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Real foreground emulator rendering. No server, sensor, permission or physical-phone changes. */
internal object NativeNoticeChecks77 {
    fun run(ctx:Context):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        check(!FieldRuntime.running)
        val type=FieldRuntime::class.java
        val field=type.getDeclaredField("notices").apply{isAccessible=true}
        val publish=type.getDeclaredMethod("publishNotices",java.lang.Long::class.java,JSONArray::class.java).apply{isAccessible=true}
        val signal=type.getDeclaredField("noticeSignal").apply{isAccessible=true}.get(FieldRuntime)
        val observers=signal.javaClass.getDeclaredField("observers").apply{isAccessible=true}
        val epoch=type.getDeclaredField("epoch").apply{isAccessible=true}
        val running=type.getDeclaredField("running").apply{isAccessible=true}
        val prior=FieldRuntime.notices
        val checks=JSONObject();val samples=JSONArray()
        fun observerCount()=(observers.get(signal) as Collection<*>).size
        fun send(items:JSONArray,signalled:Boolean=true){
            if(signalled)check(publish.invoke(FieldRuntime,null,items)==true)
            else field.set(FieldRuntime,items) // Same candidate, periodic-refresh baseline only.
        }
        fun notice(id:String)=JSONObject().put("id",id).put("text","합성 학생 SOS")
        fun show(target:Class<*>)=ctx.startActivity(Intent(ctx,target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        fun seen(id:String):JSONObject?=ctx.noBackupFilesDir.listFiles().orEmpty()
            .filter{it.name.startsWith("ui-notices77-")&&it.name.endsWith(".jsonl")}
            .flatMap{it.readLines()}.mapNotNull{runCatching{JSONObject(it)}.getOrNull()}
            .firstOrNull{it.optString("notice_id")==id}
        fun waitFor(label:String,test:()->Boolean){
            val end=SystemClock.elapsedRealtime()+12000
            while(!test()&&SystemClock.elapsedRealtime()<end)Thread.sleep(25)
            check(test()){label}
        }
        fun await(id:String):JSONObject{waitFor("visible_pre_draw_missing"){seen(id)!=null};return checkNotNull(seen(id))}
        try{
            val isolated=NoticeSignal77();var called=0
            val failing:()->Unit={error("synthetic observer failure")}
            val good:()->Unit={called++;Unit}
            isolated.add(failing);isolated.add(good);isolated.add(good);isolated.changed()
            check(called==1);isolated.remove(good);isolated.changed();check(called==1)
            checks.put("failed_observer_isolated_and_duplicate_subscription_suppressed",true)
            val superseded="case:${UUID.randomUUID()}:1";val current="case:${UUID.randomUUID()}:1"
            ctx.startActivity(Intent(ctx,ProbeGeneration77Activity::class.java)
                .putExtra("old_id",superseded).putExtra("new_id",current).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await(current);Thread.sleep(250);check(seen(superseded)==null)
            checks.put("superseded_before_frame_not_reported_visible",true)
            show(FieldActivity::class.java);waitFor("active_observer_missing"){observerCount()==2}
            val initial="case:${UUID.randomUUID()}:1";send(JSONArray().put(notice(initial)));await(initial)
            for(signalled in listOf(false,true))repeat(if(signalled)80 else 8){index->
                // One pending frame per sample. Keep every initial sample and its measured phase.
                Thread.sleep(100)
                val id="case:${UUID.randomUUID()}:1";val at=SystemClock.elapsedRealtime()
                send(JSONArray().put(notice(id)),signalled)
                val draw=await(id)
                samples.put(JSONObject().put("signal",signalled).put("index",index)
                    .put("publish_to_draw_ms",draw.getLong("elapsed_ms")-at))
            }
            show(StudentJoinActivity::class.java);waitFor("observer_not_removed_on_pause"){observerCount()==0}
            val hidden="case:${UUID.randomUUID()}:1";send(JSONArray().put(notice(hidden)));Thread.sleep(1300)
            check(seen(hidden)==null){"hidden_UI_claimed_visible"};checks.put("paused_does_not_claim_display",true)
            show(FieldActivity::class.java);waitFor("resume_observer_missing"){observerCount()==2};await(hidden)
            checks.put("resume_renders_latest_once",true)
            val burst=JSONArray();val ids=List(3){"case:${UUID.randomUUID()}:1"}
            for(id in ids){burst.put(notice(id));send(JSONArray(burst.toString()))}
            ids.forEach{await(it)};checks.put("burst_final_snapshot_keeps_three_cases",true)
            val saved=FieldRuntime.notices.toString();val stale=JSONArray().put(notice("case:${UUID.randomUUID()}:1"))
            running.setBoolean(FieldRuntime,true)
            try{check(publish.invoke(FieldRuntime,epoch.getLong(FieldRuntime)-1,stale)==false)}finally{running.setBoolean(FieldRuntime,false)}
            check(FieldRuntime.notices.toString()==saved);checks.put("stale_epoch_rejected",true)
            val originalEpoch=epoch.getLong(FieldRuntime)
            running.setBoolean(FieldRuntime,true);epoch.setLong(FieldRuntime,originalEpoch+1)
            try{check(publish.invoke(FieldRuntime,originalEpoch,stale)==false)}finally{
                running.setBoolean(FieldRuntime,false);epoch.setLong(FieldRuntime,originalEpoch)
            }
            check(FieldRuntime.notices.toString()==saved);checks.put("prior_event_epoch_cannot_replace_current_snapshot",true)
            check(publish.invoke(FieldRuntime,epoch.getLong(FieldRuntime),stale)==false)
            checks.put("stopped_runtime_rejects_feed_publication",true)
            running.setBoolean(FieldRuntime,true)
            try{
                for(code in listOf(401,403,404,410)){
                    send(JSONArray(saved))
                    check(!FieldRuntime.clearUnauthorizedNotices(epoch.getLong(FieldRuntime)-1,code))
                    check(FieldRuntime.notices.toString()==saved)
                    check(FieldRuntime.clearUnauthorizedNotices(epoch.getLong(FieldRuntime),code))
                    check(FieldRuntime.notices.length()==0)
                }
                send(JSONArray(saved));check(!FieldRuntime.clearUnauthorizedNotices(epoch.getLong(FieldRuntime),500))
                check(FieldRuntime.notices.toString()==saved)
            }finally{running.setBoolean(FieldRuntime,false)}
            checks.put("auth_rejection_clears_only_current_snapshot_not_transient_error",true)
            FieldRuntime.stop();check(FieldRuntime.notices.length()==0);checks.put("stop_clears_current_notices",true)
            show(StudentJoinActivity::class.java);waitFor("observer_leaked_after_pause"){observerCount()==0}
            checks.put("subscription_removed",true)
            val selected=(0 until samples.length()).map{samples.getJSONObject(it)}.filter{it.getBoolean("signal")}
            val values=selected.map{it.getLong("publish_to_draw_ms")}.sorted()
            // This is rendering after an already available snapshot, not end-to-end SOS acceptance.
            val p95=values[kotlin.math.ceil(values.size*.95).toInt()-1]
            checks.put("event_render_p95_within250ms",p95<=250)
            checks.put("all_80_unique_sos_drawn",selected.size==80)
            checks.put("event_render_p95_within3000ms",p95<=3000)
            val report=JSONObject().put("samples",samples).put("checks",checks)
                .put("event_p95_ms",p95).put("passed",checks.keys().asSequence().all{checks.getBoolean(it)})
                .put("comparison","same APK; notification signal disabled versus enabled")
                .put("real_device",false).put("network_used",false).put("human_hearing_verified",false)
            val output=File(ctx.noBackupFilesDir,"native-notice77-${UUID.randomUUID()}.json")
            check(output.createNewFile());output.writeText(report.toString())
            check(report.getBoolean("passed")){"event_render_threshold"}
            return report.toString()
        }finally{running.setBoolean(FieldRuntime,false);send(prior)}
    }
}
