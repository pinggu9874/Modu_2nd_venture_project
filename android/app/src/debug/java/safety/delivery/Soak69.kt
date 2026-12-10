package safety.delivery

import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** One real-clock synthetic three-channel session through the production upload paths. */
internal object Soak69 {
    fun run(ctx:Context):String {
        check(!FieldRuntime.running)
        val spec=JSONObject(File(ctx.noBackupFilesDir,"v069-soak.json").readText())
        val virtual=Build.HARDWARE in setOf("ranchu","goldfish")
        val s21=Build.MODEL=="SM-G991N" && ctx.packageName.endsWith(".fieldtrial72") &&
            com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG &&
            spec.optBoolean("synthetic_s21_no_sensors")
        check(virtual || s21)
        val seconds=spec.getInt("seconds");require(seconds in setOf(60,640,3600))
        val cfg=spec.getJSONObject("field");check(cfg.getString("origin")=="http://127.0.0.1:18467" || virtual && spec.optBoolean("approved_demo74_https") && cfg.getString("origin")=="https://school.example.invalid")
        val store=FieldStore(ctx);store.importConfig(cfg)
        AndroidDeliveryHub.changeEndpoint(ctx,cfg.getString("origin"))
        AndroidDeliveryHub.importCredential(ctx,spec.getJSONObject("video").toString().toByteArray(),preservationConfirmed=true)
        val progress=File(ctx.noBackupFilesDir,"v069-soak-progress.json")
        val pcm=ByteArray(2048){(it%229).toByte()};val frame=ByteArray(2304){(it%247).toByte()}
        val failure=AtomicReference<Throwable?>(null)
        val t=SystemClock.elapsedRealtime()
        fun waitFor(max:Long,test:()->Boolean){
            val end=SystemClock.elapsedRealtime()+max
            while(!test()){check(SystemClock.elapsedRealtime()<end){"timed out waiting for receipts or admission"};Thread.sleep(150)}
        }
        fun sleepUntil(t0:Long){val ms=t0-SystemClock.elapsedRealtime();if(ms>0)Thread.sleep(ms)}
        FieldRuntime.start(ctx,true)
        var video:Thread?=null;var telemetry:Thread?=null
        val target=seconds*1000/64;val streamId=UUID.randomUUID()
        val skippedVideo=java.util.concurrent.atomic.AtomicInteger()
        val skippedAudio=java.util.concurrent.atomic.AtomicInteger()
        val skippedLocation=java.util.concurrent.atomic.AtomicInteger()
        val skippedStatus=java.util.concurrent.atomic.AtomicInteger()
        val gateFile=File(ctx.noBackupFilesDir,"v069-soak-gates.txt")
        val before=StorageCapacity.get(ctx).refresh().bytes
        try{
            waitFor(65000){FieldRuntime.audioEnabled() && AndroidDeliveryHub.canCollect()}
            val owner=checkNotNull(AndroidDeliveryHub.current());owner.startMedia()
            val first=SystemClock.elapsedRealtime()
            fun worker(block:()->Unit)=Thread{try{block()}catch(e:Throwable){failure.compareAndSet(null,e)}}.apply{start()}
            video=worker{
                repeat(seconds*24){i->
                    sleepUntil(first+i*1000L/24)
                    if(!owner.videoArmed()){
                        if(skippedVideo.getAndIncrement()%240==0)gateFile.appendText("video "+i+" "+owner.gateSummary().replace("\n"," / ")+"\n")
                        return@repeat
                    }
                    owner.mediaFrame(streamId,frame,i*1000000L/24,720,1280,i==0)
                }
                owner.mediaEnd()
            }
            telemetry=worker{
                repeat(seconds/5){i->
                    sleepUntil(first+i*5000L)
                    if(!FieldRuntime.allowed()){skippedLocation.incrementAndGet();if(i%2==0)skippedStatus.incrementAndGet();return@repeat}
                    FieldRuntime.location(0.0,0.0,3.0,System.currentTimeMillis())
                    if(i%2==0)FieldRuntime.health(80,"granted","connected")
                }
            }
            var maxScheduleLag=0L
            repeat(target){i->
                val expected=first+i*64L;sleepUntil(expected)
                failure.get()?.let{throw it}
                AudioTrace76.hit("fixture_offered")
                if(!FieldRuntime.audioEnabled()){
                    AudioTrace76.hit("fixture_policy_skip")
                    if(skippedAudio.getAndIncrement()%156==0)gateFile.appendText("audio "+i+" "+owner.gateSummary().replace("\n"," / ")+"\n")
                    return@repeat
                }
                maxScheduleLag=maxOf(maxScheduleLag,SystemClock.elapsedRealtime()-expected)
                FieldRuntime.pcm(ByteBuffer.wrap(pcm),i*64000L)
                if(i%940==0)progress.writeText(JSONObject().put("generated_audio",i+1).put("seconds",(SystemClock.elapsedRealtime()-first)/1000)
                    .put("managed_bytes",StorageCapacity.get(ctx).snapshot().bytes).put("schedule_lag_max_ms",maxScheduleLag).toString())
            }
            video.join();telemetry.join();failure.get()?.let{throw it}
            val expectedAnchors=if(spec.optBoolean("expect_video_clock_anchor"))1 else 0
            val expectedField=target+seconds/5+seconds/10+expectedAnchors-skippedAudio.get()-skippedLocation.get()-skippedStatus.get()
            val counters=JSONObject().put("target_audio",target).put("skipped_audio",skippedAudio.get()).put("skipped_video",skippedVideo.get())
                .put("skipped_location",skippedLocation.get()).put("skipped_status",skippedStatus.get())
            File(ctx.noBackupFilesDir,"v069-soak-window-end.json").writeText(counters.toString())
            // One bounded recovery window for all channels, measured from capture end.
            // The former separate 180s video deadline could stop while preserved backlog was draining.
            val recoveryDeadline=SystemClock.elapsedRealtime()+600000
            waitFor(600000){
                val count=store.ledger.readableDatabase.rawQuery("SELECT COUNT(*),COUNT(ack) FROM items WHERE path LIKE ?",arrayOf(store.base(cfg).path+"/%")).use{
                    it.moveToFirst();it.getInt(0) to it.getInt(1)
                }
                count.first==expectedField && count.first==count.second
            }
            // All video and field rows must also independently match the fixture's distinct server rows.
            val media=File(File(AndroidQueueStore.directory(ctx.noBackupFilesDir,owner.binding),"media-v055"),streamId.toString())
            waitFor(maxOf(1,recoveryDeadline-SystemClock.elapsedRealtime())){
                val packets=media.listFiles()?.filter{it.name.endsWith(".ssv")}?:emptyList()
                packets.isNotEmpty() && packets.any{it.length()==31L} && packets.all{File(it.path+".ack").length()==64L}
            }
            val after=StorageCapacity.get(ctx).refresh().bytes
            return counters.put("duration_s",seconds).put("field_acks",expectedField).put("expected_video_clock_anchors",expectedAnchors)
                .put("audio",target-skippedAudio.get()).put("video_frames",seconds*24-skippedVideo.get()).put("app_bytes_start",before)
                .put("app_bytes_end",after).put("schedule_lag_max_ms",maxScheduleLag).put("wall_ms",SystemClock.elapsedRealtime()-t).toString()
        }finally{
            video?.interrupt();telemetry?.interrupt();video?.join(5000);telemetry?.join(5000)
            AndroidDeliveryHub.mediaEnd();AudioTrace76.persist();FieldRuntime.stop()
        }
    }
}
