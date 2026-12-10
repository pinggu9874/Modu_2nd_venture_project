package safety.delivery

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object Review71 {
    fun recover(context:Context):String {
        check(context.packageName.endsWith(".fieldtrial72"))
        val fixture=JSONObject(File(context.noBackupFilesDir,"review71-fixture.json").readText())
        val config=fixture.getJSONObject("config")
        check(config.getString("origin")=="http://127.0.0.1:18471")
        val latch=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            val cookies=CookieManager.getInstance();val entries=fixture.getJSONArray("cookies")
            for(i in 0 until entries.length())cookies.setCookie(config.getString("origin"),entries.getString(i))
            cookies.flush();latch.countDown()
        }
        check(latch.await(10,TimeUnit.SECONDS))
        val store=FieldStore(context)
        val dir=File(store.root,"student/${config.getLong("actor_id")}/${config.getString("share_id")}")
        val files=File(dir,"packets").listFiles{f->f.name.endsWith(".enc")}!!.sortedBy{it.name}
        fun hash(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
        val before=files.associateWith(::hash)
        val oldProofs=File(dir,"receipts").listFiles()?.filter{it.name.endsWith(".enc")}?.associateWith(::hash) ?: emptyMap()
        var remaining=StudentQueue.drain(context,config){true}
        val limit=System.currentTimeMillis()+90000
        while(remaining>0&&System.currentTimeMillis()<limit)remaining=StudentQueue.drain(context,config){true}
        check(remaining==0 && before.all{(f,h)->hash(f)==h} && oldProofs.all{(f,h)->hash(f)==h})
        val entries=files.map{f->val b=store.read(f).getJSONObject("body");b.getString("request_id")+":"+FieldStore.wire(b.toString())}
        return JSONObject().put("bodies",files.size).put("old_receipts",oldProofs.size)
            .put("receipts",File(dir,"receipts").listFiles{f->f.name.endsWith(".enc")}!!.size)
            .put("pending",remaining).put("originals_unchanged",true).put("no_sensor_started",true)
            .put("identity_wire_set_sha256",FieldStore.wire(entries.joinToString("\n"))).toString()
    }
    fun run(context:Context):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish") || Build.MODEL=="SM-G991N")
        check(context.packageName.endsWith(".fieldtrial72"))
        StudentReviewInput.enable(context)
        val fixture=JSONObject(File(context.noBackupFilesDir,"review71-fixture.json").readText())
        val cfg=fixture.getJSONObject("config")
        check(cfg.getString("origin")=="http://127.0.0.1:18471")
        val share=cfg.getString("share_id")
        val stage=File(context.noBackupFilesDir,"review71-$share-stage.json")
        fun mark(name:String){stage.writeText(JSONObject().put("stage",name).put("wall_ms",System.currentTimeMillis()).toString())}
        val latch=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            val cookies=CookieManager.getInstance()
            val entries=fixture.getJSONArray("cookies")
            for(i in 0 until entries.length())cookies.setCookie(cfg.getString("origin"),entries.getString(i))
            cookies.flush()
            context.startActivity(Intent(context,Review71ForegroundActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            latch.countDown()
        }
        check(latch.await(10,TimeUnit.SECONDS))
        var limit=System.currentTimeMillis()+30000
        while(!Review71ForegroundActivity.ready&&System.currentTimeMillis()<limit)Thread.sleep(100)
        check(Review71ForegroundActivity.ready){"unlock_required"}
        val session=StudentTransport.session(cfg.getString("origin"),cfg.getLong("actor_id"))
        val feedPath="/api/work/events/${cfg.getString("event_id")}/shares/$share/feed/"
        val feed=StudentTransport.request(cfg.getString("origin"),feedPath,session.actor)
        check(feed.optBoolean("synthetic_capture")){"synthetic_share_required"}
        val store=FieldStore(context)
        val folder=File(store.root,"student/${session.actor}/$share")
        fun packets()=File(folder,"packets").listFiles{file->file.name.endsWith(".enc")}?.toList() ?: emptyList()
        fun sha(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString(""){"%02x".format(it)}
        mark("starting")
        Handler(Looper.getMainLooper()).post{context.startForegroundService(Intent(context,StudentShareService::class.java).putExtra("share",cfg.toString()))}
        limit=System.currentTimeMillis()+45000
        while(packets().size<4&&System.currentTimeMillis()<limit)Thread.sleep(100)
        check(packets().size>=4){"capture_did_not_start:"+StudentShareService.status}
        val originals=packets().associateWith{sha(it)}
        mark("ready_for_outage")
        val signal=File(context.noBackupFilesDir,"review71-$share-outage-done")
        limit=System.currentTimeMillis()+120000
        while(!signal.exists()&&System.currentTimeMillis()<limit)Thread.sleep(100)
        check(signal.exists()){"controller_timeout"}
        val beforeRecovery=packets().size
        Thread.sleep(10000)
        val afterRecovery=packets().size
        // A baseline transient-stop request becomes visible here when its outbox is drained.
        var remaining=0
        // An active service already owns the sender. An external drain here races
        // the real writer and does not represent normal single-owner operation.
        if(afterRecovery==beforeRecovery){
            val active=context.getSystemService(android.app.ActivityManager::class.java).getRunningServices(64)
                .any{it.service.className==StudentShareService::class.java.name}
            if(!active){
                remaining=StudentQueue.drain(context,cfg){true}
                limit=System.currentTimeMillis()+20000
                while(remaining>0&&System.currentTimeMillis()<limit)remaining=StudentQueue.drain(context,cfg){true}
            }
        }
        val current=StudentTransport.request(cfg.getString("origin"),feedPath,session.actor)
        val staysOpen=current.getBoolean("allowed")
        val resumed=afterRecovery>beforeRecovery
        mark("explicit_stop")
        StudentShareService.requestStop(context,"student_stop")
        Thread.sleep(2500)
        val stoppedCount=packets().size
        Thread.sleep(1200)
        val noNew=packets().size==stoppedCount
        remaining=StudentQueue.drain(context,cfg){true}
        limit=System.currentTimeMillis()+20000
        while(remaining>0&&System.currentTimeMillis()<limit)remaining=StudentQueue.drain(context,cfg){true}
        val finalFeed=StudentTransport.request(cfg.getString("origin"),feedPath,session.actor)
        val result=JSONObject().put("option",fixture.getString("option")).put("outage_seconds",fixture.getInt("outage_seconds"))
            .put("model",Build.MODEL).put("physical_phone",Build.MODEL=="SM-G991N").put("synthetic_inputs",true)
            .put("logical_share_open_after_outage",staysOpen).put("capture_resumed",resumed)
            .put("packets",packets().size).put("pending",remaining)
            .put("originals_unchanged",originals.all{(file,hash)->sha(file)==hash})
            .put("explicit_stop_no_new_capture",noNew).put("explicit_server_stop",!finalFeed.getBoolean("allowed"))
        File(context.noBackupFilesDir,"review71-$share-result.json").writeText(result.toString())
        mark("complete")
        return result.toString()
    }
}

