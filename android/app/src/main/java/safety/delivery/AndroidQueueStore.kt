package safety.delivery

import android.content.ContentValues
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import safety.sender.*
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

class DeliveryFailure(val code:String):RuntimeException("Delivery: $code")
data class RetentionResult(val count:Int,val bodyBytes:Long)
data class QueueUsage(val pending:Int,val blocked:Int,val deliveredLive:Int,val compacted:Int,val bodyBytes:Long,val held:Int,val legacy:Int)

/** Android v2: generic writes cannot delete. Only confirmed, aged bodies may compact. */
class AndroidQueueStore(directory:File,val binding:SourceBinding,
    private val clock:()->RetentionStamp=RetentionClock::processStamp,
    private val checkpoint:(String)->Unit={},private val commitGuard:()->Unit={},private val pageLimit:Int=8192):QueueStore,AutoCloseable {
    override val eventId=binding.eventId
    private val owner:RandomAccessFile
    private val lock:java.nio.channels.FileLock
    private lateinit var db:SQLiteDatabase
    private var entered=false
    private var closed=false
    init {
        require(pageLimit in 32..8192)
        check(directory.mkdirs() || directory.isDirectory)
        owner=RandomAccessFile(File(directory,"owner.lock"),"rw")
        lock=try{owner.channel.tryLock() ?: throw DeliveryFailure("queue_busy")}catch(e:Exception){owner.close();throw DeliveryFailure("queue_busy")}
        try {
            val file=File(directory,"queue.sqlite3");val fresh=!file.exists()
            db=SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                DatabaseErrorHandler { throw DeliveryFailure("queue_corrupt") })
            db.rawQuery("PRAGMA journal_mode=DELETE",null).use{check(it.moveToFirst() && it.getString(0)=="delete")}
            db.execSQL("PRAGMA synchronous=FULL")
            db.rawQuery("PRAGMA max_page_count=$pageLimit",null).use{check(it.moveToFirst() && it.getLong(0)<=pageLimit)}
            db.beginTransaction()
            try {
                if(fresh){
                    db.execSQL("CREATE TABLE scope (id INTEGER PRIMARY KEY CHECK(id=1), binding TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE rows (seq INTEGER PRIMARY KEY, request_id TEXT NOT NULL UNIQUE, value TEXT NOT NULL)")
                    db.execSQL("INSERT INTO scope VALUES(1,?)",arrayOf(key(binding)));db.version=1
                }
                check(db.version in 1..3)
                db.rawQuery("SELECT binding FROM scope WHERE id=1",null).use{check(it.moveToFirst() && it.getString(0)==key(binding) && !it.moveToNext())}
                db.rawQuery("PRAGMA quick_check(1)",null).use{check(it.moveToFirst() && it.getString(0)=="ok")}
                if(db.version==1){
                    val rows=readRows()
                    db.execSQL("CREATE TABLE retention_control (id INTEGER PRIMARY KEY CHECK(id=1), next_seq INTEGER NOT NULL, policy TEXT NOT NULL, runs INTEGER NOT NULL, total_compacted INTEGER NOT NULL, total_bytes INTEGER NOT NULL)")
                    db.execSQL("CREATE TABLE receipt_history (seq INTEGER PRIMARY KEY, request_id TEXT NOT NULL UNIQUE, value TEXT NOT NULL, checksum TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE ack_clock (request_id TEXT PRIMARY KEY, legacy INTEGER NOT NULL, held INTEGER NOT NULL, age_ms INTEGER NOT NULL, boot TEXT, elapsed_ms INTEGER, confirmed_wall INTEGER)")
                    db.execSQL("INSERT INTO retention_control VALUES(1,?,?,0,0,0)",arrayOf((rows.maxOfOrNull{it.seq}?:0)+1,RetentionClock.POLICY))
                    rows.filter{it.state==DeliveryState.DELIVERED}.forEach{addAck(it.requestId,true)}
                    checkpoint("migration_before_version");db.version=2
                }
                if(db.version==2){
                    db.execSQL("CREATE TABLE reconciliation_pending (id INTEGER PRIMARY KEY CHECK(id=1), query_id TEXT NOT NULL, request_id TEXT NOT NULL, digest TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE reconciliation_audit (query_id TEXT PRIMARY KEY, value TEXT NOT NULL)")
                    checkpoint("reconcile_migration_before_version");db.version=3
                }
                integrity(readRows());checkpoint("migration_before_commit");db.setTransactionSuccessful()
            } finally {db.endTransaction()}
        }catch(e:Exception){if(::db.isInitialized)db.close();lock.release();owner.close();throw DeliveryFailure("queue_open_failed")}
    }
    companion object {
        const val IDENTITY_LIMIT=10000
        fun key(b:SourceBinding)="${b.eventId}/${b.sourceId}/${b.modality.wire}"
        fun directory(root:File,b:SourceBinding)=File(root,"delivery/queues/${b.eventId}/${b.sourceId}/${b.modality.wire}")
        private fun hash(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun number(sql:String)=db.rawQuery(sql,null).use{check(it.moveToFirst());it.getLong(0)}
    private fun nextSeq()=number("SELECT next_seq FROM retention_control WHERE id=1")
    private fun encode(r:QueueEntry)=JSONObject().put("seq",r.seq).put("request",r.requestId.toString()).put("body",r.body)
        .put("digest",r.digest).put("state",r.state.name).put("attempts",r.attempts).put("next",r.nextAttemptMs)
        .put("last",r.lastAttemptMs ?: JSONObject.NULL).put("code",r.code).put("receipt",r.receiptId?.toString() ?: JSONObject.NULL).toString()
    private fun decode(s:String):QueueEntry {
        val j=JSONObject(s)
        return QueueEntry(j.getLong("seq"),binding,UUID.fromString(j.getString("request")),j.getString("body"),j.getString("digest"),
            DeliveryState.valueOf(j.getString("state")),j.getInt("attempts"),j.getLong("next"),
            if(j.isNull("last"))null else j.getLong("last"),j.getString("code"),if(j.isNull("receipt"))null else UUID.fromString(j.getString("receipt")))
    }
    private fun validate(rows:List<QueueEntry>) {
        require(rows.size<=1000 && rows.sumOf{it.body.toByteArray(Charsets.UTF_8).size.toLong()}<=8*1024*1024)
        require(rows.map{it.seq}.toSet().size==rows.size && rows.map{it.requestId}.toSet().size==rows.size)
        rows.forEach { r ->
            require(r.seq>0 && r.binding==binding && r.body.toByteArray(Charsets.UTF_8).size<=32768)
            require(r.digest==SenderCore.digest(binding,r.requestId,r.body) && r.attempts in 0..1000000)
            require(r.nextAttemptMs in 0..SenderCore.MAX_TIME_MS && (r.lastAttemptMs==null || r.lastAttemptMs in 0..SenderCore.MAX_TIME_MS))
            require(r.code.matches(Regex("[a-z0-9_]{1,64}")) && (r.state==DeliveryState.DELIVERED)==(r.receiptId!=null))
            require(r.state!=DeliveryState.DELIVERED || r.attempts>0 || r.code=="teacher_reconciled")
        }
    }
    private fun readRows():List<QueueEntry> {
        val rows=mutableListOf<QueueEntry>()
        db.rawQuery("SELECT seq,request_id,value FROM rows ORDER BY seq LIMIT 1001",null).use{while(it.moveToNext()){
            val row=decode(it.getString(2));check(row.seq==it.getLong(0) && row.requestId.toString()==it.getString(1));rows.add(row)
        }}
        validate(rows);return rows
    }
    private fun receipt(id:UUID):JSONObject? = db.rawQuery("SELECT seq,value,checksum FROM receipt_history WHERE request_id=?",arrayOf(id.toString())).use {
        if(!it.moveToFirst())null else {
            val raw=it.getString(1);check(hash(raw)==it.getString(2));val j=JSONObject(raw)
            check(j.getLong("seq")==it.getLong(0) && j.getString("request")==id.toString() && j.getString("scope")==key(binding))
            check(j.getString("digest").matches(Regex("[0-9a-f]{64}")) && j.getString("digest_version")=="sender-v1")
            UUID.fromString(j.getString("receipt"));val attempts=j.getInt("attempts")
            check(attempts in 0..1000000 && (attempts>0 || j.optString("confirmation")=="teacher_reconciled") && !it.moveToNext());j
        }
    }
    private fun integrity(rows:List<QueueEntry>) {
        db.rawQuery("SELECT policy FROM retention_control WHERE id=1",null).use{check(it.moveToFirst() && it.getString(0)==RetentionClock.POLICY && !it.moveToNext())}
        val count=number("SELECT count(*) FROM receipt_history")
        check(count+rows.size<=IDENTITY_LIMIT && nextSeq()>maxOf(rows.maxOfOrNull{it.seq}?:0,number("SELECT coalesce(max(seq),0) FROM receipt_history")))
        check(number("SELECT count(*) FROM rows r JOIN receipt_history h ON r.seq=h.seq OR r.request_id=h.request_id")==0L)
        check(number("SELECT count(*) FROM ack_clock WHERE legacy NOT IN (0,1) OR held NOT IN (0,1) OR age_ms<0 OR age_ms>86400000")==0L)
        check(number("SELECT count(*) FROM ack_clock WHERE elapsed_ms<0 OR confirmed_wall<0 OR confirmed_wall>253402300799999 OR (boot IS NULL)!=(elapsed_ms IS NULL) OR (boot IS NULL)!=(confirmed_wall IS NULL)")==0L)
        val confirmed=rows.filter{it.state==DeliveryState.DELIVERED}.map{it.requestId.toString()}.toSet()
        val live=rows.associateBy{it.requestId.toString()};val clocks=mutableSetOf<String>()
        db.rawQuery("SELECT request_id FROM ack_clock",null).use{while(it.moveToNext()){
            val id=it.getString(0);clocks.add(id);check(id in confirmed || (id !in live && receipt(UUID.fromString(id))!=null))
        }}
        check(confirmed.all{it in clocks} && clocks.size.toLong()==confirmed.size+count)
        check(number("SELECT total_compacted FROM retention_control WHERE id=1")==count)
    }
    private fun addAck(id:UUID,legacy:Boolean){db.execSQL("INSERT INTO ack_clock VALUES(?,?,0,0,NULL,NULL,NULL)",arrayOf(id.toString(),if(legacy)1 else 0))}
    private fun <T> write(block:()->T):T {
        check(!closed && !entered);commitGuard();entered=true
        try {
            db.beginTransaction()
            try{val result=block();check(!Thread.currentThread().isInterrupted);commitGuard();db.setTransactionSuccessful();return result}
            finally{db.endTransaction()}
        }catch(e:SQLiteException){throw DeliveryFailure("queue_io_failed")}
        finally{entered=false}
    }
    private fun storeChanges(old:List<QueueEntry>,rows:List<QueueEntry>) {
        validate(rows)
        old.forEach { prev->val next=rows.single{it.seq==prev.seq}
            check(prev.requestId==next.requestId && prev.body==next.body && prev.digest==next.digest && next.attempts>=prev.attempts)
            check(prev.state!=DeliveryState.DELIVERED || next==prev)
        }
        val oldBySeq=old.associateBy{it.seq};val added=rows.filter{it.seq !in oldBySeq}.sortedBy{it.seq};val next=nextSeq()
        check(next<Long.MAX_VALUE-added.size && added.map{it.seq}==added.indices.map{next+it})
        rows.filter{oldBySeq[it.seq]!=it}.forEach{row->
            check(receipt(row.requestId)==null)
            val values=ContentValues().apply{put("seq",row.seq);put("request_id",row.requestId.toString());put("value",encode(row))}
            check(db.insertWithOnConflict("rows",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
            if(row.state==DeliveryState.DELIVERED && oldBySeq[row.seq]?.state!=DeliveryState.DELIVERED)addAck(row.requestId,false)
        }
        if(added.isNotEmpty())db.execSQL("UPDATE retention_control SET next_seq=? WHERE id=1",arrayOf(next+added.size))
        integrity(rows)
    }
    @Synchronized override fun <T> transaction(block:(MutableList<QueueEntry>)->T):T=write {
        val old=readRows();integrity(old);val rows=old.toMutableList();val result=block(rows);storeChanges(old,rows);result
    }
    /** One selected identity per explicit teacher action. Failed HTTP keeps the same query ID. */
    @Synchronized fun prepareReconciliation(selected:UUID?):Pair<UUID,QueueEntry> = write {
        val rows=readRows();integrity(rows)
        db.rawQuery("SELECT query_id,request_id,digest FROM reconciliation_pending WHERE id=1",null).use{c->
            if(c.moveToFirst()){
                val query=UUID.fromString(c.getString(0));val id=UUID.fromString(c.getString(1));check(selected==null || selected==id){"Resolve pending reconciliation first"}
                val row=rows.single{it.requestId==id};check(row.digest==c.getString(2) && row.state!=DeliveryState.DELIVERED)
                return@write query to row
            }
        }
        val row=rows.firstOrNull{it.state!=DeliveryState.DELIVERED && (selected==null || it.requestId==selected)} ?: throw DeliveryFailure("no_unconfirmed_record")
        check(number("SELECT count(*) FROM reconciliation_audit")<10000){"Reconciliation audit full; preserve records"}
        val query=UUID.randomUUID();db.execSQL("INSERT INTO reconciliation_pending VALUES(1,?,?,?)",arrayOf(query.toString(),row.requestId.toString(),row.digest))
        query to row
    }
    @Synchronized fun applyReconciliation(proof:VerifiedReconciliation):JSONObject = write {
        val result=proof.value;val rows=readRows();integrity(rows)
        check(result.getString("event_id")==binding.eventId.toString() && result.getString("source_id")==binding.sourceId.toString() && result.getString("modality")==binding.modality.wire)
        val id=UUID.fromString(result.getString("request_id"));val query=UUID.fromString(result.getString("reconciliation_id"))
        db.rawQuery("SELECT query_id,request_id,digest FROM reconciliation_pending WHERE id=1",null).use{c->
            check(c.moveToFirst() && c.getString(0)==query.toString() && c.getString(1)==id.toString() && c.getString(2)==result.getString("digest"))
        }
        val row=rows.single{it.requestId==id};check(row.state!=DeliveryState.DELIVERED && row.digest==result.getString("digest"))
        if(result.getString("status")=="confirmed"){
            val updated=row.copy(state=DeliveryState.DELIVERED,receiptId=UUID.fromString(result.getString("receipt_id")),code="teacher_reconciled")
            storeChanges(rows,rows.map{if(it.requestId==id)updated else it})
        } else check(result.getString("status") in setOf("unknown","conflict"))
        checkpoint("reconcile_after_row_update")
        val audit=JSONObject(result.toString()).put("previous_state",row.state.name).put("previous_code",row.code).put("policy","teacher-reconciliation-v035")
        db.execSQL("INSERT INTO reconciliation_audit VALUES(?,?)",arrayOf(query.toString(),audit.toString()))
        db.execSQL("DELETE FROM reconciliation_pending WHERE id=1")
        checkpoint("reconcile_before_commit")
        JSONObject(result.toString())
    }
    @Synchronized fun reconciliationSummary():JSONObject = write {
        val count=number("SELECT count(*) FROM reconciliation_audit")
        val last=db.rawQuery("SELECT value FROM reconciliation_audit ORDER BY rowid DESC LIMIT 1",null).use{if(it.moveToFirst())JSONObject(it.getString(0)) else null}
        val pending=db.rawQuery("SELECT query_id,request_id FROM reconciliation_pending WHERE id=1",null).use{if(it.moveToFirst())JSONObject().put("query_id",it.getString(0)).put("request_id",it.getString(1)) else null}
        JSONObject().put("audits",count).put("pending",pending!=null).put("pending_identity",pending ?: JSONObject.NULL).put("last",last ?: JSONObject.NULL)
    }
    /** Runtime guarded.enqueue must delegate here so archived identities cannot resurrect. */
    @Synchronized override fun enqueue(binding:SourceBinding,requestId:UUID,body:String,digest:String):Long=write {
        require(binding==this.binding && digest==SenderCore.digest(binding,requestId,body) && body.toByteArray(Charsets.UTF_8).size<=32768)
        val rows=readRows();integrity(rows);val live=rows.find{it.requestId==requestId};val archived=receipt(requestId)
        when {
            live!=null->{require(live.body==body && live.digest==digest);live.seq}
            archived!=null->{require(archived.getString("digest")==digest){"Archived identity conflict"};archived.getLong("seq")}
            else->{val seq=nextSeq();storeChanges(rows,rows+QueueEntry(seq,binding,requestId,body,digest));seq}
        }
    }
    /** Confirmation does not grant collection admission. */
    @Synchronized fun knownIdentity(id:UUID,digest:String,body:String?=null):Boolean=write {
        val rows=readRows();integrity(rows);val live=rows.find{it.requestId==id};val old=receipt(id)
        if(live!=null){require(live.digest==digest && (body==null || live.body==body));true}
        else if(old!=null){require(old.getString("digest")==digest);true} else false
    }
    @Synchronized fun confirmed(id:UUID,digest:String):Boolean=write {
        val rows=readRows();integrity(rows);val row=rows.find{it.requestId==id}
        val held=db.rawQuery("SELECT held FROM ack_clock WHERE request_id=?",arrayOf(id.toString())).use{it.moveToFirst() && it.getInt(0)==1}
        if(held)false
        else if(row!=null)row.digest==digest && row.state==DeliveryState.DELIVERED && row.receiptId!=null
        else receipt(id)?.getString("digest")==digest
    }
    /** AFTER ACK commit: first anchor and unknown reboot intervals earn zero age. Legacy stays ineligible. */
    private fun advanceAges() {
        val t=clock();require(t.wall in 0..SenderCore.MAX_TIME_MS && t.elapsed>=0 && t.boot.length in 1..128)
        val updates=mutableListOf<Array<Any>>()
        db.rawQuery("SELECT request_id,age_ms,boot,elapsed_ms,confirmed_wall FROM ack_clock WHERE legacy=0 AND age_ms<86400000 AND request_id IN (SELECT request_id FROM rows)",null).use{c->while(c.moveToNext()){
            val before=c.getLong(1);val elapsed=if(c.isNull(3))null else c.getLong(3)
            val delta=if(c.getString(2)==t.boot && elapsed!=null && t.elapsed>=elapsed)t.elapsed-elapsed else 0L
            val age=before+minOf(delta,RetentionClock.DAY_MS-before)
            val anchor=if(c.getString(2)==t.boot && elapsed!=null)maxOf(t.elapsed,elapsed) else t.elapsed
            updates.add(arrayOf(age,t.boot,anchor,if(c.isNull(4))t.wall else c.getLong(4),c.getString(0)))
        }}
        updates.forEach{db.execSQL("UPDATE ack_clock SET age_ms=?,boot=?,elapsed_ms=?,confirmed_wall=? WHERE request_id=?",it)}
    }
    @Synchronized fun checkpointAges()=write {integrity(readRows());advanceAges()}
    @Synchronized fun hold(id:UUID,value:Boolean)=write {
        integrity(readRows());val v=ContentValues().apply{put("held",if(value)1 else 0)}
        check(db.update("ack_clock",v,"request_id=?",arrayOf(id.toString()))==1)
    }
    @Synchronized fun archiveDelivered(dryRun:Boolean=false,limit:Int=100):RetentionResult=write {
        require(limit in 1..100);val rows=readRows();integrity(rows);if(!dryRun)advanceAges()
        val eligible=mutableSetOf<String>()
        db.rawQuery("SELECT request_id FROM ack_clock WHERE legacy=0 AND held=0 AND age_ms>=86400000",null).use{while(it.moveToNext())eligible.add(it.getString(0))}
        val selected=rows.filter{it.state==DeliveryState.DELIVERED && it.requestId.toString() in eligible}.sortedBy{it.seq}.take(limit)
        val bytes=selected.sumOf{it.body.toByteArray(Charsets.UTF_8).size.toLong()}
        if(!dryRun && selected.isNotEmpty()){
            val wall=clock().wall
            selected.forEach{r->
                val value=JSONObject().put("seq",r.seq).put("scope",key(binding)).put("request",r.requestId.toString()).put("digest",r.digest)
                    .put("digest_version","sender-v1").put("receipt",r.receiptId.toString()).put("attempts",r.attempts)
                    .put("confirmation",r.code).put("last_attempt",r.lastAttemptMs ?: JSONObject.NULL).put("compacted_wall",wall)
                    .put("policy",RetentionClock.POLICY).put("capture_format","fixture-v1").put("mapping_version","meta-status-v1").put("origin","software_fixture").toString()
                db.execSQL("INSERT INTO receipt_history VALUES(?,?,?,?)",arrayOf(r.seq,r.requestId.toString(),value,hash(value)))
                checkpoint("archive_after_receipt")
                check(db.delete("rows","seq=? AND request_id=?",arrayOf(r.seq.toString(),r.requestId.toString()))==1)
                checkpoint("archive_after_delete")
            }
            db.execSQL("UPDATE retention_control SET runs=runs+1,total_compacted=total_compacted+?,total_bytes=total_bytes+? WHERE id=1",arrayOf(selected.size,bytes))
            integrity(readRows());checkpoint("archive_before_commit")
        }
        RetentionResult(selected.size,bytes)
    }
    @Synchronized fun usage():QueueUsage=write {
        val rows=readRows();integrity(rows)
        QueueUsage(rows.count{it.state==DeliveryState.PENDING},rows.count{it.state==DeliveryState.BLOCKED},rows.count{it.state==DeliveryState.DELIVERED},number("SELECT count(*) FROM receipt_history").toInt(),rows.sumOf{it.body.toByteArray(Charsets.UTF_8).size.toLong()},number("SELECT count(*) FROM ack_clock WHERE held=1").toInt(),number("SELECT count(*) FROM ack_clock WHERE legacy=1").toInt())
    }
    @Synchronized override fun close(){if(!closed){closed=true;try{db.close()}finally{lock.release();owner.close()}}}
}
