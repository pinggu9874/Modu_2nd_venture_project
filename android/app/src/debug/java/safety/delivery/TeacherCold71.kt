package safety.delivery
import android.content.Context
import android.content.Intent
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Foreground UI + real Keystore/files. No location provider, audio device, or camera is opened. */
internal object TeacherCold71 {
    fun run(ctx:Context,mode:String):String {
        check(ctx.packageName.endsWith(".fieldperf71") || ctx.packageName.endsWith(".fieldtrial72"))
        val input=JSONObject(File(ctx.noBackupFilesDir,"teacher71-fixture.json").readText())
        val cfg=input.getJSONObject("config")
        check(cfg.getString("origin")=="http://127.0.0.1:18582")
        val count=input.getInt("count");check(count in setOf(6400,10000,20000))
        val sid=cfg.getString("session_id")
        val store=FieldStore(ctx)
        val dir=store.base(cfg);val boot=UUID.nameUUIDFromBytes(sid.toByteArray()).toString()
        val audio=JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
            .put("pcm",Base64.encodeToString(ByteArray(2048){(it%251).toByte()},Base64.NO_WRAP)).put("origin","synthetic")
        if(mode=="teacher-seed"){
            store.importConfig(cfg)
            for(i in 0 until count){
                val rid=UUID.nameUUIDFromBytes("$sid-$i".toByteArray()).toString()
                val f=store.path(sid,"audio",rid)
                if(!f.exists()){
                    val body=JSONObject().put("request_id",rid).put("session_id",sid).put("boot_id",boot).put("sequence",i)
                        .put("monotonic_ms",i*64).put("observed_at",Instant.now().toString()).put("kind","audio")
                        .put("payload",JSONObject(audio.toString()).put("presentation_time_us",i*64000L))
                    store.write(f,JSONObject().put("body",body).put("channel","audio").put("digest",FieldStore.digest(body)))
                }
            }
            return JSONObject().put("prepared",count).put("sensor",false).toString()
        }
        require(mode=="teacher-cold")
        check(File(dir,"audio").listFiles()!!.count { it.name.endsWith(".enc") }==count)
        val began=SystemClock.elapsedRealtime();val wall=System.currentTimeMillis()
        val main=Handler(Looper.getMainLooper());val samples=java.util.Collections.synchronizedList(mutableListOf<Long>())
        val done=java.util.concurrent.atomic.AtomicBoolean(false)
        val observer=Thread{
            while(!done.get()){
                val start=SystemClock.elapsedRealtime();val latch=CountDownLatch(1)
                main.post{samples.add(SystemClock.elapsedRealtime()-start);latch.countDown()}
                if(!latch.await(5,TimeUnit.SECONDS))samples.add(5000)
                Thread.sleep(40)
            }
        }
        observer.start()
        try{
            main.post{ctx.startActivity(Intent(ctx,FieldActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}
            FieldRuntime.start(ctx,false)
            val limit=began+90000
            while(!FieldRuntime.allowed()&&SystemClock.elapsedRealtime()<limit)Thread.sleep(20)
            check(FieldRuntime.allowed()){FieldRuntime.status}
            val admitted=SystemClock.elapsedRealtime()-began
            val before=File(dir,"location").list()?.toSet() ?: emptySet()
            FieldRuntime.location(1.0,1.0,5.0,System.currentTimeMillis())
            FieldRuntime.health(77,"granted","connected")
            val new=(File(dir,"location").listFiles()?.filter{it.name.endsWith(".enc")&&it.name !in before}?:emptyList())
            check(new.size==2)
            while(SystemClock.elapsedRealtime()<limit && new.any{runCatching{store.receipt(it)==null}.getOrDefault(true)})Thread.sleep(30)
            check(new.all{f->val row=store.read(f);store.confirmed(cfg,f,row.getJSONObject("body"),row.getString("channel"))})
            val latency=SystemClock.elapsedRealtime()-began
            Thread.sleep(1200)
            val values=synchronized(samples){samples.toList().sorted()}
            check(values.isNotEmpty())
            val anr=ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName,0,32)
                .count{it.timestamp>=wall && it.reason==ApplicationExitInfo.REASON_ANR}
            return JSONObject().put("count",count).put("first_two_receipts_ms",latency).put("admitted_ms",admitted)
                .put("ui_probe_count",values.size).put("main_looper_p95_ms",values[(Math.ceil(values.size*.95).toInt()-1).coerceAtLeast(0)])
                .put("max_ui_probe_ms",values.last()).put("anr",anr).put("real_sensors",false).toString()
        }finally{done.set(true);FieldRuntime.stop();observer.join(6000)}
    }
}

