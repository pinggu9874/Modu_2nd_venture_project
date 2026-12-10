package safety.delivery

import android.content.Context
import org.json.JSONObject
import safety.sender.*
import java.io.File
import java.util.UUID

object OperatorRecoveryChecks {
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val root=File(context.noBackupFilesDir,"delivery-check/operator-unit-${UUID.randomUUID()}").apply{mkdirs()}
        val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO);val key=AndroidQueueStore.key(b);val dir=AndroidQueueStore.directory(root,b)
        val id=UUID.randomUUID();val body=ObservationEnvelope(id,Modality.VIDEO,null,ObservationStatus.MISSING,null).body();var query=""
        AndroidQueueStore(dir,b).use{it.enqueue(b,id,body,SenderCore.digest(b,id,body));query=it.prepareReconciliation(id).first.toString()}
        val catalog=File(root,"delivery/scope-catalog-v034.json");catalog.writeText("broken catalog, preserve me")
        val vault=File(root,"delivery/credential.enc");vault.writeBytes(byteArrayOf(1,2,3,4));File(vault.path+".bak").writeBytes(byteArrayOf(9,8,7))
        val originals=root.walkTopDown().filter{it.isFile}.associate{it.relativeTo(root).path to RecoveryPaths.hash(it.readBytes())}
        fun unchanged()=originals.all{(p,h)->File(root,p).isFile && RecoveryPaths.hash(File(root,p).readBytes())==h}
        verify("recovery requires explicit operator preservation confirmation",runCatching{OperatorRecovery(root).prepare(false)}.isFailure && RecoveryPaths.status(root).getString("phase")=="none")
        val plan=OperatorRecovery(root).prepare(true);val pid=plan.getString("plan")
        verify("corrupt catalog and vault remain unchanged during inspection",unchanged() && plan.getJSONArray("scopes").length()==1)
        verify("preparation freezes ordinary history and runtime restore",RecoveryPaths.status(root).getString("phase")=="pending" && runCatching{StoredHistory(root).list()}.isFailure && runCatching{RecoveryPaths.requireReady(root)}.isFailure)
        verify("pre-commit failure leaves old files and pending barrier",runCatching{OperatorRecovery(root){if(it=="recovery_after_catalog")error("injected")}.commit(pid,true)}.isFailure && unchanged() && RecoveryPaths.status(root).getString("phase")=="pending")
        val result=OperatorRecovery(root).commit(pid,true);val records=StoredHistory(root).snapshot(key)
        verify("same plan completes after recovery object restart",result.getString("phase")=="complete" && unchanged())
        verify("original pending query and unconfirmed digest retained",records.getInt("unconfirmed")==1 && records.getJSONObject("pending_identity").getString("query_id")==query && records.getJSONArray("rows").getJSONObject(0).getString("digest")==SenderCore.digest(b,id,body))
        val scopes=StoredHistory(root).list().getJSONArray("scopes")
        verify("recovered source inactive and held against collection",!scopes.getJSONObject(0).getBoolean("active") && scopes.getJSONObject(0).getBoolean("recovery_hold"))
        verify("device token is not silently restored",!File(RecoveryPaths.controlDirectory(root),"credential.enc").exists() && vault.readBytes().contentEquals(byteArrayOf(1,2,3,4)))
        verify("duplicate commit is idempotent",OperatorRecovery(root).commit(pid,true).getBoolean("already_committed") && RecoveryPaths.generations(root.canonicalFile).size==1)
        val second=OperatorRecovery(root).prepare(true);val secondId=second.getString("plan")
        val added=File(dir,"test-preserved-extra");added.writeText("concurrent change")
        verify("stale plan rejects changed source without overwrite",runCatching{OperatorRecovery(root).commit(secondId,true)}.isFailure && unchanged() && added.readText()=="concurrent change")
        val refreshed=OperatorRecovery(root).prepare(true).getString("plan")
        verify("failure after atomic commit remains committed",runCatching{OperatorRecovery(root){if(it=="recovery_after_commit")error("injected")}.commit(refreshed,true)}.isFailure && RecoveryPaths.status(root).getString("phase")=="complete")
        verify("post-commit retry does not create duplicate generation",OperatorRecovery(root).commit(refreshed,true).getBoolean("already_committed") && RecoveryPaths.generations(root.canonicalFile).size==2 && unchanged())
        val corrupt=File(context.noBackupFilesDir,"delivery-check/operator-corrupt-${UUID.randomUUID()}");val bad=File(AndroidQueueStore.directory(corrupt,b),"queue.sqlite3");bad.parentFile!!.mkdirs();bad.writeBytes(ByteArray(512){7});File(bad.parentFile,"owner.lock").writeBytes(byteArrayOf())
        verify("corrupt queue blocks recovery and retains all bytes",runCatching{OperatorRecovery(corrupt).prepare(true)}.isFailure && bad.readBytes().contentEquals(ByteArray(512){7}) && RecoveryPaths.status(corrupt).getString("phase")=="pending")
        val missing=File(context.noBackupFilesDir,"delivery-check/operator-missing-${UUID.randomUUID()}");AndroidQueueStore.directory(missing,b).mkdirs()
        verify("missing queue is not recreated by recovery",runCatching{OperatorRecovery(missing).prepare(true)}.isFailure && !File(AndroidQueueStore.directory(missing,b),"queue.sqlite3").exists())
        val crash=File(context.noBackupFilesDir,"delivery-check/operator-freeze-${UUID.randomUUID()}").apply{mkdirs()}
        verify("failure immediately after durable freeze blocks restart",runCatching{OperatorRecovery(crash){if(it=="recovery_after_freeze")error("injected")}.prepare(true)}.isFailure && runCatching{RecoveryPaths.requireReady(crash)}.isFailure)
        val cp=OperatorRecovery(crash).prepare(true);verify("empty interrupted recovery can explicitly complete",OperatorRecovery(crash).commit(cp.getString("plan"),true).getString("phase")=="complete")
    }
}
