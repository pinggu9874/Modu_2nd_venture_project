package safety.delivery

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import safety.sender.*
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID

/** Reads registered inactive scopes without vault access, migration, recovery, or new files. */
class StoredHistory(root:File) {
    private val root=root.canonicalFile // Android's app-data ancestor may itself be a platform alias.
    companion object {
        fun binding(key:String):SourceBinding {
            val p=key.split('/');require(p.size==3)
            val b=SourceBinding(UUID.fromString(p[0]),UUID.fromString(p[1]),Modality.entries.single{it.wire==p[2]})
            require(AndroidQueueStore.key(b)==key);return b
        }
        private fun hash(raw:String)=MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun safe(file:File):File {
        check(file.absoluteFile==file.canonicalFile && file.canonicalPath.startsWith(root.canonicalPath+File.separator)){"history_path_invalid"}
        return file
    }
    private fun catalog():JSONObject {
        val f=safe(File(RecoveryPaths.controlDirectory(root),"scope-catalog-v034.json"))
        fun exists(file:File)=java.nio.file.Files.exists(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)
        check(!exists(safe(File(f.path+".bak"))) && !exists(safe(File(f.path+".new")))){"history_catalog_unconfirmed"}
        if(!exists(f)){
            val queues=safe(File(root,"delivery/queues"))
            check(QueueDirectoryInspection.absentOrEmpty(queues)){"history_catalog_missing_with_records"}
            check(!exists(safe(File(root,"delivery/operator-recovery-v038"))) && !exists(safe(File(root,"delivery/operator-recovery-required-v040")))){"history_catalog_missing_after_recovery"}
            return JSONObject().put("version",1).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",JSONObject())
        }
        check(f.isFile && f.length() in 2..262144)
        val bytes=f.inputStream().use{input->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096);while(out.size()<=262144){val n=input.read(buffer,0,minOf(buffer.size,262145-out.size()));if(n<0)break;out.write(buffer,0,n)};out.toByteArray()};check(bytes.size<=262144)
        val c=JSONObject(String(bytes,Charsets.UTF_8));check(c.getInt("version")==1 && c.getLong("generation")>=0)
        val scopes=c.getJSONObject("scopes");check(scopes.length()<=1000)
        scopes.keys().forEach{k->binding(k);val v=scopes.getJSONObject(k);check(v.getString("scope")==k);v.getBoolean("closed")}
        if(!c.isNull("active")){val key=c.getJSONObject("active").getString("scope");check(scopes.has(key))}
        if(!c.isNull("intent")){val i=c.getJSONObject("intent");binding(i.getString("target"));UUID.fromString(i.getString("id"))}
        return c
    }
    fun list(offset:Int=0):JSONObject {
        require(offset in 0..1000);val c=catalog();val scopes=c.getJSONObject("scopes");val keys=scopes.keys().asSequence().toList().sorted()
        val active=c.optJSONObject("active")?.getString("scope")
        val values=keys.drop(offset).take(50).map {key->
            val b=binding(key);val dir=AndroidQueueStore.directory(root,b);val terminal=File(dir,"event-closed")
            JSONObject().put("scope",key).put("active",key==active)
                .put("recovery_hold",scopes.getJSONObject(key).optBoolean("recovery_hold",false))
                .put("closed_local",scopes.getJSONObject(key).getBoolean("closed") || listOf("",".bak",".new").any{File(terminal.path+it).exists()})
        }
        return JSONObject().put("scopes",JSONArray(values)).put("total",keys.size).put("offset",offset)
            .put("has_more",offset+values.size<keys.size).put("pending_transition",!c.isNull("intent"))
    }
    fun inactive(key:String,forWrite:Boolean=false):SourceBinding {
        val b=binding(key);val c=catalog();check(c.getJSONObject("scopes").has(key)){"history_scope_unknown"}
        check(c.optJSONObject("active")?.getString("scope")!=key){"history_scope_active"}
        if(forWrite)check(c.isNull("intent")){"history_transition_pending"}
        val dir=safe(AndroidQueueStore.directory(root,b));val db=safe(File(dir,"queue.sqlite3"))
        check(db.isFile || (!forWrite && JournalInspection.hasEvidence(root,b))){"history_database_missing"}
        return b
    }
    fun snapshot(key:String,offset:Int=0,unconfirmedOnly:Boolean=true):JSONObject {
        inactive(key);return inspectExisting(key,offset,unconfirmedOnly)
    }
    internal fun inspectExisting(key:String,offset:Int=0,unconfirmedOnly:Boolean=true):JSONObject {
        require(offset in 0..10000);val b=binding(key);val dir=safe(AndroidQueueStore.directory(root,b))
        val file=safe(File(dir,"queue.sqlite3"))
        if(!file.exists()){
            check(JournalInspection.hasEvidence(root,b)){"history_database_missing"}
            return JSONObject().put("scope",key).put("queue_available",false).put("queue_error","history_database_missing")
                .put("schema_version",JSONObject.NULL).put("total",JSONObject.NULL).put("unconfirmed",JSONObject.NULL)
                .put("compacted",JSONObject.NULL).put("rows",JSONArray()).put("filtered_total",JSONObject.NULL)
                .put("offset",offset).put("has_more",false).put("pending_identity",JSONObject.NULL)
                .put("audit_count",JSONObject.NULL).put("recent_audits",JSONArray())
                .put("journal",JournalInspection.inspect(root,b,null))
        }
        check(file.isFile)
        val owner=safe(File(dir,"owner.lock"));check(owner.isFile){"history_owner_missing"}
        return FileInputStream(owner).use { input->
            val lock=input.channel.tryLock(0,Long.MAX_VALUE,true) ?: error("history_busy")
            try {SQLiteDatabase.openDatabase(File(dir,"queue.sqlite3").path,null,SQLiteDatabase.OPEN_READONLY,
                DatabaseErrorHandler {throw DeliveryFailure("history_corrupt")}).use{db->read(db,b,offset,unconfirmedOnly)}}
            finally{lock.release()}
        }
    }
    private fun read(db:SQLiteDatabase,b:SourceBinding,offset:Int,only:Boolean):JSONObject {
        val key=AndroidQueueStore.key(b);check(db.version in 1..3)
        db.rawQuery("PRAGMA quick_check(1)",null).use{check(it.moveToFirst() && it.getString(0)=="ok")}
        db.rawQuery("SELECT binding FROM scope WHERE id=1",null).use{check(it.moveToFirst() && it.getString(0)==key && !it.moveToNext())}
        val rows=mutableListOf<JSONObject>();var bodyBytes=0L
        db.rawQuery("SELECT seq,request_id,value FROM rows ORDER BY seq LIMIT 1001",null).use{c->while(c.moveToNext()){
            check(rows.size<1000);val raw=c.getString(2);check(raw.length<=262144);val r=JSONObject(raw)
            val id=UUID.fromString(r.getString("request"));val body=r.getString("body");bodyBytes+=body.toByteArray(Charsets.UTF_8).size
            check(body.toByteArray(Charsets.UTF_8).size<=32768 && bodyBytes<=8*1024*1024)
            check(r.getLong("seq")==c.getLong(0) && r.getString("request")==c.getString(1) && c.getLong(0)>0)
            check(r.getString("digest")==SenderCore.digest(b,id,body));val state=DeliveryState.valueOf(r.getString("state"))
            check((state==DeliveryState.DELIVERED)==!r.isNull("receipt"));if(!r.isNull("receipt"))UUID.fromString(r.getString("receipt"))
            rows.add(JSONObject().put("seq",r.getLong("seq")).put("id",id.toString()).put("digest",r.getString("digest"))
                .put("state",state.name).put("receipt",r.opt("receipt") ?: JSONObject.NULL).put("compacted",false))
        }}
        var compacted=0;val liveCount=rows.size
        if(db.version>=2)db.rawQuery("SELECT seq,request_id,value,checksum FROM receipt_history ORDER BY seq LIMIT 10001",null).use{c->while(c.moveToNext()){
            check(++compacted+liveCount<=10000);val raw=c.getString(2);check(raw.length<=4096 && hash(raw)==c.getString(3));val r=JSONObject(raw)
            check(r.getString("scope")==key && r.getLong("seq")==c.getLong(0) && r.getString("request")==c.getString(1))
            UUID.fromString(r.getString("request"));UUID.fromString(r.getString("receipt"));check(r.getString("digest").matches(Regex("[0-9a-f]{64}")))
            rows.add(JSONObject().put("seq",r.getLong("seq")).put("id",r.getString("request")).put("digest",r.getString("digest"))
                .put("state","DELIVERED").put("receipt",r.getString("receipt")).put("compacted",true))
        }}
        check(rows.map{it.getString("id")}.toSet().size==rows.size && rows.map{it.getLong("seq")}.toSet().size==rows.size)
        var pending:JSONObject?=null;val audits=JSONArray();var auditCount=0L
        if(db.version==3){
            db.rawQuery("SELECT query_id,request_id,digest FROM reconciliation_pending",null).use{c->if(c.moveToFirst()){
                UUID.fromString(c.getString(0));val row=rows.single{it.getString("id")==c.getString(1)}
                check(row.getString("state")!="DELIVERED" && row.getString("digest")==c.getString(2))
                pending=JSONObject().put("query_id",c.getString(0)).put("request_id",c.getString(1));check(!c.moveToNext())
            }}
            db.rawQuery("SELECT count(*) FROM reconciliation_audit",null).use{check(it.moveToFirst());auditCount=it.getLong(0);check(auditCount in 0..10000)}
            db.rawQuery("SELECT query_id,value FROM reconciliation_audit ORDER BY rowid DESC LIMIT 10",null).use{c->while(c.moveToNext()){
                val raw=c.getString(1);check(raw.length<=4096);val a=JSONObject(raw);UUID.fromString(a.getString("reconciliation_id"));UUID.fromString(a.getString("request_id"))
                check(a.getString("reconciliation_id")==c.getString(0) && a.getString("event_id")==b.eventId.toString() && a.getString("source_id")==b.sourceId.toString() && a.getString("modality")==b.modality.wire)
                check(a.getString("status") in setOf("confirmed","unknown","conflict"))
                audits.put(JSONObject().put("query_id",a.getString("reconciliation_id")).put("request_id",a.getString("request_id")).put("status",a.getString("status")))
            }}
        }
        val filtered=rows.filter{!only || it.getString("state")!="DELIVERED"}.sortedBy{it.getLong("seq")};val page=filtered.drop(offset).take(50)
        return JSONObject().put("scope",key).put("queue_available",true).put("queue_error",JSONObject.NULL).put("schema_version",db.version).put("total",rows.size).put("unconfirmed",rows.count{it.getString("state")!="DELIVERED"})
            .put("compacted",compacted).put("rows",JSONArray(page)).put("filtered_total",filtered.size).put("offset",offset).put("has_more",offset+page.size<filtered.size)
            .put("pending_identity",pending ?: JSONObject.NULL).put("audit_count",auditCount).put("recent_audits",audits)
            .put("journal",JournalInspection.inspect(root,b,rows.associate{it.getString("id") to it.getString("digest")}))
    }
}
