package safety.delivery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import org.json.JSONObject
import safety.sender.*
import safety.capture.CallbackJournal
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Durable intent plus encrypted staging. Uncertain transitions never start a runtime. */
class ScopeTransition(private val context:Context,private val root:File=context.noBackupFilesDir,
    namespace:String="",private val checkpoint:(String)->Unit={}) {
    private val active=CredentialVault(context,root,"credential",namespace)
    private val staged=CredentialVault(context,root,"transition-staged",namespace)
    private val file=AtomicFile(File(RecoveryPaths.controlDirectory(root),"scope-catalog-v034.json"))
    companion object {
        fun fingerprint(v:ImportedCredential):String {val bytes=v.json();return try{MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}}finally{bytes.fill(0)}}
        private fun binding(key:String):SourceBinding {val p=key.split('/');require(p.size==3);return SourceBinding(UUID.fromString(p[0]),UUID.fromString(p[1]),Modality.entries.single{it.wire==p[2]})}
    }
    private fun empty()=JSONObject().put("version",1).put("generation",0).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",JSONObject())
    private fun save(s:JSONObject) {
        val generation=s.getLong("generation");check(generation in 0 until Long.MAX_VALUE)
        val next=JSONObject(s.toString()).put("generation",generation+1);val bytes=next.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size<=262144);check(file.baseFile.parentFile!!.mkdirs() || file.baseFile.parentFile!!.isDirectory)
        val out=file.startWrite();try{out.write(bytes);file.finishWrite(out);s.put("generation",generation+1)}catch(e:Exception){file.failWrite(out);throw DeliveryFailure("transition_catalog_write_failed")}
    }
    private fun validateSummary(s:JSONObject){binding(s.getString("scope"));check(s.getString("fingerprint").matches(Regex("[0-9a-f]{64}")));check(s.getInt("pending")>=0 && s.getInt("blocked")>=0 && s.getInt("journal")>=0);s.getBoolean("closed")}
    private fun read():JSONObject {
        if(!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists()){
            check(QueueDirectoryInspection.absentOrEmpty(File(root,"delivery/queues"))){"operator_catalog_recovery_required"}
            check(!File(file.baseFile.path+".new").exists()){ "transition_catalog_unconfirmed" }
            val s=empty();val old=active.read() ?: return s
            val summary=summary(old,true,false);s.put("active",summary);s.getJSONObject("scopes").put(summary.getString("scope"),summary);save(s);return s
        }
        val bytes=file.openRead().use{input->val result=java.io.ByteArrayOutputStream();val b=ByteArray(4096);while(result.size()<=262144){val n=input.read(b,0,minOf(b.size,262145-result.size()));if(n<0)break;result.write(b,0,n)};result.toByteArray()}
        check(bytes.size in 2..262144);val s=JSONObject(String(bytes,Charsets.UTF_8));check(s.getInt("version")==1 && s.getLong("generation")>=0)
        val scopes=s.getJSONObject("scopes");check(scopes.length()<=1000)
        scopes.keys().forEach{k->val value=scopes.getJSONObject(k);validateSummary(value);check(value.getString("scope")==k)}
        if(!s.isNull("active")){val a=s.getJSONObject("active");validateSummary(a);val known=scopes.getJSONObject(a.getString("scope"));check(listOf("scope","fingerprint","closed","pending","blocked","journal").all{known.get(it)==a.get(it)})}
        if(!s.isNull("intent")){val i=s.getJSONObject("intent");UUID.fromString(i.getString("id"));binding(i.getString("target"));check(i.getString("fingerprint").matches(Regex("[0-9a-f]{64}")));check(i.getString("phase") in setOf("intent","stopped","staged"));check(i.getBoolean("preservation_confirmed"))}
        return s
    }
    private fun summary(v:ImportedCredential,required:Boolean,closedBefore:Boolean):JSONObject {
        val directory=AndroidQueueStore.directory(root,v.binding);val db=File(directory,"queue.sqlite3")
        var pending=0;var blocked=0
        if(db.exists())SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READONLY).use{sql->
            sql.rawQuery("SELECT binding FROM scope WHERE id=1",null).use{check(it.moveToFirst() && it.getString(0)==AndroidQueueStore.key(v.binding))}
            sql.rawQuery("SELECT value FROM rows LIMIT 1001",null).use{c->var count=0;while(c.moveToNext()){check(++count<=1000);when(JSONObject(c.getString(0)).getString("state")){"PENDING"->pending++;"BLOCKED"->blocked++;"DELIVERED"->{};else->error("state")}}}
        } else check(!required){"Existing scope database missing; never recreate silently"}
        val journal=File(directory,"sdk-journal");val count=if(File(journal,"callbacks.bin").exists())CallbackJournal(journal,recoverOnOpen=false).use{it.records().size} else 0
        val terminal=File(directory,"event-closed");val closed=closedBefore || terminal.exists() || File(terminal.path+".bak").exists() || File(terminal.path+".new").exists()
        return JSONObject().put("scope",AndroidQueueStore.key(v.binding)).put("fingerprint",fingerprint(v)).put("pending",pending).put("blocked",blocked).put("journal",count).put("closed",closed)
    }
    @Synchronized fun restorable():ImportedCredential? {
        val s=read();check(s.isNull("intent")){"transition_recovery_required"}
        if(s.isNull("active"))return null
        val expected=s.getJSONObject("active");val value=active.read() ?: throw DeliveryFailure("transition_credential_missing")
        check(expected.getString("scope")==AndroidQueueStore.key(value.binding) && expected.getString("fingerprint")==fingerprint(value)){"transition_credential_mismatch"}
        summary(value,true,expected.getBoolean("closed"));return value
    }
    @Synchronized fun held(b:SourceBinding):Boolean=read().getJSONObject("scopes").optJSONObject(AndroidQueueStore.key(b))?.optBoolean("recovery_hold",false) ?: false
    @Synchronized fun closed(b:SourceBinding):Boolean {val s=read().getJSONObject("scopes").optJSONObject(AndroidQueueStore.key(b));return s?.getBoolean("closed")==true || s?.optBoolean("recovery_hold",false)==true}
    @Synchronized fun status():JSONObject {
        val s=read();return JSONObject().put("pending_transition",!s.isNull("intent")).put("scope_count",s.getJSONObject("scopes").length())
            .put("active",s.optJSONObject("active") ?: JSONObject.NULL).put("intent_id",s.optJSONObject("intent")?.getString("id") ?: JSONObject.NULL)
    }
    @Synchronized fun switch(value:ImportedCredential,preservationConfirmed:Boolean,stop:()->Unit):ImportedCredential {
        check(preservationConfirmed){"Confirm preservation before switching"}
        val s=read();val target=AndroidQueueStore.key(value.binding);val digest=fingerprint(value)
        check(s.getJSONObject("scopes").optJSONObject(target)?.optBoolean("recovery_hold",false)!=true){"recovered_scope_readonly_use_new_source"}
        if(s.isNull("intent")) {
            restorable() // Reject stale vault/catalog mismatch before changing either.
            check(s.getJSONObject("scopes").length()<1000 || s.getJSONObject("scopes").has(target))
            s.put("intent",JSONObject().put("id",UUID.randomUUID().toString()).put("target",target).put("fingerprint",digest).put("phase","intent").put("preservation_confirmed",true));save(s)
        } else {val i=s.getJSONObject("intent");check(i.getString("target")==target && i.getString("fingerprint")==digest){"Recover existing transition first"}}
        checkpoint("transition_after_intent");stop();checkpoint("transition_after_stop")
        snapshotPrevious(s);s.getJSONObject("intent").put("phase","stopped");save(s)
        checkpoint("transition_stage_before_save");staged.save(value);s.getJSONObject("intent").put("phase","staged");save(s)
        checkpoint("transition_after_stage");return commit(s)
    }
    private fun snapshotPrevious(s:JSONObject){
        val previous=s.optJSONObject("active") ?: return
        val v=active.read() ?: throw DeliveryFailure("transition_credential_missing")
        // After a crash active may already hold the target. Keep the last confirmed old-scope snapshot.
        if(AndroidQueueStore.key(v.binding)==previous.getString("scope") && fingerprint(v)==previous.getString("fingerprint")){
            val updated=summary(v,true,previous.getBoolean("closed"));s.put("active",updated);s.getJSONObject("scopes").put(updated.getString("scope"),updated)
        }else {val i=s.getJSONObject("intent");check(AndroidQueueStore.key(v.binding)==i.getString("target") && fingerprint(v)==i.getString("fingerprint"))}
    }
    private fun commit(s:JSONObject):ImportedCredential {
        val i=s.getJSONObject("intent");val v=staged.read() ?: throw DeliveryFailure("transition_stage_missing")
        check(AndroidQueueStore.key(v.binding)==i.getString("target") && fingerprint(v)==i.getString("fingerprint")){"Staged credential mismatch"}
        val key=AndroidQueueStore.key(v.binding);val old=s.getJSONObject("scopes").optJSONObject(key)
        if(old!=null)check(File(AndroidQueueStore.directory(root,v.binding),"queue.sqlite3").isFile){"Existing scope missing"}
        AndroidQueueStore(AndroidQueueStore.directory(root,v.binding),v.binding).use{it.usage()}
        val next=summary(v,true,old?.getBoolean("closed") ?: false)
        val planned=JSONObject(s.toString()).put("active",next).put("intent",JSONObject.NULL);planned.getJSONObject("scopes").put(key,next)
        check(planned.toString().toByteArray(Charsets.UTF_8).size<=262144){"Transition catalog capacity reached"}
        checkpoint("transition_after_validate")
        checkpoint("transition_vault_before_save");active.save(v);checkpoint("transition_after_vault")
        s.put("active",next);s.getJSONObject("scopes").put(key,next);s.put("intent",JSONObject.NULL);save(s)
        checkpoint("transition_after_commit");return v
    }
    @Synchronized fun recover(stop:()->Unit):ImportedCredential? {
        val s=read();if(s.isNull("intent")){stop();return restorable()}
        stop();snapshotPrevious(s);save(s);return commit(s)
    }
    @Synchronized fun logout(stop:()->Unit) {
        val s=read();check(s.isNull("intent")){"Recover transition before logout"};stop();snapshotPrevious(s)
        s.put("active",JSONObject.NULL);save(s);active.clear()
    }
}
