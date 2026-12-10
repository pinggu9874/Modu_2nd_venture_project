package safety.delivery

import android.content.Context
import org.json.JSONObject
import safety.sender.*
import java.io.File
import java.util.UUID

/** Native synthetic failure injection only. Never uses the production queue/audit paths. */
object RecoveryResilienceChecks {
    private const val M=StorageCapacity.MIB
    private fun hashes(root:File)=root.walkTopDown().filter{it.isFile}.associate{it.relativeTo(root).invariantSeparatorsPath to RecoveryPaths.hash(it.readBytes())}
    private fun unchanged(root:File,before:Map<String,String>)=before.all{(name,hash)->File(root,name).isFile && RecoveryPaths.hash(File(root,name).readBytes())==hash}
    private fun audit(generation:Any=0,blocks:Any=0,resumes:Any=0)=JSONObject().put("version",1).put("generation",generation).put("blocks",blocks).put("resumes",resumes).put("reason","user_review_required").toString()
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val base=File(context.noBackupFilesDir,"recovery-resilience-${UUID.randomUUID()}").apply{mkdirs()}.canonicalFile
        fun root()=File(base,UUID.randomUUID().toString()).apply{mkdirs()}
        fun guard(root:File,free:()->Long={1024*M})=StorageCapacity(root,File(root,"audit.json"),free)
        fun fixture(root:File):SourceBinding {
            val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
            val id=UUID.randomUUID();val body=ObservationEnvelope(id,Modality.VIDEO,null,ObservationStatus.MISSING,null).body()
            AndroidQueueStore(AndroidQueueStore.directory(root,b),b).use{it.enqueue(b,id,body,SenderCore.digest(b,id,body))}
            File(root,"delivery/credential.enc").writeBytes(byteArrayOf(1,7,3,9));return b
        }
        val corruptAudits=listOf("truncated","backup_only","new_only","backup_with_main","new_with_main","counter_mismatch","negative","overflow","exhausted","fractional","string_counter")
        for(kind in corruptAudits){
            val root=root();val file=File(root,"audit.json")
            when(kind){
                "truncated"->file.writeText("{broken")
                "backup_only"->File(file.path+".bak").writeText(audit())
                "new_only"->File(file.path+".new").writeText(audit())
                "backup_with_main"->{file.writeText(audit());File(file.path+".bak").writeText(audit())}
                "new_with_main"->{file.writeText(audit());File(file.path+".new").writeText(audit())}
                "counter_mismatch"->file.writeText(audit(7,2,3))
                "negative"->file.writeText(audit(-1,0,0))
                "overflow"->file.writeText(audit(0,Long.MAX_VALUE,1))
                "exhausted"->file.writeText(audit(Long.MAX_VALUE,Long.MAX_VALUE,0))
                "fractional"->file.writeText(audit(1.5,1,0))
                "string_counter"->file.writeText(audit("1",1,0))
            }
            val before=hashes(root);val g=guard(root);val id=UUID.randomUUID().toString()
            verify("$kind audit blocks ordinary admission without changing bytes",!g.refresh().collectionAllowed && g.snapshot().level=="BLOCKED" && unchanged(root,before))
            g.pauseForOperatorRecovery();g.requireRecoverySpace()
            verify("$kind independent preparation does not append audit or alter backups",hashes(root)==before)
            verify("$kind audit recovery needs explicit operator consent",runCatching{g.recoverAuditByUser(false,id)}.isFailure && hashes(root)==before)
            val result=g.recoverAuditByUser(true,id)
            verify("$kind creates healthy new audit while preserving originals",result.getString("phase")=="complete" && unchanged(root,before) && !g.snapshot().collectionAllowed)
            val restarted=guard(root);val all=hashes(root);restarted.requireMaintenanceSpace()
            verify("$kind restart is paused and old audit remains intact",!restarted.refresh().collectionAllowed && unchanged(root,all))
            verify("$kind same plan audit repair is idempotent",restarted.recoverAuditByUser(true,id).getBoolean("already_committed") && hashes(root)==all)
        }
        for(point in listOf("capacity_recovery_after_freeze","capacity_recovery_after_plan","capacity_recovery_after_audit","capacity_recovery_before_commit","capacity_recovery_after_commit")){
            val root=root();File(root,"audit.json").writeText("broken audit");val before=hashes(root);val id=UUID.randomUUID().toString()
            verify("$point injected failure is surfaced and original bytes retained",runCatching{guard(root).recoverAuditByUser(true,id){if(it==point)error("synthetic checkpoint")}}.isFailure && unchanged(root,before))
            val afterFailure=hashes(root);val restarted=guard(root)
            verify("$point restart never automatically resumes collection",!restarted.refresh().collectionAllowed && unchanged(root,afterFailure))
            restarted.recoverAuditByUser(true,id)
            verify("$point explicit retry preserves every interrupted file",unchanged(root,afterFailure) && !guard(root).refresh().collectionAllowed)
        }
        run {
            val root=root();File(root,"audit.json").writeText("broken");val before=hashes(root);var free=32*M
            val g=guard(root){free};val id=UUID.randomUUID().toString()
            verify("independent recovery still refuses low free space without files",runCatching{g.recoverAuditByUser(true,id)}.isFailure && hashes(root)==before)
            free=1024*M;g.recoverAuditByUser(true,id);verify("restored free space needs explicit repair and stays paused",!g.snapshot().collectionAllowed && unchanged(root,before))
        }
        run {
            val root=root();File(root,"audit.json").writeText("broken");val before=hashes(root)
            val g=StorageCapacity(root,File(root,"audit.json"),{error("synthetic statfs failure")})
            verify("unknown independent space measurement cannot repair audit",runCatching{g.recoverAuditByUser(true,UUID.randomUUID().toString())}.isFailure && hashes(root)==before)
        }
        run {
            val root=root();File(root,"audit.json").writeText("broken");val g=guard(root);val id=UUID.randomUUID().toString()
            g.recoverAuditByUser(true,id);val epoch=File(root,"audit.json-recovery-v040/000001/commit.json");epoch.writeText("damaged newest marker")
            val before=hashes(root);val reopened=guard(root)
            verify("damaged newest audit marker never falls back to legacy audit",reopened.refresh().level=="BLOCKED" && unchanged(root,before))
            reopened.recoverAuditByUser(true,UUID.randomUUID().toString())
            verify("damaged newest audit marker explicitly recovers to later epoch",unchanged(root,before) && !guard(root).refresh().collectionAllowed)
        }
        run {
            val root=root();File(root,"audit.json").writeText(audit());guard(root).recoverAuditByUser(true,UUID.randomUUID().toString())
            check(File(root,"audit.json-recovery-v040").renameTo(File(root,"synthetic-displaced-audits")));val before=hashes(root)
            val reopened=guard(root);verify("missing whole audit generation directory never falls back to healthy legacy audit",reopened.refresh().level=="BLOCKED" && unchanged(root,before))
            reopened.recoverAuditByUser(true,UUID.randomUUID().toString());verify("missing audit directory can be explicitly rebuilt without overwriting displaced fixture",unchanged(root,before) && !guard(root).refresh().collectionAllowed)
        }
        for(kind in listOf("truncated_commit","invalid_controls_uuid","controls_absent","generation_gap","catalog_missing","catalog_truncated","catalog_backup","catalog_new","catalog_invalid_shape")){
            val root=root();val b=fixture(root);val first=OperatorRecovery(root).prepare(true);OperatorRecovery(root).commit(first.getString("plan"),true)
            var g=RecoveryPaths.generations(root).last();var marker=File(g,"commit.json")
            when(kind){
                "truncated_commit"->marker.writeText("{torn")
                "invalid_controls_uuid"->{val j=JSONObject(marker.readText());j.put("controls","controls-invalid");marker.writeText(j.toString())}
                "controls_absent"->{val controls=RecoveryPaths.committedDirectory(root,g);check(controls.renameTo(File(root,"synthetic-displaced-controls")))}
                "generation_gap"->{val moved=File(g.parentFile,"000003");check(g.renameTo(moved));g=moved;marker=File(g,"commit.json");val j=JSONObject(marker.readText()).put("generation","000003").put("version",1);marker.writeText(j.toString())}
                else->{val catalog=File(RecoveryPaths.committedDirectory(root,g),"scope-catalog-v034.json");when(kind){
                    "catalog_missing"->check(catalog.renameTo(File(root,"synthetic-preserved-catalog")))
                    "catalog_truncated"->catalog.writeText("{broken-catalog")
                    "catalog_backup"->catalog.copyTo(File(catalog.path+".bak"))
                    "catalog_new"->catalog.copyTo(File(catalog.path+".new"))
                    "catalog_invalid_shape"->catalog.writeText(JSONObject(catalog.readText()).put("generation","1").toString())
                }}
            }
            // Baseline is after deliberately damaging only this synthetic fixture.
            val before=hashes(root)
            verify("$kind prevents ordinary restore without fallback",runCatching{RecoveryPaths.requireReady(root)}.isFailure && unchanged(root,before))
            verify("$kind old plan retry cannot report damaged controls as already committed",runCatching{OperatorRecovery(root).commit(first.getString("plan"),true)}.isFailure && unchanged(root,before))
            val plan=OperatorRecovery(root).prepare(true);val result=OperatorRecovery(root).commit(plan.getString("plan"),true)
            val recovered=StoredHistory(root).snapshot(AndroidQueueStore.key(b));val controls=RecoveryPaths.controlDirectory(root)
            verify("$kind explicit recovery retains original queue and management bytes",result.getString("phase")=="complete" && unchanged(root,before) && recovered.getInt("unconfirmed")==1)
            val scopes=StoredHistory(root).list().getJSONArray("scopes");val catalog=JSONObject(File(controls,"scope-catalog-v034.json").readText())
            verify("$kind newly recovered catalog has no active token or collection",catalog.isNull("active") && scopes.getJSONObject(0).getBoolean("recovery_hold") && !File(controls,"credential.enc").exists())
        }
        run {
            val root=root();fixture(root);val plan=OperatorRecovery(root).prepare(true);OperatorRecovery(root).commit(plan.getString("plan"),true)
            val controls=RecoveryPaths.controlDirectory(root);val catalog=File(controls,"scope-catalog-v034.json")
            catalog.writeText(JSONObject(catalog.readText()).put("generation",1).toString())
            verify("legitimate catalog updates need current shape validation rather than initial hash equality",runCatching{RecoveryPaths.requireReady(root)}.isSuccess && StoredHistory(root).list().getInt("total")==1)
        }
        for(point in listOf("recovery_after_freeze","recovery_after_plan","recovery_after_catalog","recovery_before_commit","recovery_after_commit")){
            val root=root();fixture(root);val before=hashes(root)
            val failed=runCatching {
                val recovery=OperatorRecovery(root){if(it==point)error("synthetic checkpoint")}
                val plan=recovery.prepare(true);recovery.commit(plan.getString("plan"),true)
            }
            verify("$point operator checkpoint failure preserves all original bytes",failed.isFailure && unchanged(root,before))
            val interrupted=hashes(root)
            if(point!="recovery_after_commit")verify("$point uncommitted generation blocks runtime restart",runCatching{RecoveryPaths.requireReady(root)}.isFailure)
            val retry=OperatorRecovery(root).prepare(true);OperatorRecovery(root).commit(retry.getString("plan"),true)
            verify("$point fresh explicit plan after restart preserves interrupted files",unchanged(root,interrupted) && RecoveryPaths.status(root).getString("phase")=="complete")
        }
        run {
            val root=root();fixture(root);val initial=OperatorRecovery(root).prepare(true);OperatorRecovery(root).commit(initial.getString("plan"),true)
            check(File(root,"delivery/operator-recovery-v038").renameTo(File(root,"synthetic-displaced-generations")));val before=hashes(root)
            verify("missing whole management generation directory cannot restore legacy token",runCatching{RecoveryPaths.requireReady(root)}.isFailure && unchanged(root,before))
            val retry=OperatorRecovery(root).prepare(true);OperatorRecovery(root).commit(retry.getString("plan"),true)
            verify("whole management directory loss explicitly repairs without legacy activation",unchanged(root,before) && !File(RecoveryPaths.controlDirectory(root),"credential.enc").exists())
        }
        run {
            val root=root();val b=fixture(root);val before=hashes(root);val plan=OperatorRecovery(root).prepare(true)
            val late=File(AndroidQueueStore.directory(root,b),"synthetic-late-source")
            val attempt=runCatching{OperatorRecovery(root){if(it=="recovery_before_commit")late.writeText("preserve final-boundary change")}.commit(plan.getString("plan"),true)}
            verify("final checkpoint source change rejects commit and retains both old and new bytes",attempt.isFailure && unchanged(root,before) && late.readText()=="preserve final-boundary change" && runCatching{RecoveryPaths.requireReady(root)}.isFailure)
        }
        run {
            val root=root();fixture(root);File(root,"audit.json").writeText("broken audit");val before=hashes(root)
            val plan=OperatorRecovery(root).prepare(true);val id=plan.getString("plan");guard(root).recoverAuditByUser(true,id)
            verify("audit committed then control commit failure remains recoverable",runCatching{OperatorRecovery(root){if(it=="recovery_before_commit")error("synthetic stop")}.commit(id,true)}.isFailure && runCatching{RecoveryPaths.requireReady(root)}.isFailure && unchanged(root,before))
            val restart=guard(root);verify("combined restart keeps audit healthy but collection paused",!restart.refresh().collectionAllowed && restart.recoverAuditByUser(true,id).getBoolean("already_committed"))
            OperatorRecovery(root).commit(id,true);verify("same operator plan completes after combined restart",RecoveryPaths.status(root).getString("phase")=="complete" && unchanged(root,before))
        }
        run {
            val root=root();val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO);val dir=AndroidQueueStore.directory(root,b).apply{mkdirs()}
            File(dir,"queue.sqlite3").writeBytes(ByteArray(512){7});File(dir,"owner.lock").writeBytes(byteArrayOf());val before=hashes(root)
            val diagnostic=OperatorRecovery(root).diagnose().getJSONArray("scopes").getJSONObject(0)
            verify("corrupt queue read-only diagnosis never treats missing counts as zero",!diagnostic.getBoolean("queue_available") && diagnostic.isNull("total") && unchanged(root,before))
            verify("corrupt queue cannot be bypassed by operator confirmation",runCatching{OperatorRecovery(root).prepare(true)}.isFailure && unchanged(root,before) && runCatching{RecoveryPaths.requireReady(root)}.isFailure)
        }
    }
}
