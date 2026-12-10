package safety.delivery

import android.content.Context
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Synthetic receipt fixtures for on-device cost measurement, separate from authoritative receipts. */
internal object ReviewStudentIndex {
    fun run(context:Context,mode:String):String {
        check(context.packageName.endsWith(".fieldtrial72") && com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        val fixture=JSONObject(File(context.noBackupFilesDir,"review71-fixture.json").readText())
        val cfg=JSONObject(fixture.getJSONObject("config").toString())
        check(cfg.getString("origin")=="http://127.0.0.1:18471")
        val ready=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            val cm=CookieManager.getInstance();val cookies=fixture.getJSONArray("cookies")
            for(i in 0 until cookies.length())cm.setCookie(cfg.getString("origin"),cookies.getString(i))
            cm.flush();ready.countDown()
        }
        check(ready.await(5,TimeUnit.SECONDS))
        val count=mode.substringAfterLast('-').toInt()
        require(count in setOf(1000,10000))
        val share=UUID.nameUUIDFromBytes("synthetic-index-v71-$count".toByteArray()).toString()
        cfg.put("share_id",share)
        val store=FieldStore(context)
        val folder=File(store.root,"student/${cfg.getLong("actor_id")}/$share")
        val packets=File(folder,"packets")
        val receipts=File(folder,"receipts")
        val samples=JSONArray()
        if(mode.startsWith("index-seed")){
            for(i in 1..count){
                val id=UUID.nameUUIDFromBytes("$share-$i".toByteArray()).toString()
                val file=File(packets,"$id.enc");val proof=File(receipts,"$id.enc")
                val body=JSONObject().put("request_id",id).put("session_id",share).put("sequence",i)
                    .put("kind","status").put("test_marker","synthetic_index_only")
                val digest=FieldStore.digest(body)
                if(!file.exists())store.write(file,JSONObject().put("body",body).put("digest",digest))
                if(!proof.exists())store.write(proof,JSONObject().put("request_id",id).put("share_id",share)
                    .put("digest",digest).put("wire_sha256",StudentTransport.wire(body)).put("disposition","accepted"))
                if(i%1000==0)File(context.noBackupFilesDir,"review71-index-progress").writeText("$count:$i")
            }
        }else{
            check(packets.list()!!.size==count && receipts.list()!!.size==count)
            val start=SystemClock.elapsedRealtime()
            var remaining=StudentQueue.drain(context,cfg,inventory=true){true}
            while(remaining>0 && SystemClock.elapsedRealtime()-start<600000)remaining=StudentQueue.drain(context,cfg,inventory=true){true}
            check(remaining==0)
            samples.put(SystemClock.elapsedRealtime()-start)
            repeat(3){
                val t=System.nanoTime()
                check(StudentQueue.drain(context,cfg,inventory=true){true}==0)
                samples.put((System.nanoTime()-t)/1000000.0)
            }
        }
        return JSONObject().put("count",count).put("mode",mode).put("cold_then_warm_ms",samples)
            .put("synthetic_local_receipts",true).put("no_sensors",true).toString()
    }
}

