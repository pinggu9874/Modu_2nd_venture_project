package safety.delivery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import safety.sender.*
import safety.capture.*
import java.io.File
import java.util.UUID
import java.security.MessageDigest

/** Runs on Android's real SQLite and filesystem; only the retention clock and fault boundaries are injected. */
object RetentionChecks {
    private class Clock {
        var wall=1_800_000_000_000L;var elapsed=1000L;var boot="test-boot-a"
        fun stamp()=RetentionStamp(wall,elapsed,boot)
        fun step(ms:Long){elapsed+=ms;wall+=ms}
    }
    private fun binding()=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
    private fun envelope(id:UUID=UUID.randomUUID())=ObservationEnvelope(id,Modality.VIDEO,null,ObservationStatus.MISSING,null)
    private fun enqueue(s:AndroidQueueStore,e:ObservationEnvelope):Long=s.enqueue(s.binding,e.requestId,e.body(),SenderCore.digest(s.binding,e.requestId,e.body()))
    private fun ack(s:AndroidQueueStore,id:UUID){s.transaction{rows->val i=rows.indexOfFirst{it.requestId==id};rows[i]=rows[i].copy(state=DeliveryState.DELIVERED,attempts=1,code="acknowledged",receiptId=UUID.randomUUID())}}
    private fun blocked(s:AndroidQueueStore,id:UUID){s.transaction{rows->val i=rows.indexOfFirst{it.requestId==id};rows[i]=rows[i].copy(state=DeliveryState.BLOCKED,code="event_closed")}}
    private fun rows(s:AndroidQueueStore)=s.transaction{it.toList()}
    private fun legacy(dir:File,b:SourceBinding):List<QueueEntry>{
        dir.mkdirs();val db=SQLiteDatabase.openOrCreateDatabase(File(dir,"queue.sqlite3"),null)
        val entries=(1..3).map{i->val e=envelope();QueueEntry(i.toLong(),b,e.requestId,e.body(),SenderCore.digest(b,e.requestId,e.body()),
            if(i==1)DeliveryState.PENDING else if(i==2)DeliveryState.BLOCKED else DeliveryState.DELIVERED,
            if(i==3)1 else 0,0,null,if(i==2)"event_closed" else if(i==3)"acknowledged" else "queued",if(i==3)UUID.randomUUID() else null)}
        try{
            db.execSQL("CREATE TABLE scope (id INTEGER PRIMARY KEY CHECK(id=1), binding TEXT NOT NULL)")
            db.execSQL("CREATE TABLE rows (seq INTEGER PRIMARY KEY, request_id TEXT NOT NULL UNIQUE, value TEXT NOT NULL)")
            db.execSQL("INSERT INTO scope VALUES(1,?)",arrayOf(AndroidQueueStore.key(b)))
            entries.forEach{r->val j=JSONObject().put("seq",r.seq).put("request",r.requestId.toString()).put("body",r.body).put("digest",r.digest)
                .put("state",r.state.name).put("attempts",r.attempts).put("next",r.nextAttemptMs).put("last",JSONObject.NULL).put("code",r.code)
                .put("receipt",r.receiptId?.toString() ?: JSONObject.NULL)
                db.execSQL("INSERT INTO rows VALUES(?,?,?)",arrayOf(r.seq,r.requestId.toString(),j.toString()))}
            db.version=1
        }finally{db.close()};return entries
    }
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val base=File(context.noBackupFilesDir,"retention-check-${UUID.randomUUID()}").apply{mkdirs()}
        fun dir()=File(base,UUID.randomUUID().toString())
        fun reject(name:String,action:()->Unit)=verify(name,runCatching{action()}.isFailure)
        run {
            val b=binding();val c=Clock();val d=dir();val e=envelope();val sibling=envelope();var s=AndroidQueueStore(d,b,c::stamp)
            val seq=enqueue(s,e);enqueue(s,sibling);val before=rows(s).last()
            // Isolate the retention invariant after a trusted reconciliation commit; HTTP authority is tested separately.
            s.transaction{r->r[0]=r[0].copy(state=DeliveryState.DELIVERED,code="teacher_reconciled",receiptId=UUID.randomUUID())}
            verify("teacher confirmation preserves zero sending attempts",rows(s).first().attempts==0)
            s.checkpointAges();c.step(RetentionClock.DAY_MS-1)
            verify("teacher confirmed zero-attempt body waits full 24 hours",s.archiveDelivered().count==0)
            c.step(1);verify("teacher confirmed zero-attempt body compacts safely",s.archiveDelivered().count==1)
            verify("teacher compaction preserves unconfirmed sibling",rows(s)==listOf(before))
            s.close();s=AndroidQueueStore(d,b,c::stamp)
            verify("zero-attempt teacher receipt survives reopen",s.usage().compacted==1 && s.confirmed(e.requestId,SenderCore.digest(b,e.requestId,e.body())))
            verify("zero-attempt teacher receipt prevents identity resurrection",enqueue(s,e)==seq && rows(s)==listOf(before));s.close()
        }
        run {
            val b=binding();val c=Clock();val d=dir();val e=envelope()
            AndroidQueueStore(d,b,c::stamp).use{s->enqueue(s,e);blocked(s,e.requestId)}
            // Downgrade only this newly created empty-reconciliation fixture to the exact v2 table set.
            SQLiteDatabase.openDatabase(File(d,"queue.sqlite3").path,null,SQLiteDatabase.OPEN_READWRITE).use{db->
                db.execSQL("DROP TABLE reconciliation_pending");db.execSQL("DROP TABLE reconciliation_audit");db.version=2
            }
            reject("v2 reconciliation migration fault is surfaced"){AndroidQueueStore(d,b,c::stamp,checkpoint={if(it=="reconcile_migration_before_version")error("inject")})}
            SQLiteDatabase.openDatabase(File(d,"queue.sqlite3").path,null,SQLiteDatabase.OPEN_READONLY).use{db->
                verify("reconciliation migration failure preserves v2 version",db.version==2)
                db.rawQuery("SELECT count(*) FROM sqlite_master WHERE name IN ('reconciliation_pending','reconciliation_audit')",null).use{it.moveToFirst();verify("reconciliation migration rolls back both new tables",it.getInt(0)==0)}
            }
            AndroidQueueStore(d,b,c::stamp).use{s->
                verify("v2 to v3 migration preserves original blocked body",rows(s).single().let{it.requestId==e.requestId && it.body==e.body() && it.state==DeliveryState.BLOCKED && it.attempts==0})
                verify("v2 to v3 starts with no inferred teacher confirmation",s.reconciliationSummary().getInt("audits")==0 && !s.reconciliationSummary().getBoolean("pending"))
            }
        }
        run {
            val b=binding();val c=Clock();val d=dir();val e=envelope();val pending=envelope();val blockedInput=envelope()
            var s=AndroidQueueStore(d,b,c::stamp)
            val seq=enqueue(s,e);enqueue(s,pending);enqueue(s,blockedInput);blocked(s,blockedInput.requestId)
            val unconfirmed=rows(s).filter{it.requestId!=e.requestId}
            verify("unconfirmed journal records cannot be pruned",!s.confirmed(e.requestId,SenderCore.digest(b,e.requestId,e.body())))
            ack(s,e.requestId)
            verify("committed receipt permits journal pruning",s.confirmed(e.requestId,SenderCore.digest(b,e.requestId,e.body())))
            verify("wrong body cannot prove journal receipt",!s.confirmed(e.requestId,"0".repeat(64)))
            c.step(RetentionClock.DAY_MS*2)
            verify("unknown ACK anchor cannot retrospectively age",s.archiveDelivered().count==0)
            c.wall+=RetentionClock.DAY_MS*365
            verify("wall clock jump cannot earn retention age",s.archiveDelivered().count==0)
            c.step(RetentionClock.DAY_MS-1)
            verify("24 hours minus one millisecond retained",s.archiveDelivered().count==0)
            c.step(1);s.checkpointAges()
            verify("dry run reports eligible without deleting",s.archiveDelivered(true).count==1 && rows(s).size==3)
            s.hold(e.requestId,true)
            verify("preservation hold blocks journal and body cleanup",!s.confirmed(e.requestId,SenderCore.digest(b,e.requestId,e.body())) && s.archiveDelivered().count==0)
            s.hold(e.requestId,false)
            val result=s.archiveDelivered()
            verify("exactly 24 verified hours compacts acknowledged body",result.count==1 && result.bodyBytes==e.body().toByteArray().size.toLong())
            verify("pending and event_closed rows remain byte exact",rows(s)==unconfirmed)
            verify("receipt preserves delivered total",s.usage().compacted==1 && s.usage().deliveredLive==0)
            verify("repeat cleanup is idempotent",s.archiveDelivered().count==0)
            verify("archived identity returns original seq without live row",enqueue(s,e)==seq && rows(s).size==2)
            reject("archived identity conflict rejected"){enqueue(s,e.copy(status=ObservationStatus.ERROR,error=InputError.DISCONNECTED))}
            val new=envelope();verify("sequence does not reuse compacted ID",enqueue(s,new)==4L)
            s.close();s=AndroidQueueStore(d,b,c::stamp)
            verify("receipt survives database reopen",enqueue(s,e)==seq && s.usage().compacted==1 && rows(s).size==3)
            reject("generic transaction cannot delete unconfirmed"){s.transaction{it.removeAt(0)}}
            verify("rejected generic deletion preserves pending and blocked",rows(s).take(2)==unconfirmed)
            reject("generic transaction cannot resurrect archive"){s.transaction{it.add(QueueEntry(5,b,e.requestId,e.body(),SenderCore.digest(b,e.requestId,e.body())))}}
            s.close()
        }
        run {
            val c=Clock();val b=binding();val e=envelope();val d=dir();var s=AndroidQueueStore(d,b,c::stamp)
            enqueue(s,e);ack(s,e.requestId);s.checkpointAges();c.step(RetentionClock.DAY_MS/2);s.checkpointAges();s.close()
            c.boot="test-boot-b";c.elapsed=10;c.wall+=RetentionClock.DAY_MS*7;s=AndroidQueueStore(d,b,c::stamp)
            verify("unknown reboot gap earns zero age",s.archiveDelivered().count==0)
            c.step(RetentionClock.DAY_MS/2-1);verify("known time accumulates conservatively across boots",s.archiveDelivered().count==0)
            c.step(1);verify("two verified half days compact after reboot",s.archiveDelivered().count==1);s.close()
        }
        run {
            val c=Clock();val b=binding();val e=envelope();val s=AndroidQueueStore(dir(),b,c::stamp)
            enqueue(s,e);ack(s,e.requestId);s.checkpointAges();c.step(5000);s.checkpointAges();c.elapsed-=4000;s.checkpointAges()
            c.step(RetentionClock.DAY_MS-5000);verify("elapsed rollback does not double-count time",s.archiveDelivered().count==0)
            c.step(4000);verify("elapsed high-water resumes conservative aging",s.archiveDelivered().count==1);s.close()
        }
        for(point in listOf("archive_after_receipt","archive_after_delete","archive_before_commit")){
            val c=Clock();val b=binding();val e=envelope();var fail="";val d=dir()
            val s=AndroidQueueStore(d,b,c::stamp,checkpoint={if(it==fail)error("injected")})
            enqueue(s,e);ack(s,e.requestId);s.checkpointAges();c.step(RetentionClock.DAY_MS);val before=rows(s);fail=point
            reject("$point failure rejects operation"){s.archiveDelivered()}
            verify("$point rolls back body receipt and counters",rows(s)==before && s.usage().compacted==0)
            fail="";verify("$point retry commits once",s.archiveDelivered().count==1 && s.archiveDelivered().count==0);s.close()
        }
        run {
            val d=dir();val b=binding();val before=legacy(d,b);val c=Clock()
            reject("migration failure is surfaced"){AndroidQueueStore(d,b,c::stamp,checkpoint={if(it=="migration_before_version")error("inject")})}
            SQLiteDatabase.openDatabase(File(d,"queue.sqlite3").path,null,SQLiteDatabase.OPEN_READONLY).use{db->
                verify("failed migration retains v1 schema",db.version==1)
                db.rawQuery("SELECT count(*) FROM sqlite_master WHERE name='receipt_history'",null).use{it.moveToFirst();verify("failed migration leaves no partial history table",it.getInt(0)==0)}
            }
            AndroidQueueStore(d,b,c::stamp).use{s->
                verify("v1 migration preserves all original queue fields",rows(s)==before)
                verify("legacy ACK marked with unknown retention age",s.usage().legacy==1)
                c.step(RetentionClock.DAY_MS*100);verify("legacy ACK is not automatically compacted",s.archiveDelivered().count==0)
                val ack=before.last();verify("legacy valid receipt still proves journal delivery",s.confirmed(ack.requestId,ack.digest))
            }
        }
        run {
            val b=binding();val c=Clock();val e=envelope();val d=AndroidQueueStore.directory(context.noBackupFilesDir,b)
            AndroidQueueStore(d,b,c::stamp).use{s->enqueue(s,e);ack(s,e.requestId);s.checkpointAges();c.step(RetentionClock.DAY_MS);s.archiveDelivered()}
            val runtime=AndroidDeliveryRuntime(context,b,LocalEndpoint("http://127.0.0.1:18030"))
            try{
                val raw=CaptureRecord.mediaFixture(e.requestId,MediaKind.VIDEO,true,null,CaptureClock.Unknown).toJson()
                runtime.capture(listOf(raw))
                verify("real runtime guarded enqueue reaches compact receipt lookup",runtime.rowsForChecks().isEmpty() && runtime.view().delivered==1)
                verify("raw fixture maps to exact acknowledged envelope",runtime.confirmed(raw))
                verify("unknown raw field is never auto pruned",!runtime.confirmed(raw.dropLast(1)+",\"new_field\":1}"))
                verify("unknown raw version is never auto pruned",!runtime.confirmed(raw.replace("\"1.0\"","\"9.0\"")))
            }finally{runtime.stop()}
        }
        run {
            val b=binding();val c=Clock();val s=AndroidQueueStore(dir(),b,c::stamp);val items=(1..3).map{envelope()}
            items.forEach{enqueue(s,it);ack(s,it.requestId)};s.checkpointAges();c.step(RetentionClock.DAY_MS)
            verify("cleanup batch limit respected",s.archiveDelivered(limit=2).count==2 && s.usage().deliveredLive==1)
            verify("next batch preserves all three receipts",s.archiveDelivered(limit=2).count==1 && s.usage().compacted==3)
            reject("invalid cleanup batch cannot mutate"){s.archiveDelivered(limit=101)};s.close()
        }
        run {
            val b=binding();val s=AndroidQueueStore(dir(),b,pageLimit=32);var committed=emptyList<QueueEntry>();var full=false
            for(i in 1..100){
                val id=UUID.randomUUID();val body="x".repeat(30000)
                try{s.enqueue(b,id,body,SenderCore.digest(b,id,body));committed=rows(s)}
                catch(e:DeliveryFailure){full=e.code=="queue_io_failed";break}
            }
            verify("actual SQLite page limit produces storage failure",full && committed.isNotEmpty())
            verify("SQLite FULL rollback preserves all committed unconfirmed rows",rows(s)==committed && s.usage().compacted==0);s.close()
        }
        journalChecks(base,verify)
    }
    private fun journalChecks(base:File,verify:(String,Boolean)->Unit){
        val d=File(base,"journal");val id=UUID.randomUUID();var j=CallbackJournal(d)
        j.begin(id);j.permission(id,com.meta.wearable.dat.core.types.PermissionStatus.Granted)
        val before=j.records();val acknowledged=before.first()
        verify("journal removes only ACK-selected record",j.pruneConfirmed({it==acknowledged})==1 && j.records()==before.drop(1))
        j.permission(id,com.meta.wearable.dat.core.types.PermissionStatus.Granted)
        verify("pruning preserves duplicate callback session state",j.records()==before.drop(1))
        j.cancel(id);verify("pruning preserves ticket until real terminal callback",j.records().last().contains("disconnected"))
        j.close();j=CallbackJournal(d);verify("journal pruned result survives reopen",acknowledged !in j.records())
        verify("journal cleanup audit survives reopen",j.retentionStats().runs==1L && j.retentionStats().pruned==1L && j.retentionStats().lastSelectionDigest.length==64);j.close()
        for(point in listOf("journal_before_replace","journal_after_replace")){
            val dir=File(base,point);var fail="";var q=CallbackJournal(dir,checkpoint={if(it==fail)error("injected")})
            val ticket=UUID.randomUUID();q.begin(ticket);q.cancel(ticket);val original=q.records();fail=point
            verify("$point injected fault visible",runCatching{q.pruneConfirmed({it==original.first()})}.isFailure);q.close()
            q=CallbackJournal(dir)
            verify("$point reopens a complete committed snapshot",q.records()==if(point=="journal_before_replace")original else original.drop(1))
            verify("$point audit is atomic with pruned snapshot",q.retentionStats().pruned==if(point=="journal_before_replace")0L else 1L);q.close()
        }
        val full=File(base,"full-active");val ticket=UUID.randomUUID();var f=CallbackJournal(full,2)
        f.begin(ticket);f.permission(ticket,com.meta.wearable.dat.core.types.PermissionStatus.Granted);val original=f.records();f.close()
        // Actual legacy v1 binary, not merely a new file opened with the same API.
        java.io.DataOutputStream(java.io.FileOutputStream(File(full,"callbacks.bin"))).use{out->
            out.writeInt(0x53414631);out.writeUTF(ticket.toString());out.writeBoolean(true);out.writeInt(1);out.writeBoolean(false)
            out.writeUTF("permission:1");out.writeInt(original.size);original.forEach{out.writeUTF(it)}
        }
        verify("legacy full active journal cannot silently reset",runCatching{CallbackJournal(full,2)}.isFailure)
        f=CallbackJournal(full,2,recoverOnOpen=false);f.pruneConfirmed({it==original.first()});f.recoverInterrupted()
        verify("recovery-open prunes ACK before interrupted marker",f.records().size==2 && f.records().first()==original.last() && f.records().last().contains("capture_failed"))
        verify("legacy journal migrates with cleanup audit",f.retentionStats().runs==1L && f.retentionStats().pruned==1L);f.close()
    }
    private fun hash(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun fingerprint(rows:List<QueueEntry>)=hash(rows.joinToString("\n"){r->listOf(r.seq,r.binding,r.requestId,r.body,r.digest,r.state,r.attempts,r.nextAttemptMs,r.lastAttemptMs,r.code,r.receiptId).joinToString("\u0000")})
    fun prepareRestart(context:Context,verify:(String,Boolean)->Unit){
        val b=binding();val c=Clock();val d=File(context.noBackupFilesDir,"retention-restart-${UUID.randomUUID()}")
        val journal=File(d,"sdk-journal");val all=CallbackJournal(journal).use{j->val id=UUID.randomUUID();j.begin(id);j.cancel(id);j.records()}
        val ackEnvelope=MetaStatusEnvelope.parse(all.first(),b);val pending=MetaStatusEnvelope.parse(all.last(),b);val denied=envelope()
        val expected=JSONObject().put("directory",d.name).put("event",b.eventId.toString()).put("source",b.sourceId.toString())
        AndroidQueueStore(d,b,c::stamp).use{s->
            val seq=enqueue(s,ackEnvelope);enqueue(s,pending);enqueue(s,denied);blocked(s,denied.requestId);ack(s,ackEnvelope.requestId)
            s.checkpointAges();c.step(RetentionClock.DAY_MS);verify("restart fixture compacts one real SQLite receipt",s.archiveDelivered().count==1)
            CallbackJournal(journal).use{j->j.pruneConfirmed({raw->val e=MetaStatusEnvelope.parse(raw,b);s.confirmed(e.requestId,SenderCore.digest(b,e.requestId,e.body()))})
                verify("restart fixture retains only unconfirmed journal",j.records()==all.drop(1))
                expected.put("journal_hash",hash(j.records().joinToString("\n")))
            }
            expected.put("queue_hash",fingerprint(rows(s))).put("ack_raw",all.first()).put("seq",seq)
        }
        File(context.noBackupFilesDir,"retention-restart-pointer.json").writeText(expected.toString())
    }
    fun recoverRestart(context:Context,verify:(String,Boolean)->Unit){
        val p=JSONObject(File(context.noBackupFilesDir,"retention-restart-pointer.json").readText())
        val name=p.getString("directory");require(name.matches(Regex("retention-restart-[a-f0-9-]{36}")))
        val d=File(context.noBackupFilesDir,name);val b=SourceBinding(UUID.fromString(p.getString("event")),UUID.fromString(p.getString("source")),Modality.VIDEO)
        AndroidQueueStore(d,b).use{s->
            verify("process restart preserves unconfirmed queue byte fingerprint",fingerprint(rows(s))==p.getString("queue_hash"))
            val e=MetaStatusEnvelope.parse(p.getString("ack_raw"),b)
            verify("process restart keeps compact receipt identity",enqueue(s,e)==p.getLong("seq") && s.usage().compacted==1 && rows(s).size==2)
            CallbackJournal(File(d,"sdk-journal")).use{j->
                verify("process restart preserves unconfirmed journal byte fingerprint",hash(j.records().joinToString("\n"))==p.getString("journal_hash"))
                verify("process restart preserves journal cleanup audit",j.retentionStats().runs==1L && j.retentionStats().pruned==1L)
                verify("repeated journal cleanup does not discard pending",j.pruneConfirmed({raw->val x=MetaStatusEnvelope.parse(raw,b);s.confirmed(x.requestId,SenderCore.digest(b,x.requestId,x.body()))})==0)
            }
        }
    }
}
