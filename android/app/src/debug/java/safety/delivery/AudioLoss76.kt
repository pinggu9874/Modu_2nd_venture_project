package safety.delivery

import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** Emulator-only stall/process-death regression. Never enables a physical microphone. */
internal object AudioLoss76 {
    private fun waitFor(ms:Long,ok:()->Boolean){
        val until=SystemClock.elapsedRealtime()+ms
        while(!ok()){check(SystemClock.elapsedRealtime()<until){"audio76_timeout: ${FieldRuntime.status}; ${FieldRuntime.profileLabel()}"};Thread.sleep(100)}
    }
    private fun save(file:File,data:String){check(file.createNewFile());FileOutputStream(file).use{it.write(data.toByteArray());it.fd.sync()}}
    fun run(ctx:Context,mode:String):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish") && !FieldRuntime.running)
        val spec=JSONObject(File(ctx.noBackupFilesDir,"v069-soak.json").readText())
        val cfg=spec.getJSONObject("field");check(cfg.getString("origin")=="http://127.0.0.1:18467" || mode=="audio76-audit" && cfg.getString("origin")=="https://school.example.invalid")
        val store=FieldStore(ctx);store.importConfig(cfg)
        if(mode=="audio76-audit")return audit(ctx,store,cfg)
        if(mode=="audio76-recover"){
            FieldRuntime.start(ctx,false)
            try{
                AudioInbox.recover(ctx)
                waitFor(90000){store.items(cfg).size==160 && store.pending(cfg).isEmpty()}
                check(!FieldRuntime.wantGlassesAudio){"restart_started_collection"}
                return audit(ctx,store,cfg)
            }finally{FieldRuntime.stop()}
        }
        check(mode in setOf("audio76-stall","audio76-crash"))
        AndroidDeliveryHub.changeEndpoint(ctx,cfg.getString("origin"))
        AndroidDeliveryHub.importCredential(ctx,spec.getJSONObject("video").toString().toByteArray(),preservationConfirmed=true)
        FieldRuntime.start(ctx,true)
        StorageCapacity.get(ctx).refresh()
        try{
            waitFor(65000){FieldRuntime.audioEnabled()}
            val crash=mode=="audio76-crash";val target=if(crash)160 else 640
            AudioInbox.debugHoldPromotion(if(crash)600000 else 35000)
            val first=SystemClock.elapsedRealtime()
            val pcm=ByteArray(2048){(it%229).toByte()}
            repeat(target){i->
                val delay=first+i*64L-SystemClock.elapsedRealtime();if(delay>0)Thread.sleep(delay)
                AudioTrace76.hit("fixture_offered");FieldRuntime.pcm(ByteBuffer.wrap(pcm),i*64000L)
            }
            AudioTrace76.persist()
            val stats=AudioTrace76.snapshot()
            save(File(ctx.noBackupFilesDir,"audio76-checkpoint.json"),stats.put("target",target).toString())
            if(crash){
                // The host kills this process only after the durable checkpoint appears.
                Thread.sleep(120000)
                error("host_did_not_inject_process_death")
            }
            AudioInbox.stop();AudioInbox.debugHoldPromotion(0)
            check(stats.optLong("callback")==target.toLong() && stats.optLong("slot_published")==target.toLong()){"callback_not_durable: $stats"}
            waitFor(90000){store.items(cfg).size==target && store.pending(cfg).isEmpty()}
            return audit(ctx,store,cfg)
        }finally{AudioInbox.debugHoldPromotion(0);AudioTrace76.persist();FieldRuntime.stop()}
    }
    private fun audit(ctx:Context,store:FieldStore,cfg:JSONObject):String {
        val output=File(ctx.noBackupFilesDir,"audio76-readback-"+UUID.randomUUID()+".jsonl")
        check(output.createNewFile())
        var count=0;var pending=0
        FileOutputStream(output).use{stream->
            for(file in store.items(cfg)){
                val item=store.read(file);val body=item.getJSONObject("body");val receipt=store.receipt(file)
                val ok=receipt!=null && store.confirmed(cfg,file,body,item.getString("channel"))
                if(!ok)pending++
                val row=JSONObject().put("request",body.getString("request_id")).put("kind",body.getString("kind"))
                    .put("wire",FieldStore.wire(body.toString())).put("ok",ok)
                if(receipt!=null){row.put("id",receipt.optString("packet_id")).put("digest",receipt.optString("digest"))}
                stream.write((row.toString()+"\n").toByteArray());count++
            }
            stream.fd.sync()
        }
        return JSONObject().put("file",output.name).put("count",count).put("pending",pending).put("physical",false).toString()
    }
}
