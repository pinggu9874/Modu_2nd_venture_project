package safety.delivery
import android.content.Context
import org.json.JSONObject
import safety.sender.*
import safety.capture.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

object TransitionChecks {
    private var previousRuntime:AndroidDeliveryRuntime?=null
    private fun value()=ImportedCredential.parse(JSONObject().put("version",1).put("local_test_only",true).put("event_id",UUID.randomUUID().toString()).put("source_id",UUID.randomUUID().toString()).put("modality","video").put("token","sd1."+UUID.randomUUID()+"."+"T".repeat(43)).toString().toByteArray())
    private fun hash(f:File)=MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun seed(root:File,v:ImportedCredential):JSONObject {
        val d=AndroidQueueStore.directory(root,v.binding)
        AndroidQueueStore(d,v.binding).use{s->repeat(2){val e=ObservationEnvelope(UUID.randomUUID(),Modality.VIDEO,null,ObservationStatus.MISSING,null);s.enqueue(v.binding,e.requestId,e.body(),SenderCore.digest(v.binding,e.requestId,e.body()))};s.transaction{it[1]=it[1].copy(state=DeliveryState.BLOCKED,code="event_closed")}}
        CallbackJournal(File(d,"sdk-journal")).use{j->val id=UUID.randomUUID();j.begin(id);j.cancel(id)}
        File(d,"event-closed").writeText("closed-v031")
        return JSONObject().put("event",v.binding.eventId.toString()).put("source",v.binding.sourceId.toString()).put("queue",hash(File(d,"queue.sqlite3"))).put("journal",hash(File(d,"sdk-journal/callbacks.bin"))).put("closed",hash(File(d,"event-closed")))
    }
    private fun unchanged(root:File,p:JSONObject):Boolean {
        val b=SourceBinding(UUID.fromString(p.getString("event")),UUID.fromString(p.getString("source")),Modality.VIDEO);val d=AndroidQueueStore.directory(root,b)
        return hash(File(d,"queue.sqlite3"))==p.getString("queue") && hash(File(d,"sdk-journal/callbacks.bin"))==p.getString("journal") && hash(File(d,"event-closed"))==p.getString("closed")
    }
    fun run(context:Context,verify:(String,Boolean)->Unit){
        run {
            val ns="legacy-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val a=value()
            CredentialVault(context,root,"credential",ns).save(a);val before=seed(root,a);val m=ScopeTransition(context,root,ns)
            verify("legacy credential bootstraps catalog without moving old records",m.restorable()?.binding==a.binding && unchanged(root,before))
            verify("legacy closed marker is retained in catalog",m.closed(a.binding))
        }
        for(point in listOf("transition_after_intent","transition_after_stop","transition_stage_before_save","transition_after_stage","transition_after_validate","transition_vault_before_save","transition_after_vault","transition_after_commit")){
            val namespace="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$namespace")
            var fault="";val manager=ScopeTransition(context,root,namespace){if(it==fault)throw DeliveryFailure("injected_transition_failure")}
            val a=value();val b=value();manager.switch(a,true){};val before=seed(root,a);fault=point
            verify("$point failure is surfaced",runCatching{manager.switch(b,true){}}.isFailure)
            verify("$point preserves old pending blocked journal and closed bytes",unchanged(root,before))
            val restarted=ScopeTransition(context,root,namespace)
            if(point=="transition_after_commit")verify("committed transition restores only matching new credential",restarted.restorable()?.binding==b.binding)
            else verify("$point refuses automatic old or new runtime restoration",runCatching{restarted.restorable()}.isFailure)
            if(point in listOf("transition_after_intent","transition_after_stop","transition_stage_before_save")){
                verify("$point stale stage cannot be mistaken for target",runCatching{restarted.recover{}}.isFailure)
                restarted.switch(b,true){}
            }else restarted.recover{}
            verify("$point explicit recovery selects correct target",restarted.restorable()?.binding==b.binding)
            verify("$point recovery preserves old unconfirmed bytes",unchanged(root,before))
            verify("$point retains old event tombstone",restarted.closed(a.binding))
            val catalog=File(root,"delivery/scope-catalog-v034.json");val committed=hash(catalog);restarted.recover{}
            verify("$point repeated recovery is idempotent",hash(catalog)==committed)
        }
        run {
            val ns="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns);val a=value();val b=value()
            m.switch(a,true){};val before=seed(root,a);val vault=hash(File(root,"delivery/credential.enc"))
            verify("preservation consent is required before switching",runCatching{m.switch(b,false){}}.isFailure && m.restorable()?.binding==a.binding)
            verify("stop timeout injection blocks transition",runCatching{m.switch(b,true){throw DeliveryFailure("stop_unconfirmed")}}.isFailure)
            verify("stop failure never promotes credential or changes old records",vault==hash(File(root,"delivery/credential.enc")) && unchanged(root,before))
            verify("stop failure is durable across coordinator restart",runCatching{ScopeTransition(context,root,ns).restorable()}.isFailure)
            verify("another target cannot replace unresolved transition",runCatching{m.switch(value(),true){}}.isFailure)
            m.switch(b,true){};verify("retry after confirmed stop recovers",m.restorable()?.binding==b.binding && unchanged(root,before))
        }
        run {
            val ns="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns);val a=value();val b=value();m.switch(a,true){};val before=seed(root,a)
            val corrupt=File(AndroidQueueStore.directory(root,b.binding),"queue.sqlite3");corrupt.parentFile!!.mkdirs();corrupt.writeText("corrupt fixture database")
            val bytes=hash(corrupt)
            verify("corrupt target store rejects promotion",runCatching{m.switch(b,true){}}.isFailure)
            verify("corrupt target and old data are retained",hash(corrupt)==bytes && unchanged(root,before))
            verify("corrupt target remains blocked after reopen",runCatching{ScopeTransition(context,root,ns).recover{}}.isFailure)
        }
        run {
            val ns="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns);val a=value();m.switch(a,true){};val before=seed(root,a)
            CredentialVault(context,root,"credential",ns).save(value())
            verify("vault catalog mismatch refuses restoration",runCatching{m.restorable()}.isFailure)
            verify("mismatch does not discard original data",unchanged(root,before))
        }
        run {
            val ns="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns);val a=value();m.switch(a,true){};val before=seed(root,a)
            val catalog=File(root,"delivery/scope-catalog-v034.json");catalog.writeText("broken catalog");val hash=hash(catalog)
            verify("damaged catalog is not silently recreated",runCatching{m.restorable()}.isFailure && hash(catalog)==hash && unchanged(root,before))
        }
        run {
            val ns="test-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns);val a=value();m.switch(a,true){};val before=seed(root,a)
            val catalog=File(root,"delivery/scope-catalog-v034.json");val s=JSONObject(catalog.readText());s.getJSONObject("scopes").getJSONObject(AndroidQueueStore.key(a.binding)).put("fingerprint","0".repeat(64));catalog.writeText(s.toString());val bytes=hash(catalog)
            verify("active and catalog scope disagreement fails closed",runCatching{m.restorable()}.isFailure && hash(catalog)==bytes && unchanged(root,before))
        }
    }
    fun prepareRestart(context:Context,verify:(String,Boolean)->Unit){
        val ns="restart-"+UUID.randomUUID();val root=File(context.noBackupFilesDir,"transition-unit/$ns");var fail=false
        val m=ScopeTransition(context,root,ns){if(fail && it=="transition_after_vault")throw DeliveryFailure("injected_transition_failure")}
        val a=value();val b=value();m.switch(a,true){};val before=seed(root,a);fail=true
        verify("restart fixture interrupts after vault before catalog commit",runCatching{m.switch(b,true){}}.isFailure)
        val pointer=JSONObject().put("namespace",ns).put("before",before).put("target_event",b.binding.eventId.toString()).put("target_source",b.binding.sourceId.toString())
        File(context.noBackupFilesDir,"transition-restart-pointer.json").writeText(pointer.toString())
    }
    fun recoverRestart(context:Context,verify:(String,Boolean)->Unit){
        val p=JSONObject(File(context.noBackupFilesDir,"transition-restart-pointer.json").readText());val ns=p.getString("namespace");check(ns.matches(Regex("restart-[a-f0-9-]{36}")))
        val root=File(context.noBackupFilesDir,"transition-unit/$ns");val m=ScopeTransition(context,root,ns)
        verify("actual process restart leaves incomplete transition blocked",runCatching{m.restorable()}.isFailure)
        verify("actual process restart preserves previous unconfirmed data",unchanged(root,p.getJSONObject("before")))
        val v=m.recover{}!!
        verify("explicit post-restart recovery selects exact staged scope",v.binding.eventId.toString()==p.getString("target_event") && v.binding.sourceId.toString()==p.getString("target_source"))
        verify("post-restart recovery leaves previous data unchanged",unchanged(root,p.getJSONObject("before")))
    }
    fun snapshotPrevious(context:Context,verify:(String,Boolean)->Unit){
        val r=AndroidDeliveryHub.current()!!;previousRuntime=r;val b=r.binding;AndroidDeliveryHub.closeForProcess();val d=AndroidQueueStore.directory(context.noBackupFilesDir,b)
        val p=JSONObject().put("event",b.eventId.toString()).put("source",b.sourceId.toString()).put("queue",hash(File(d,"queue.sqlite3"))).put("journal",hash(File(d,"sdk-journal/callbacks.bin"))).put("closed",hash(File(d,"event-closed")))
        File(context.noBackupFilesDir,"transition-previous-pointer.json").writeText(p.toString());verify("previous real runtime stopped before switch",AndroidDeliveryHub.current()==null)
    }
    fun assertPrevious(context:Context,verify:(String,Boolean)->Unit){
        val p=JSONObject(File(context.noBackupFilesDir,"transition-previous-pointer.json").readText());verify("real event switch preserves previous database journal tombstone bytes",unchanged(context.noBackupFilesDir,p))
        val r=AndroidDeliveryHub.current()!!;verify("new event starts with an independent empty paused queue",r.binding.eventId.toString()!=p.getString("event") && r.rowsForChecks().isEmpty() && !r.view().running && !r.canCollect())
        previousRuntime?.let{old->verify("old runtime cannot commit late collection after switch",!old.active.get() && runCatching{old.capture(listOf(CaptureRecord.mediaFixture(UUID.randomUUID(),MediaKind.VIDEO,true,null,CaptureClock.Unknown).toJson()))}.isFailure)}
    }
}
