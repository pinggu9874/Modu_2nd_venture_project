package safety.delivery

import android.content.Context
import android.system.Os
import org.json.JSONObject
import safety.sender.*
import safety.capture.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Synthetic files only. Large padding is sparse, not a physical-full-disk simulation. */
object CapacityChecks {
    private const val M=StorageCapacity.MIB
    private fun hash(f:File)=MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun size(f:File,bytes:Long){f.parentFile!!.mkdirs();RandomAccessFile(f,"rw").use{it.setLength(bytes)}}
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val base=File(context.noBackupFilesDir,"capacity-unit-${UUID.randomUUID()}").apply{mkdirs()}
        fun root()=File(base,UUID.randomUUID().toString()).apply{mkdirs()}
        fun denied(name:String,action:()->Unit)=verify(name,runCatching{action()}.isFailure)
        run {
            val d=root();val changing=File(d,"writer").apply{mkdirs()}
            val publishing=File(changing,"journal.new");val published=File(changing,"journal")
            size(published,3);size(publishing,4096)
            var renames=0
            val guard=StorageCapacity(d,File(d,"audit"),{1024*M},listChildren={ dir->
                val listed=dir.listFiles()
                if(dir==changing && renames==0){Os.rename(publishing.path,published.path);renames++}
                listed
            })
            val snap=guard.refresh()
            verify("atomic replacement counts the newly published body once",snap.complete && snap.bytes==4096L && snap.files==1 && renames==1)
            Os.symlink(published.path,File(changing,"suspect").path)
            verify("unresolved link still blocks an otherwise healthy inventory",!guard.refresh().complete)
        }
        run {
            val d=root();val a=File(d,"no_backup/delivery/queues/event-a/source-a/video");val b=File(d,"no_backup/delivery/queues/event-b/source-b/video")
            val files=mapOf(File(a,"queue.sqlite3") to 4096L,File(a,"queue.sqlite3-journal") to 513L,
                File(b,"queue.sqlite3") to 8192L,File(b,"queue.sqlite3-wal") to 514L,File(b,"queue.sqlite3-shm") to 515L,
                File(b,"sdk-journal/callbacks.bin") to 200L,File(b,"sdk-journal/callbacks.pending") to 201L,
                File(d,"no_backup/migration/saved.sqlite3") to 4097L,File(d,"cache/temp.tmp") to 202L,File(d,"files/unbound.bin") to 203L)
            files.forEach{(p,n)->size(p,n)};val before=files.keys.associateWith{hash(it)}
            val guard=StorageCapacity(d,File(d,"audit.json"),{1024*M})
            val s=guard.refresh()
            verify("scanner sums all scopes DB auxiliaries migration copies cache and temp bytes",s.complete && s.bytes==files.values.sum() && s.files==files.size)
            verify("inactive and active scope bytes both counted",s.scopes.size==2 && s.scopes["event-a/source-a/video"]==4609L && s.scopes["event-b/source-b/video"]==9622L)
            verify("temporary WAL and journal categories visible",s.categories["db_auxiliary"]==1542L && s.categories["temporary_or_backup"]==403L)
            verify("accounting leaves every existing file byte identical",before.all{hash(it.key)==it.value} && !File(d,"audit.json").exists())
            verify("new process requires explicit collection approval",!s.collectionAllowed && s.level=="NORMAL")
            verify("explicit user approval opens healthy admission",guard.resumeByUser().collectionAllowed)
            val reopened=StorageCapacity(d,File(d,"audit.json"),{1024*M})
            verify("reopen cannot automatically rearm even with healthy space",!reopened.refresh().collectionAllowed)
            verify("accounting still preserves all existing files after approval",before.all{hash(it.key)==it.value})
        }
        run {
            val d=root();val pad=File(d,"padding");size(pad,192*M-1)
            val g=StorageCapacity(d,File(d,"audit.json"),{1024*M})
            verify("192 MiB minus one byte is below warning",g.refresh().level=="NORMAL")
            size(pad,192*M);verify("exact 192 MiB warns without threshold block",g.refresh().level=="WARNING")
            verify("warning can explicitly allow collection",g.resumeByUser().collectionAllowed)
            size(pad,256*M);val blocked=g.refresh()
            verify("exact 256 MiB blocks new collection",blocked.level=="BLOCKED" && !blocked.collectionAllowed)
            var entered=false;denied("hard limit refuses new write before action"){g.newCollection{entered=true}}
            verify("hard limit executes no new write",!entered)
            verify("overlimit file is never shrunk or removed",pad.length()==256*M)
            denied("hard limit cannot be bypassed by explicit resume"){g.resumeByUser()}
            size(pad,1);verify("space recovery does not automatically resume",!g.refresh().collectionAllowed)
            verify("explicit resume after recovery succeeds",g.resumeByUser().collectionAllowed)
        }
        run {
            val d=root();var free=64*M;val g=StorageCapacity(d,File(d,"audit.json"),{free})
            verify("64 MiB free permits measurement",g.refresh().level=="NORMAL")
            g.resumeByUser();free=64*M-1
            verify("less than 64 MiB free blocks collection",g.refresh().level=="BLOCKED")
            denied("low disk space also refuses maintenance writes"){g.requireMaintenanceSpace()}
            free=100*M;verify("recovered free space remains paused",!g.refresh().collectionAllowed);g.resumeByUser()
            free=64*M+M/2;var entered=false
            denied("write reservation accounts for additional free space"){g.newCollection{entered=true}}
            verify("insufficient reserve executes no new write",!entered)
        }
        run {
            val d=root();val pad=File(d,"padding");size(pad,254*M+M/2)
            val g=StorageCapacity(d,File(d,"audit.json"),{1024*M});g.resumeByUser()
            var entered=false
            g.newCollection {
                verify("inflight reservation is included in snapshot",g.snapshot().reserved==M)
                denied("second overlapping reservation cannot overcommit global limit"){g.newCollection{entered=true}}
            }
            verify("reservation rejection leaves file and no leaked reservation",!entered && pad.length()==254*M+M/2 && g.snapshot().reserved==0L)
            size(pad,1);g.resumeByUser()
            denied("writer failure is surfaced"){g.newCollection{error("injected write failure")}}
            verify("failed writer releases reservation",g.snapshot().reserved==0L)
            verify("actual write failure requires explicit review before collection",!g.snapshot().collectionAllowed)
        }
        run {
            val d=root();val target=File(d,"retained").apply{writeText("unconfirmed")};val before=hash(target);val link=File(d,"link")
            Os.symlink(target.path,link.path)
            val g=StorageCapacity(d,File(d,"audit.json"),{1024*M})
            verify("symlink traversal is not silently excluded",!g.refresh().complete && !g.snapshot().collectionAllowed)
            verify("scan failure preserves link and target",FilesCompat.exists(link) && hash(target)==before)
            check(link.delete()) // only the synthetic link created immediately above
            verify("scan recovery remains explicitly paused",g.refresh().complete && !g.snapshot().collectionAllowed)
            val capped=StorageCapacity(d,File(d,"capped-audit.json"),{1024*M},maxEntries=1)
            verify("enumeration bound fails closed without partial total success",!capped.refresh().complete)
            val unknown=StorageCapacity(d,File(d,"unknown-audit.json"),{error("injected statfs failure")})
            verify("unknown device free space fails closed",!unknown.refresh().complete)
        }
        run {
            val d=root();val audit=File(d,"audit.json").apply{writeText("broken")};val before=hash(audit)
            val g=StorageCapacity(d,audit,{1024*M});verify("corrupt audit prevents admission",g.refresh().level=="BLOCKED")
            denied("corrupt audit cannot silently reset through user resume"){g.resumeByUser()}
            verify("corrupt audit bytes are preserved",hash(audit)==before)
        }
        // Remove only synthetic pressure padding, not queues, journals or user files.
        base.walkTopDown().filter{it.isFile && it.name=="padding"}.forEach{size(it,0)}
    }
    private object FilesCompat {fun exists(f:File)=java.nio.file.Files.exists(f.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)}
    fun pressurePrepare(context:Context,verify:(String,Boolean)->Unit){
        val runtime=AndroidDeliveryHub.current()!!;check(runtime.canCollect() && runtime.rowsForChecks().isEmpty())
        val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
        val d=AndroidQueueStore.directory(context.noBackupFilesDir,b)
        AndroidQueueStore(d,b).use{s->
            repeat(2){val e=ObservationEnvelope(UUID.randomUUID(),Modality.VIDEO,null,ObservationStatus.MISSING,null);s.enqueue(b,e.requestId,e.body(),SenderCore.digest(b,e.requestId,e.body()))}
            s.transaction{it[1]=it[1].copy(state=DeliveryState.BLOCKED,code="event_closed")}
        }
        val journal=File(d,"sdk-journal");CallbackJournal(journal).use{it.begin(UUID.randomUUID());it.cancel(UUID.randomUUID())}
        val queue=File(d,"queue.sqlite3");val raw=File(journal,"callbacks.bin");val pad=File(d,"migration-capacity-test.padding")
        val pointer=JSONObject().put("event",b.eventId.toString()).put("source",b.sourceId.toString()).put("queue_hash",hash(queue)).put("journal_hash",hash(raw))
        File(context.noBackupFilesDir,"capacity-pressure-pointer.json").writeText(pointer.toString())
        size(pad,256*M)
        verify("inactive scope migration copy triggers real global threshold",runtime.refreshStorage().level=="BLOCKED" && !runtime.canCollect())
        val e=CaptureRecord.mediaFixture(UUID.randomUUID(),MediaKind.VIDEO,true,null,CaptureClock.Unknown).toJson()
        verify("actual runtime rejects new observation at global limit",runCatching{runtime.capture(listOf(e))}.isFailure && runtime.rowsForChecks().isEmpty())
        verify("recorder cannot attach while storage blocked",runCatching{AndroidDeliveryHub.attach()}.isFailure)
        runtime.startSending();verify("existing sender can start while only collection is blocked",runtime.view().running);runtime.pause()
        verify("inactive pending blocked and journal bytes remain identical",hash(queue)==pointer.getString("queue_hash") && hash(raw)==pointer.getString("journal_hash"))
        verify("global accounting includes multiple real scopes",runtime.refreshStorage().scopes.size>=2)
        val another=AndroidDeliveryRuntime(context,b.copy(eventId=UUID.randomUUID()),LocalEndpoint("http://127.0.0.1:18030"))
        try{verify("new runtime for another event cannot reset global pressure",another.refreshStorage().level=="BLOCKED" && !another.canCollect())}finally{another.stop()}
    }
    fun pressureRecover(context:Context,verify:(String,Boolean)->Unit){
        val runtime=AndroidDeliveryHub.current()!!;val p=JSONObject(File(context.noBackupFilesDir,"capacity-pressure-pointer.json").readText())
        val b=SourceBinding(UUID.fromString(p.getString("event")),UUID.fromString(p.getString("source")),Modality.VIDEO)
        val d=AndroidQueueStore.directory(context.noBackupFilesDir,b);val pad=File(d,"migration-capacity-test.padding")
        verify("actual process restart cannot bypass global full storage",runtime.refreshStorage().level=="BLOCKED" && !runtime.canCollect())
        verify("process restart preserves inactive unconfirmed database and journal",hash(File(d,"queue.sqlite3"))==p.getString("queue_hash") && hash(File(d,"sdk-journal/callbacks.bin"))==p.getString("journal_hash"))
        check(pad.length()==256*M);size(pad,0) // this explicitly named synthetic pressure fixture only
        verify("relieving synthetic pressure cannot automatically resume collection",runtime.refreshStorage().level!="BLOCKED" && !runtime.canCollect())
        verify("pressure release preserves all unconfirmed bytes",hash(File(d,"queue.sqlite3"))==p.getString("queue_hash") && hash(File(d,"sdk-journal/callbacks.bin"))==p.getString("journal_hash"))
    }
}
