package safety.delivery

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import org.json.JSONObject
import safety.sender.*
import java.io.File
import java.util.UUID

/** New private fixtures only; corrupt/failed reads never create or replace source queues. */
object PendingReadChecks {
    private fun tree(root:File)=root.walkTopDown().filter{it.isFile}.associate{it.relativeTo(root).path to RecoveryPaths.hash(it.readBytes())}
    private fun binding()=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
    private fun fill(root:File,b:SourceBinding):File {
        val dir=AndroidQueueStore.directory(root,b)
        AndroidQueueStore(dir,b).use { q->
            repeat(3){val id=UUID.randomUUID();val body=ObservationEnvelope(id,Modality.VIDEO,null,ObservationStatus.MISSING,null).body();q.enqueue(b,id,body,SenderCore.digest(b,id,body))}
            q.transaction{r->r[1]=r[1].copy(state=DeliveryState.BLOCKED,code="event_closed");r[2]=r[2].copy(state=DeliveryState.DELIVERED,attempts=1,receiptId=UUID.randomUUID())}
            q.prepareReconciliation(q.transaction{it.first().requestId})
        }
        return dir
    }
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val parent=File(context.noBackupFilesDir,"delivery-check/pending-read-${UUID.randomUUID()}").apply{mkdirs()}
        fun root()=File(parent,UUID.randomUUID().toString()).apply{mkdirs()}
        var called=false
        val missing=PendingRecordRead.read(false){called=true;emptyList()}
        verify("missing runtime is unavailable and never queries or reports zero",missing.state==PendingReadState.UNAVAILABLE && !called && missing.message.contains("확인할 수 없습니다") && !missing.message.contains("0건"))
        val empty=PendingRecordRead.read(true){emptyList()}
        verify("only successful empty read may report zero",empty.state==PendingReadState.READY && empty.rows.isEmpty() && empty.message.contains("정상 조회") && empty.message.contains("0건"))
        val failure=PendingRecordRead.read(true){throw DeliveryFailure("queue_io_failed")}
        verify("query failure remains unknown and exposes no exception data",failure.state==PendingReadState.FAILED && failure.rows.isEmpty() && failure.message.contains("0건으로 판단하지 않으며") && !failure.message.contains("queue_io_failed"))
        val changedBefore=PendingRecordRead.read(true,{false}){called=true;emptyList()}
        verify("changed scope before query cannot become a successful empty result",changedBefore.state==PendingReadState.CHANGED)
        var current=true;val changedAfter=PendingRecordRead.read(true,{current}){current=false;emptyList()}
        verify("scope transition during query invalidates even an empty result",changedAfter.state==PendingReadState.CHANGED)
        val r=root();val b=binding();val dir=fill(r,b)
        AndroidQueueStore(dir,b).use { q->
            val before=q.transaction{it.toList()};val pending=q.reconciliationSummary().toString()
            val result=PendingRecordRead.read(true){q.transaction{it.toList()}}
            verify("actual SQLite pending and blocked rows selectable but delivered filtered",result.state==PendingReadState.READY && result.rows.size==2 && result.rows.map{it.state}.toSet()==setOf(DeliveryState.PENDING,DeliveryState.BLOCKED))
            verify("read keeps every UUID body digest and pending reconciliation unchanged",q.transaction{it.toList()}==before && q.reconciliationSummary().toString()==pending)
            val late=PendingRecordRead.read(true){q.transaction{rows->rows.toList()}.also{throw IllegalStateException("read interrupted")}}
            verify("failure after reading real rows does not publish partial selectable rows",late.state==PendingReadState.FAILED && late.rows.isEmpty() && q.transaction{it.toList()}==before)
        }
        val q=AndroidQueueStore(dir,b);q.close();val stoppedBefore=tree(r)
        val stopped=PendingRecordRead.read(true){q.transaction{it.toList()}}
        verify("closed native queue failure is not empty and preserves exact files",stopped.state==PendingReadState.FAILED && tree(r)==stoppedBefore)
        AndroidQueueStore(dir,b).use { reopened->verify("explicit later successful reopen still sees two unknown identities",PendingRecordRead.read(true){reopened.transaction{it.toList()}}.rows.size==2)}
        val runtimeRoot=root();val wrapped=object:ContextWrapper(context){override fun getNoBackupFilesDir()=runtimeRoot;override fun getApplicationContext():Context=this}
        val runtime=AndroidDeliveryRuntime(wrapped,binding(),LocalEndpoint("http://127.0.0.1:18888"));runtime.stop()
        val runtimeBefore=tree(runtimeRoot)
        verify("stopped real runtime rejects row reads instead of returning no rows",PendingRecordRead.read(true){runtime.rowsForChecks()}.state==PendingReadState.FAILED && tree(runtimeRoot)==runtimeBefore)
        val mixed=root();val good=binding();fill(mixed,good);val bad=binding();val badDir=AndroidQueueStore.directory(mixed,bad).apply{mkdirs()}
        File(badDir,"queue.sqlite3").writeBytes(ByteArray(512){7});File(badDir,"owner.lock").writeBytes(byteArrayOf())
        val mixedBefore=tree(mixed);val diagnosis=OperatorRecovery(mixed).diagnose();val scopes=diagnosis.getJSONArray("scopes")
        val valid=(0 until scopes.length()).map{scopes.getJSONObject(it)}.single{it.getString("scope")==AndroidQueueStore.key(good)}
        val invalid=(0 until scopes.length()).map{scopes.getJSONObject(it)}.single{it.getString("scope")==AndroidQueueStore.key(bad)}
        verify("mixed scope diagnosis remains incomplete while valid scope counts stay visible",!diagnosis.getBoolean("complete") && valid.getInt("unconfirmed")==2 && !invalid.getBoolean("queue_available"))
        verify("corrupt scope counts null not zero and all source files stay exact",invalid.isNull("total") && invalid.isNull("unconfirmed") && tree(mixed)==mixedBefore)
        verify("repeated partial diagnosis stays unknown and does not create recovery plans",OperatorRecovery(mixed).diagnose().toString()==diagnosis.toString() && tree(mixed)==mixedBefore && !File(mixed,"delivery/operator-recovery-v038").exists())
        val absent=root();verify("genuinely absent queue directory can be empty without new files",QueueDirectoryInspection.absentOrEmpty(File(absent,"queues")) && tree(absent).isEmpty())
        val path=File(absent,"queue-dir").apply{mkdir()};verify("successfully enumerated empty directory can be empty",QueueDirectoryInspection.absentOrEmpty(path))
        File(path,"retained").writeText("synthetic evidence");verify("nonempty directory cannot be inferred empty",!QueueDirectoryInspection.absentOrEmpty(path))
        val regular=File(absent,"not-a-directory").apply{writeText("preserve")};val regularBefore=tree(absent)
        verify("invalid queue directory fails instead of treating listFiles null as empty",runCatching{QueueDirectoryInspection.absentOrEmpty(regular)}.isFailure && tree(absent)==regularBefore)
        val denied=File(absent,"no-permission").apply{mkdir()};File(denied,"preserved").writeText("private fixture")
        Os.chmod(denied.path,0)
        try{verify("access-denied enumeration fails instead of reporting zero",runCatching{QueueDirectoryInspection.absentOrEmpty(denied)}.isFailure)}finally{Os.chmod(denied.path,448)}
        val invalidCatalog=root();File(invalidCatalog,"delivery").mkdir();File(invalidCatalog,"delivery/queues").writeText("invalid preserved queue path")
        val invalidBefore=tree(invalidCatalog)
        verify("history cannot infer empty catalog from unreadable queue path",runCatching{StoredHistory(invalidCatalog).list()}.isFailure && tree(invalidCatalog)==invalidBefore)
        verify("operator diagnosis cannot mark invalid root complete zero",runCatching{OperatorRecovery(invalidCatalog).diagnose()}.isFailure && tree(invalidCatalog)==invalidBefore)
        val wrappedInvalid=object:ContextWrapper(context){override fun getNoBackupFilesDir()=invalidCatalog;override fun getApplicationContext():Context=this}
        verify("runtime restore refuses invalid queue root without rebuilding catalog",runCatching{ScopeTransition(wrappedInvalid).restorable()}.isFailure && tree(invalidCatalog)==invalidBefore)
    }
    fun prepareRestart(context:Context,verify:(String,Boolean)->Unit){
        val relative="delivery-check/pending-restart-${UUID.randomUUID()}";val root=File(context.noBackupFilesDir,relative).apply{mkdirs()}
        val good=binding();fill(root,good);val bad=binding();val dir=AndroidQueueStore.directory(root,bad).apply{mkdirs()};File(dir,"queue.sqlite3").writeBytes(ByteArray(512){8});File(dir,"owner.lock").writeBytes(byteArrayOf())
        val before=tree(root);val d=OperatorRecovery(root).diagnose()
        verify("restart fixture is partial with original good and corrupt queues",!d.getBoolean("complete") && d.getJSONArray("scopes").length()==2 && tree(root)==before)
        val marker=File(context.noBackupFilesDir,"delivery-check/pending-restart-v044.json");check(marker.createNewFile())
        marker.writeText(JSONObject().put("relative",relative).put("good",AndroidQueueStore.key(good)).put("files",JSONObject(before)).put("diagnosis",d).toString())
    }
    fun verifyRestart(context:Context,verify:(String,Boolean)->Unit){
        val saved=JSONObject(File(context.noBackupFilesDir,"delivery-check/pending-restart-v044.json").readText());val relative=saved.getString("relative")
        check(relative=="delivery-check/pending-restart-${UUID.fromString(relative.removePrefix("delivery-check/pending-restart-"))}")
        val root=File(context.noBackupFilesDir,relative);val hashes=saved.getJSONObject("files");val expected=hashes.keys().asSequence().associateWith{hashes.getString(it)}
        val d=OperatorRecovery(root).diagnose();verify("after process restart partial queues remain unknown with original SHA256",!d.getBoolean("complete") && tree(root)==expected)
        verify("after process restart diagnosis and pending identity remain identical",d.toString()==saved.getJSONObject("diagnosis").toString() && StoredHistory(root).inspectExisting(saved.getString("good")).getInt("unconfirmed")==2)
        verify("retry diagnosis creates no new queue or automatic repair",OperatorRecovery(root).diagnose().toString()==d.toString() && tree(root)==expected)
    }
    fun uiFixture(context:Context,mode:String){
        check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        if(mode=="stopped"){AndroidDeliveryHub.current()!!.stop();return}
        if(mode=="failed"){
            val runtime=AndroidDeliveryHub.current()!!;val dir=AndroidQueueStore.directory(context.noBackupFilesDir,runtime.binding);val db=File(dir,"queue.sqlite3")
            val backup=File(context.noBackupFilesDir,"delivery-check/ui-before-injected-corruption.sqlite3");check(!backup.exists());db.copyTo(backup)
            SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READWRITE).use{sql->sql.execSQL("INSERT INTO rows(seq,request_id,value) VALUES(1,?,?)",arrayOf(UUID.randomUUID().toString(),"{\"synthetic_corruption\":true}"))}
            return
        }
        check(AndroidDeliveryHub.current()==null)
        val b=binding();val cfg=JSONObject().put("version",1).put("local_test_only",true).put("event_id",b.eventId.toString()).put("source_id",b.sourceId.toString()).put("modality","video").put("token","sd1.${UUID.randomUUID()}."+"z".repeat(43)).toString().toByteArray()
        try{AndroidDeliveryHub.importCredential(context,cfg,preservationConfirmed=true)}finally{cfg.fill(0)}
    }
}
