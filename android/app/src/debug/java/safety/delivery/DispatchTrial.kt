package safety.delivery

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/** Driven only from the dedicated emulator. Synthetic bytes and loopback fixture, no sensors. */
internal object DispatchTrial {
    fun realQueueBench(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish") && !FieldRuntime.running)
        val template=JSONObject(File(ctx.noBackupFilesDir,"bench-config.json").readText())
        check(template.getString("origin")=="http://127.0.0.1:18467")
        val store=FieldStore(ctx)
        val type=FieldRuntime::class.java
        val index=type.getDeclaredField("queue").apply{isAccessible=true}
        val load=type.getDeclaredMethod("loadIndex",FieldStore::class.java,JSONObject::class.java).apply{isAccessible=true}
        val send=type.getDeclaredMethod("sendAudio",FieldStore::class.java,JSONObject::class.java,List::class.java).apply{isAccessible=true}
        val configurations=mutableMapOf<Int,JSONObject>();val queues=mutableMapOf<Int,DispatchQueue>()
        val report=JSONObject();val tick=File(ctx.noBackupFilesDir,"bench-phase.txt")
        val pcm=android.util.Base64.encodeToString(ByteArray(2048){(it%253).toByte()},2)
        val base=Instant.now();val boot=UUID.randomUUID().toString()
        for(n in listOf(1000,10000)){
            val cfg=JSONObject(template.toString()).put("session_id",UUID.randomUUID().toString())
            configurations[n]=cfg;store.importConfig(cfg)
            for(i in 0 until n){
                val b=JSONObject().put("request_id",UUID.randomUUID().toString()).put("session_id",cfg.getString("session_id"))
                    .put("boot_id",boot).put("sequence",i).put("monotonic_ms",i).put("observed_at",base.plusMillis(i.toLong()).toString())
                    .put("kind","audio").put("payload",JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
                        .put("pcm",pcm).put("presentation_time_us",i).put("origin","glasses_dat"))
                store.publishAudio(cfg.getString("session_id"),b)
                if(i%250==0)tick.writeText("seed "+n+" "+i)
            }
            tick.writeText("index "+n);val at=System.nanoTime();load.invoke(FieldRuntime,store,cfg)
            report.put("cold_index_ms_"+n,(System.nanoTime()-at)/1e6)
            queues[n]=index.get(FieldRuntime) as DispatchQueue
        }
        val elapsed=mutableMapOf(1000 to mutableListOf<Double>(),10000 to mutableListOf<Double>())
        val pre=mutableMapOf(1000 to mutableListOf<Double>(),10000 to mutableListOf<Double>())
        for(i in 0 until 36){
            for(n in (if(i%2==0)listOf(1000,10000) else listOf(10000,1000))){
                val q=queues[n]!!;val cfg=configurations[n]!!;index.set(FieldRuntime,q)
                val before=q.size;val begin=System.nanoTime()
                val files=q.audio(System.currentTimeMillis(),16);check(files.size==16)
                send.invoke(FieldRuntime,store,cfg,files)
                val end=System.nanoTime();check(q.size==before-16 && FieldRuntime.benchHttpNs in begin..end)
                if(i>=4){pre[n]!!.add((FieldRuntime.benchHttpNs-begin)/1e6);elapsed[n]!!.add((end-begin)/1e6)}
            }
            tick.writeText("measure "+i)
        }
        for(n in listOf(1000,10000)){
            val v=pre[n]!!.sorted();val full=elapsed[n]!!
            report.put("size_"+n,JSONObject().put("batches",v.size).put("pieces",v.size*16)
                .put("prep_p50_ms",v[v.size/2]).put("prep_p95_ms",v[kotlin.math.ceil(v.size*.95).toInt()-1])
                .put("prep_max_ms",v.last()).put("prep_le_50ms",v.count{it<=50})
                .put("acknowledged_pieces_s",v.size*16*1000.0/full.sum()))
        }
        File(ctx.noBackupFilesDir,"bench-result.json").writeText(report.toString());return "queue benchmark finished"
    }

    fun longOffline(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val cfg=JSONObject(File(ctx.noBackupFilesDir,"long-config.json").readText())
        check(cfg.getString("origin")=="http://127.0.0.1:18468")
        val store=FieldStore(ctx);store.importConfig(cfg);FieldRuntime.start(ctx,false)
        val signal=File(ctx.noBackupFilesDir,"long-signal.txt")
        try{
            var end=android.os.SystemClock.elapsedRealtime()+45000
            while(!FieldRuntime.allowed() && android.os.SystemClock.elapsedRealtime()<end)Thread.sleep(100)
            check(FieldRuntime.allowed()){FieldRuntime.status}
            signal.writeText("armed")
            end=android.os.SystemClock.elapsedRealtime()+25000
            while(!FieldRuntime.offline("location") && android.os.SystemClock.elapsedRealtime()<end)Thread.sleep(100)
            check(FieldRuntime.offline("location"));val since=android.os.SystemClock.elapsedRealtime()
            var loc=0;var status=0
            while(android.os.SystemClock.elapsedRealtime()-since<602000){
                val l=FieldRuntime.offline("location");val h=FieldRuntime.offline("status")
                check(!FieldRuntime.offline("audio") && !FieldRuntime.offline("video"))
                if(l){FieldRuntime.location(0.0,0.0,4.0,System.currentTimeMillis());loc++}
                if(h){FieldRuntime.health(79,"granted","disconnected");status++}
                Thread.sleep(5000)
            }
            check(!FieldRuntime.offline("location") && !FieldRuntime.offline("status"))
            val dir=File(store.root,"offline/"+cfg.getString("session_id"))
            val originals=dir.listFiles().orEmpty().filter{it.name.endsWith(".enc") && !it.name.endsWith(".result.enc")}
            val data=originals.map{store.read(it).getJSONObject("body")}
            val counts=data.groupingBy{it.getString("channel")}.eachCount()
            check(counts["location"] in 110..121 && counts["status"] in 8..13)
            check(data.all{it.getLong("offset_ms")<if(it.getString("channel")=="status")60000 else 600000})
            signal.writeText("expired")
            end=android.os.SystemClock.elapsedRealtime()+65000
            while(originals.any{!File(it.path+".result.enc").exists()} && android.os.SystemClock.elapsedRealtime()<end){
                runCatching{FieldRuntime.drainOffline(ctx)};Thread.sleep(200)
            }
            check(originals.all{it.exists() && store.read(File(it.path+".result.enc")).getString("disposition")=="quarantined"})
            return "seconds="+((android.os.SystemClock.elapsedRealtime()-since)/1000)+" location="+counts["location"]+" status="+counts["status"]+" originals="+originals.size+" quarantine="+originals.size
        }finally{FieldRuntime.stop()}
    }

    fun capacityProfiles(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        for(m in PhoneProfile.sizes){
            val root=File(ctx.cacheDir,"profile-test-"+UUID.randomUUID());check(root.mkdir())
            val audit=File(root,"audit.json");val sample=File(root,"synthetic.sparse")
            var available=PhoneProfile.required(m)-1
            val cap=StorageCapacity(root,audit,{available})
            check(runCatching{cap.activateProfile(m)}.isFailure)
            available++;cap.activateProfile(m);check(cap.profileMiB==m && cap.snapshot().collectionAllowed)
            java.io.RandomAccessFile(sample,"rw").use{file->
                file.setLength(PhoneProfile.warning(m)-cap.refresh().bytes)
                check(cap.refresh().level=="WARNING")
                file.setLength(file.length()+PhoneProfile.limit(m)-cap.refresh().bytes)
                check(!cap.refresh().collectionAllowed)
                val before=file.length()
                check(runCatching{cap.newCollection(1L){error("should never enter")}}.isFailure)
                cap.requireMaintenanceSpace(4096)
                check(file.length()==before)
            }
            check(sample.delete());check(audit.delete());check(root.delete())
        }
        return "4 profiles actual capacity controller exact headroom warning block maintenance_original_retained"
    }
    fun activeLarge(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val cfg=checkNotNull(FieldStore(ctx).config());check(cfg.getString("origin")=="http://127.0.0.1:18467")
        val cap=StorageCapacity.get(ctx);val before=cap.availableForStart()
        FieldRuntime.start(ctx,false)
        try{
            val end=System.currentTimeMillis()+15000
            while(!FieldRuntime.allowed() && !FieldRuntime.profileLabel().contains("시작 차단") && System.currentTimeMillis()<end)Thread.sleep(100)
            if(before<PhoneProfile.required(3072)){check(!FieldRuntime.allowed());return "3072MiB blocked by real available bytes="+before}
            check(FieldRuntime.allowed() && cap.profileMiB==3072){FieldRuntime.profileLabel()}
            return "3072MiB actual server preflight armed free_bytes="+before
        }finally{FieldRuntime.stop()}
    }

    fun corruption(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val s=FieldStore(ctx);val c=checkNotNull(s.config());check(c.getString("origin")=="http://127.0.0.1:18467")
        val f=s.items(c).first{it.exists() && s.receipt(it)!=null}
        check(StorageCapacity.get(ctx).resumeByUser().collectionAllowed)
        val enc=checkNotNull(s.ledger.ack(f));enc[enc.lastIndex]=(enc.last().toInt() xor 1).toByte()
        s.ledger.receipt(f,enc,true)
        val b=s.read(f).getJSONObject("body");val fresh=JSONObject(b.toString()).put("request_id",UUID.randomUUID().toString()).put("boot_id",UUID.randomUUID().toString())
        val ch=s.read(f).getString("channel");s.enqueue(c,ch,fresh)
        val newFile=s.locate(c,fresh.getString("request_id"))
        FieldRuntime.start(ctx,false)
        try{val end=System.currentTimeMillis()+15000
            while(s.receipt(newFile)==null && System.currentTimeMillis()<end)Thread.sleep(50)
            check(s.receipt(newFile)!=null && runCatching{s.receipt(f)}.isFailure)
        }finally{FieldRuntime.stop()}
        FieldRuntime.recoverReceipt(ctx,b.getString("request_id"))
        check(s.confirmed(c,f,b,ch));return "one_corrupt_isolated healthy_sent exact_repaired"
    }
    fun segments(ctx:Context):String{
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val store=FieldStore(ctx);val cfg=checkNotNull(store.config())
        check(cfg.getString("origin")=="http://127.0.0.1:18467")
        val sid=cfg.getString("session_id");val src=cfg.getJSONObject("channels").getJSONObject("audio").getString("source_id")
        val id=UUID.randomUUID();val dir=File(store.root,"audio-inbox-v063/$sid/$src/$id");check(dir.mkdirs())
        val key=ByteArray(32){(it+11).toByte()}
        val scope=listOf(cfg.getString("origin"),cfg.getString("event_id"),sid,src).joinToString("|")
        store.write(File(dir,"key.enc"),JSONObject().put("scope",scope).put("key",android.util.Base64.encodeToString(key,2)))
        val file=File(dir,"slots")
        java.io.RandomAccessFile(file,"rw").use{rf->
            rf.setLength(2092L*128);val segment=AudioSegment(id,javax.crypto.spec.SecretKeySpec(key,"AES"),rf.channel.map(java.nio.channels.FileChannel.MapMode.READ_WRITE,0,rf.length()))
            for(i in 0..1)segment.append(java.nio.ByteBuffer.wrap(ByteArray(2048)),2048,i.toLong())
            segment.flush()
            for(i in 0..1){
                val b=segment.packet(i,sid);val intent=store.tomb(sid,b.getString("request_id"));val approval=UUID.randomUUID().toString()
                store.write(intent,JSONObject().put("local_digest",FieldStore.digest(b)).put("approval",approval))
                store.write(File(intent.path+".done.enc"),JSONObject().put("approval",approval))
                if(i==0){check(AudioInbox.cleanupSegments(ctx)==0 && file.exists())}
            }
        }
        check(AudioInbox.cleanupSegments(ctx)==1 && !file.exists())
        check(AudioInbox.cleanupSegments(ctx)==0)
        return "partial_segment_retained approved_segment_removed audit_replay_ok"
    }

    fun offlineChecks(ctx:Context):String{
        val store=FieldStore(ctx);val cfg=checkNotNull(store.config())
        check(cfg.getString("origin")=="http://127.0.0.1:18467" && Build.HARDWARE in setOf("ranchu","goldfish"))
        FieldRuntime.start(ctx,false)
        try{
            val wait=android.os.SystemClock.elapsedRealtime()+12000;while(!FieldRuntime.allowed() && android.os.SystemClock.elapsedRealtime()<wait)Thread.sleep(50);check(FieldRuntime.allowed()){FieldRuntime.profileLabel()}
            val start=android.os.SystemClock.elapsedRealtime();val g=OfflineCapture.generation
            val make= {ms:Int->JSONObject().put("src",cfg.getJSONObject("channels").getJSONObject("location").getString("source_id")).put("ms",ms)}
            val grant=JSONObject().put("event",cfg.getString("event_id")).put("session",cfg.getString("session_id"))
                .put("loc",cfg.getJSONObject("channels").getJSONObject("location").getString("source_id")).put("ticket","synthetic-emulator-ticket")
                .put("channels",JSONObject().put("location",make(1500)).put("status",make(600000)))
            // This emulator fixture exercises the real collection boundary; only the clock policy is shortened.
            OfflineCapture.feed(ctx,cfg,JSONObject().put("collect_allowed",true).put("offline_grant",grant).put("session_id",cfg.getString("session_id")),start,g)
            OfflineCapture.disconnect()
            check(OfflineCapture.allowed("location") && OfflineCapture.allowed("status") && !OfflineCapture.allowed("audio") && !OfflineCapture.allowed("video"))
            check(OfflineCapture.label().contains("오프라인"))
            FieldRuntime.location(0.0,0.0,2.0,System.currentTimeMillis())
            val dir=File(store.root,"offline/"+cfg.getString("session_id"))
            fun count()=dir.listFiles().orEmpty().count{it.name.endsWith(".enc") && !it.name.endsWith(".result.enc")}
            check(count()==1)
            Thread.sleep(1600);check(!OfflineCapture.allowed("location") && OfflineCapture.allowed("status"))
            FieldRuntime.location(0.0,0.0,1.0,System.currentTimeMillis());check(count()==1)
            FieldRuntime.health(70,"granted","unknown");check(count()==2)
            FieldRuntime.stop();check(!OfflineCapture.allowed("status"));FieldRuntime.health(1,"granted","unknown");check(count()==2)
            return "default_media_stopped independent_expiry manual_stop originals=2"
        }finally{FieldRuntime.stop()}
    }
    fun fastIndex():String{
        fun trial(n:Int):List<Long>{
            val q=DispatchQueue()
            for(i in 0 until n){
                val kind=when(i%60){0->"location";1->"status";else->"audio"}
                q.add(DispatchQueue.Entry(File("f"+i),kind,Instant.ofEpochMilli(i.toLong()),0,false))
            }
            val ns=mutableListOf<Long>()
            repeat(1000){i->val before=System.nanoTime();check(q.telemetry(1).size==16 && q.audio(1,16).size==16);if(i>=300)ns.add(System.nanoTime()-before)}
            return ns.sorted()
        }
        trial(10000);val small=trial(1000);val big=trial(10000)
        return "1000_p50_ns="+small[350]+" 10000_p50_ns="+big[350]+" 10000_p95_ns="+big[665]
    }

    fun verifyCleanup(ctx:Context,mode:String):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val store=FieldStore(ctx);val cfg=checkNotNull(store.config())
        check(cfg.getString("origin")=="http://127.0.0.1:18467")
        val file=store.items(cfg).first{it.exists() && store.receipt(it)!=null}
        val id=file.name.removeSuffix(".enc")
        val before=FieldStore.wire(store.read(file).toString())
        val approval="00000000-0000-4000-8000-000000000068"
        if(mode=="deny"){
            check(runCatching{FieldRuntime.cleanup(ctx,id,approval)}.isFailure)
            check(before==FieldStore.wire(store.read(file).toString()));return "denied_preserved"
        }
        val result=FieldRuntime.cleanup(ctx,id,approval)
        check(!file.exists() && store.receipt(file)!=null)
        check(store.read(File(store.tomb(cfg.getString("session_id"),id).path+".done.enc")).getString("approval")==approval)
        FieldRuntime.cleanup(ctx,id,approval)
        return "approved_only_one_removed"
    }

    fun run(ctx:Context,mode:String):String {
        if(mode=="p0-ui79")return UiChecks79.run(ctx)
        if(mode=="p0-backlog82")return UiChecks79.run(ctx,true)
        if(mode=="notice-https77")return NativeNoticeHttps77.run(ctx)
        if(mode=="notice-ui77")return NativeNoticeChecks77.run(ctx)
        if(mode=="ui77")return UiNoticeProbe77Checks.run(ctx)
        if(mode=="output76")return AudioOutput76Checks.run(ctx)
        if(mode=="capacity-review71"){
            check(Build.HARDWARE in setOf("ranchu","goldfish") && !FieldRuntime.running)
            var count=0
            CapacityChecks.run(ctx){name,ok->check(ok){name};count++}
            return "capacity checks passed "+count
        }
        if(mode=="recover-soak71"){
            check(Build.HARDWARE in setOf("ranchu","goldfish") && !FieldRuntime.running)
            val input=JSONObject(File(ctx.noBackupFilesDir,"review71-soak-recovery.json").readText())
            val store=FieldStore(ctx);val cfg=checkNotNull(store.config())
            require(cfg.getString("session_id")==input.getString("session") && cfg.getString("origin")=="http://127.0.0.1:18467")
            val expected=input.getInt("expected");require(expected in 1..100000)
            AudioInbox.recover(ctx)
            val end=android.os.SystemClock.elapsedRealtime()+900000
            while(android.os.SystemClock.elapsedRealtime()<end){
                FieldRuntime.drainAudio(ctx,64)
                val rows=store.ledger.readableDatabase.rawQuery(
                    "SELECT COUNT(*), COUNT(ack) FROM items WHERE path LIKE ?",arrayOf(store.base(cfg).path+"/%")).use{
                    it.moveToFirst();it.getInt(0) to it.getInt(1)
                }
                if(rows.first==expected && rows.second==expected)return "recovered "+expected
                Thread.sleep(250)
            }
            error("unconfirmed_soak_originals")
        }
        if(mode=="large")return activeLarge(ctx)
        if(mode=="caps")return capacityProfiles(ctx)
        if(mode=="profiles"){
            for(m in PhoneProfile.sizes){
                val required=PhoneProfile.required(m);val cap=PhoneProfile.limit(m);val warn=PhoneProfile.warning(m)
                check(!PhoneProfile.canStart(m,required-1) && PhoneProfile.canStart(m,required))
                check(PhoneProfile.level(m,warn-1)=="NORMAL" && PhoneProfile.level(m,warn)=="WARNING")
                check(PhoneProfile.level(m,cap-1)=="WARNING" && PhoneProfile.level(m,cap)=="BLOCKED")
                check(PhoneProfile.minutesLeft(cap,cap,0.0)==0L && PhoneProfile.minutesLeft(cap,0,0.0)==null)
                check(PhoneProfile.minutesLeft(cap,cap-60000,1000.0)==1L)
            }
            return "4 profiles headroom_at_minus_one warning80 hard100 eta"
        }
        if(mode in setOf("cold69","stream69")){
            check(Build.HARDWARE in setOf("ranchu","goldfish") && !FieldRuntime.running)
            val c=JSONObject(File(ctx.noBackupFilesDir,"v067-emulator.json").readText())
            check(c.getString("origin")=="http://127.0.0.1:18467")
            FieldStore(ctx).importConfig(c)
            RepairChecks.reconnect()
            return if(mode=="cold69")RepairChecks.cold(ctx,c) else RepairChecks.stream(ctx,c)
        }
        if(mode.startsWith("teacher-"))return TeacherCold71.run(ctx,mode)
        if(mode.startsWith("damage-"))return StudentDamage71.run(ctx,mode)
        if(mode.startsWith("index-"))return ReviewStudentIndex.run(ctx,mode)
        if(mode=="review71-recover")return Review71.recover(ctx)
        if(mode=="review71")return Review71.run(ctx)
        if(mode=="student70")return StudentChecks.run(ctx)
        if(mode=="soak69")return Soak69.run(ctx)
        if(mode.startsWith("audio76-"))return AudioLoss76.run(ctx,mode)
        if(mode=="benchfull")return realQueueBench(ctx)
        if(mode=="long")return longOffline(ctx)
        if(mode=="corrupt")return corruption(ctx)
        if(mode=="segments")return segments(ctx)
        if(mode=="offline")return offlineChecks(ctx)
        if(mode=="index")return fastIndex()
        if(mode in setOf("deny","permit"))return verifyCleanup(ctx,mode)
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val cfg=JSONObject(File(ctx.noBackupFilesDir,"v067-emulator.json").readText())
        check(cfg.getString("origin")=="http://127.0.0.1:18467")
        val store=FieldStore(ctx)
        if(mode in setOf("seed","mismatch","fallback")){
            store.importConfig(cfg)
            check(StorageCapacity.get(ctx).resumeByUser().collectionAllowed)
            val sid=cfg.getString("session_id")
            val boot=UUID.randomUUID().toString()
            val base=Instant.now().minusSeconds(10)
            fun body(kind:String,i:Int,payload:JSONObject)=JSONObject().put("session_id",sid)
                .put("request_id",UUID.randomUUID().toString()).put("boot_id",boot).put("sequence",i)
                .put("monotonic_ms",i).put("observed_at",base.plusMillis(i.toLong()).toString())
                .put("kind",kind).put("payload",payload)
            val count=if(mode=="seed")38 else 5
            for(i in 0 until count){
                val payload=JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
                    .put("pcm",android.util.Base64.encodeToString(ByteArray(2048),android.util.Base64.NO_WRAP)).put("presentation_time_us",i).put("origin","glasses_dat")
                store.publishAudio(sid,body("audio",i,payload))
            }
            if(mode=="seed"){
                for(i in listOf(52,50,51)){store.enqueue(cfg,"location",body("location",i,JSONObject().put("lat",0).put("lon",0).put("accuracy_m",1)))}
                for(i in listOf(62,60,61)){store.enqueue(cfg,"location",body("status",i,JSONObject().put("battery_percent",70).put("connection","connected").put("permission","granted")))}
            }
        }else check(mode=="recover")
        val start=store.items(cfg)
        val before=start.associateWith{it.readBytes().contentHashCode()}
        FieldRuntime.start(ctx,false)
        try{
            val deadline=System.currentTimeMillis()+90000
            fun complete()=if(mode=="mismatch")start.all{f->
                val r=File(f.path+".retry.enc")
                runCatching{store.retry(f)?.getBoolean("blocked")==true}.getOrDefault(false)
            }else start.all{store.receipt(it)!=null}
            while(!complete()&&System.currentTimeMillis()<deadline)Thread.sleep(100)
            check(complete()){FieldRuntime.status}
            check(start.all{before[it]==it.readBytes().contentHashCode()})
            val pending=store.pending(cfg)
            if(mode=="mismatch")check(pending.size==5) else check(pending.isEmpty())
            return "bodies="+start.size+", exact="+(start.size-pending.size)+", pending="+pending.size
        }finally{FieldRuntime.stop()}
    }
}
