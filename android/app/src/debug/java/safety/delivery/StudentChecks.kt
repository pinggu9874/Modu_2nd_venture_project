package safety.delivery

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A loopback-only fixture and an isolated Android emulator. No physical microphone or glasses. */
internal object StudentChecks {
    fun run(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val fixture=JSONObject(File(ctx.noBackupFilesDir,"student70-fixture.json").readText())
        val cfg=fixture.getJSONObject("config")
        check(cfg.getString("origin")=="http://127.0.0.1:18470")
        val latch=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            val cookies=CookieManager.getInstance()
            val raw=fixture.getJSONArray("cookies")
            for(i in 0 until raw.length())cookies.setCookie(cfg.getString("origin"),raw.getString(i))
            cookies.flush()
            ctx.startActivity(Intent(ctx,StudentPortalActivity::class.java).putExtra("origin",cfg.getString("origin")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            latch.countDown()
        }
        check(latch.await(10,TimeUnit.SECONDS))
        Thread.sleep(1000)
        StudentTransport.session(cfg.getString("origin"),cfg.getLong("actor_id"))
        val store=FieldStore(ctx)
        val folder=File(store.root,"student/${cfg.getLong("actor_id")}/${cfg.getString("share_id")}")
        val serviceStarted=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            ctx.startForegroundService(Intent(ctx,StudentShareService::class.java).putExtra("share",cfg.toString()))
            serviceStarted.countDown()
        }
        check(serviceStarted.await(40,TimeUnit.SECONDS)){"portal_startup_timeout"}
        val deadline=System.currentTimeMillis()+30000
        var packets=emptyList<File>()
        while(System.currentTimeMillis()<deadline){
            packets=File(folder,"packets").listFiles{f->f.name.endsWith(".enc")}?.toList() ?: emptyList()
            if(packets.size>=30)break
            Thread.sleep(250)
        }
        check(packets.size>=30){"student_capture_missing:"+StudentShareService.status}
        val snapshots=packets.associateWith{it.readBytes().contentHashCode()}
        StudentShareService.requestStop(ctx,"emulator_stop")
        Thread.sleep(2000)
        val after=File(folder,"packets").listFiles{f->f.name.endsWith(".enc")}!!.size
        Thread.sleep(1200)
        check(File(folder,"packets").listFiles{f->f.name.endsWith(".enc")}!!.size==after)
        check(snapshots.all{(file,digest)->file.readBytes().contentHashCode()==digest})
        var remaining=StudentQueue.drain(ctx,cfg){true}
        val finish=System.currentTimeMillis()+30000
        while(remaining>0&&System.currentTimeMillis()<finish)remaining=StudentQueue.drain(ctx,cfg){true}
        check(remaining==0){"pending_after_drain"}
        val all=File(folder,"packets").listFiles{f->f.name.endsWith(".enc")}!!
        val receipts=File(folder,"receipts").listFiles{f->f.name.endsWith(".enc")}!!
        check(all.size==receipts.size){"receipt_count_mismatch"}
        check(all.all{file->!file.readBytes().toString(Charsets.UTF_8).contains("pcm_s16le")})
        val types=all.map{store.read(it).getJSONObject("body").getString("kind")}.toSet()
        check("audio" in types){"no_audio_type"}
        val session=StudentTransport.session(cfg.getString("origin"),cfg.getLong("actor_id"))
        val feed=StudentTransport.request(cfg.getString("origin"),"/api/work/events/${cfg.getString("event_id")}/shares/${cfg.getString("share_id")}/feed/",session.actor)
        check(!feed.getBoolean("allowed")){"stop_not_applied"}
        FieldOutput.enqueue(ctx,"emulator-output-70",0)
        var output=FieldOutput.state(ctx,"emulator-output-70")
        val outputDeadline=System.currentTimeMillis()+15000
        while(output.optString("state") in setOf("queued","interrupted_uncertain")&&System.currentTimeMillis()<outputDeadline){Thread.sleep(100);output=FieldOutput.state(ctx,"emulator-output-70")}
        check(output.getString("state") in setOf("rendered","output_unconfirmed","output_failed"))
        check(!output.optBoolean("human_ack"))
        FieldOutput.stop()
        return JSONObject().put("packets",all.size).put("receipts",receipts.size)
            .put("audio",types.contains("audio")).put("location",types.contains("location"))
            .put("originals_preserved",true).put("stopped_no_new_capture",true)
            .put("output_state",output.getString("state")).put("human_ack",false).toString()
    }
}
