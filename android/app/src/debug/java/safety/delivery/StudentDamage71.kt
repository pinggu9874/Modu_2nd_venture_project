package safety.delivery
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.security.MessageDigest

/** Builds its own synthetic damage fixtures. Never selects a pre-existing share body. */
internal object StudentDamage71 {
    fun run(ctx:Context, mode:String):String {
        require(ctx.packageName.endsWith(".fieldtrial72") || ctx.packageName.endsWith(".fieldnet71"))
        val fixture=JSONObject(File(ctx.noBackupFilesDir,"review71-fixture.json").readText())
        check(fixture.optBoolean("damage_fixture"))
        val cfg=fixture.getJSONObject("config")
        val origin=cfg.getString("origin")
        check(origin=="http://127.0.0.1:18571")
        val ready=CountDownLatch(1)
        Handler(Looper.getMainLooper()).post{
            val cookies=CookieManager.getInstance();val arr=fixture.getJSONArray("cookies")
            for(n in 0 until arr.length())cookies.setCookie(origin,arr.getString(n))
            cookies.flush();ready.countDown()
        }
        check(ready.await(5,TimeUnit.SECONDS))
        val actor=cfg.getLong("actor_id")
        val session=StudentTransport.session(origin,actor)
        val id=cfg.getString("share_id")
        val feed=StudentTransport.request(origin,"/api/work/events/"+cfg.getString("event_id")+"/shares/$id/feed/",session.actor)
        check(feed.optBoolean("synthetic_capture"))
        val store=FieldStore(ctx)
        val folder=File(store.root,"student/$actor/$id")
        val ids=(0..3).map{UUID.nameUUIDFromBytes("$id-$it".toByteArray()).toString()}
        val files=ids.map { File(folder,"packets/$it.enc") }
        val badReceipt=File(folder,"receipts/"+files[1].name)
        val holder=File(folder,"synthetic-fault-original.bytes")
        fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        val boot=UUID.nameUUIDFromBytes(id.toByteArray()).toString()
        if(mode=="damage-seed"){
            check(!folder.exists())
            for((n,file) in files.withIndex()){
                val body=JSONObject().put("request_id",ids[n]).put("session_id",id).put("boot_id",boot)
                    .put("sequence",n).put("monotonic_ms",n*100).put("observed_at",Instant.now().toString())
                    .put("kind","location").put("payload",JSONObject().put("lat",1).put("lon",1).put("accuracy_m",5))
                store.write(file,JSONObject().put("body",body).put("digest",FieldStore.digest(body)))
            }
            // Both the intact original and every injected damaged byte remain identifiable.
            check(holder.createNewFile());holder.writeBytes(files[0].readBytes())
            files[0].writeBytes(byteArrayOf(1,7,1))
            store.write(badReceipt,JSONObject().put("request_id","wrong_test_identity"))
        } else {
            check(mode=="damage-repair" && holder.isFile)
            check(files[0].readBytes().contentEquals(byteArrayOf(1,7,1)))
            val quarantined=File(folder,"synthetic-fault-ciphertext.bytes")
            check(quarantined.createNewFile());quarantined.writeBytes(files[0].readBytes())
            files[0].writeBytes(holder.readBytes())
            StudentQueue.retrySuspects(folder)
        }
        val before=hash(badReceipt.readBytes())
        var pending=StudentQueue.drain(ctx,cfg,inventory=true){true}
        check(hash(badReceipt.readBytes())==before)
        val suspects=StudentQueue.suspects(folder)
        val repairs=File(folder,"receipt-repairs/"+files[1].nameWithoutExtension).listFiles()?.size ?: 0
        check(repairs==1)
        if(mode=="damage-seed")check(pending==1 && suspects==1)
        else check(pending==0 && suspects==0 && hash(holder.readBytes())==hash(files[0].readBytes()))
        return JSONObject().put("mode",mode).put("pending",pending).put("suspects",suspects)
            .put("preserved_bad_receipt_sha",before).put("appended_repair_receipts",repairs)
            .put("original_count",files.size).put("no_sensors",true).toString()
    }
}

