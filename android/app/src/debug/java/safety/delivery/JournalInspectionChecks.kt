package safety.delivery

import android.content.Context
import android.system.Os
import com.meta.wearable.dat.core.types.PermissionStatus
import org.json.JSONObject
import safety.capture.CallbackJournal
import safety.sender.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/** Runs against native Android files/SQLite. Every mutation is a new synthetic
 * fixture; inspect calls must leave all original file names and SHA256 unchanged. */
object JournalInspectionChecks {
    private fun tree(root:File)=root.walkTopDown().filter{it.isFile}.associate{it.relativeTo(root).path to RecoveryPaths.hash(it.readBytes())}
    private fun writeJournal(file:File,records:List<String>,format:Int=0x53414632,count:Int=records.size){
        file.parentFile!!.mkdirs()
        file.outputStream().use { target -> DataOutputStream(target).use { out ->
            out.writeInt(format);out.writeUTF("");out.writeBoolean(false);out.writeInt(0);out.writeBoolean(false);out.writeUTF("fixture")
            out.writeInt(count);records.forEach{out.writeUTF(it)}
            if(format==0x53414632){out.writeLong(1);out.writeLong(0);out.writeLong(0);out.writeInt(0);out.writeUTF("")}
        }}
    }
    /** Host must force-stop the app between these two commands. */
    fun prepareRestart(context:Context,verify:(String,Boolean)->Unit){
        val id=UUID.randomUUID();val relative="delivery-check/journal-restart-fixture-$id"
        val root=File(context.noBackupFilesDir,relative);check(root.mkdirs())
        val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO);val key=AndroidQueueStore.key(b)
        val dir=AndroidQueueStore.directory(root,b)
        AndroidQueueStore(dir,b).use{check(it.usage().pending==0)}
        val jd=File(dir,"sdk-journal");val ticket=UUID.randomUUID();var fail=false
        CallbackJournal(jd,recoverOnOpen=false,checkpoint={if(fail && it=="journal_after_prefix")error("synthetic stage interruption")}).use{
            it.begin(ticket);fail=true;check(runCatching{it.permission(ticket,PermissionStatus.Denied)}.isFailure)
        }
        File(jd,"callbacks.pending").writeText("legacy incomplete stage: preserve")
        val summary=JSONObject().put("scope",key).put("closed",false)
        File(root,"delivery/scope-catalog-v034.json").writeText(JSONObject().put("version",1).put("generation",1).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",JSONObject().put(key,summary)).toString())
        val original=tree(root);val view=StoredHistory(root).snapshot(key)
        verify("restart fixture has committed active ticket and one unapplied journal record",view.getJSONObject("journal").getInt("journal_total")==1 && view.getJSONObject("journal").getInt("queue_not_applied")==1 && tree(root)==original)
        verify("restart fixture exposes legacy and uniquely named partial stages separately",view.getJSONObject("journal").getInt("pending_files")==2 && view.getJSONObject("journal").getLong("pending_bytes")==64L+File(jd,"callbacks.pending").length())
        val marker=File(context.noBackupFilesDir,"delivery-check/journal-restart-v040.json")
        check(marker.createNewFile()){"Preserve previous restart marker; use a fresh test app state"}
        marker.writeText(JSONObject().put("relative",relative).put("scope",key).put("files",JSONObject(original)).put("view",view).toString())
    }
    fun verifyRestart(context:Context,verify:(String,Boolean)->Unit){
        val marker=File(context.noBackupFilesDir,"delivery-check/journal-restart-v040.json")
        val saved=JSONObject(String(RecoveryPaths.read(marker,262144),Charsets.UTF_8))
        val relative=saved.getString("relative");val id=relative.removePrefix("delivery-check/journal-restart-fixture-")
        check(relative=="delivery-check/journal-restart-fixture-${UUID.fromString(id)}")
        val root=RecoveryPaths.safe(context.noBackupFilesDir.canonicalFile,File(context.noBackupFilesDir.canonicalFile,relative));check(root.isDirectory)
        val hashes=saved.getJSONObject("files");val expected=hashes.keys().asSequence().associateWith{hashes.getString(it)}
        val first=StoredHistory(root).snapshot(saved.getString("scope"))
        verify("after app process restart journal remains unapplied without new recovery marker",first.getJSONObject("journal").getInt("journal_total")==1 && first.getJSONObject("journal").getInt("queue_not_applied")==1 && first.getInt("total")==0)
        verify("after app process restart every original file retains SHA256 and file inventory",tree(root)==expected)
        verify("after app process restart unknown stages remain two files without automatic replay",first.getJSONObject("journal").getInt("pending_files")==2 && first.getJSONObject("journal").getInt("journal_total")==1)
        verify("after app process restart history JSON remains identical and repeated reads are inert",first.toString()==saved.getJSONObject("view").toString() && StoredHistory(root).snapshot(saved.getString("scope")).toString()==first.toString() && tree(root)==expected)
    }
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val parent=File(context.noBackupFilesDir,"delivery-check/journal-unit-${UUID.randomUUID()}").apply{mkdirs()}
        fun root()=File(parent,UUID.randomUUID().toString()).apply{mkdirs()}
        val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO);val key=AndroidQueueStore.key(b)
        fun journal(root:File)=File(AndroidQueueStore.directory(root,b),"sdk-journal")
        fun catalog(root:File){
            val value=JSONObject().put("scope",key).put("fingerprint","0".repeat(64)).put("pending",0).put("blocked",0).put("journal",0).put("closed",false)
            val f=File(root,"delivery/scope-catalog-v034.json");f.parentFile!!.mkdirs()
            f.writeText(JSONObject().put("version",1).put("generation",1).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",JSONObject().put(key,value)).toString())
        }
        val empty=root();val emptyBefore=tree(empty);val absent=JournalInspection.inspect(empty,b,emptyMap())
        verify("absent journal counts zero only after safe inspection and creates nothing",absent.getString("status")=="absent" && absent.getInt("journal_total")==0 && tree(empty)==emptyBefore)

        val r=root();val dir=AndroidQueueStore.directory(r,b);val jd=journal(r);val ticket=UUID.randomUUID()
        val records=CallbackJournal(jd).use { j ->j.begin(ticket);j.permission(ticket,PermissionStatus.Denied);j.cancel(ticket);j.records() }
        val e=records.map{MetaStatusEnvelope.parse(it,b)}
        var elapsed=1000L;var wall=1_800_000_000_000L
        AndroidQueueStore(dir,b,{RetentionStamp(wall,elapsed,"journal-check-boot")}).use { s ->
            val body=e[0].body();s.enqueue(b,e[0].requestId,body,SenderCore.digest(b,e[0].requestId,body))
            // Same UUID, different valid queue body: identity conflict must not be
            // reported as applied merely because the request UUID exists.
            val different=ObservationEnvelope(e[1].requestId,Modality.VIDEO,null,ObservationStatus.MISSING,null).body()
            s.enqueue(b,e[1].requestId,different,SenderCore.digest(b,e[1].requestId,different))
            s.transaction{rows->rows[0]=rows[0].copy(state=DeliveryState.DELIVERED,attempts=1,receiptId=UUID.randomUUID())}
            s.checkpointAges();elapsed+=RetentionClock.DAY_MS;wall+=RetentionClock.DAY_MS
            check(s.archiveDelivered().count==1)
        }
        catalog(r);val before=tree(r);val snapshot=StoredHistory(r).snapshot(key);val result=snapshot.getJSONObject("journal")
        verify("journal uses all committed records and compares archived plus live identities",result.getInt("journal_total")==3 && result.getInt("queue_applied")==1 && result.getInt("identity_conflict")==1 && result.getInt("queue_not_applied")==1 && snapshot.getInt("compacted")==1)
        verify("unapplied and conflicting journal identities visible without body or tokens",result.getJSONArray("rows").getJSONObject(2).getString("request_id")==e[2].requestId.toString() && !result.toString().contains("\"body\"") && !result.toString().contains("fixture_only") && !result.toString().contains("token"))
        verify("inspection preserves exact DB journal owner catalog and receipt SHA256",tree(r)==before)
        verify("new reader instance retains exact journal status after reopen",StoredHistory(r).snapshot(key).toString()==snapshot.toString() && tree(r)==before)

        val pending=File(jd,"callbacks.pending");pending.writeText("unfinished replacement, preserve")
        val pendingBefore=tree(r);val pendingView=StoredHistory(r).snapshot(key).getJSONObject("journal")
        verify("temporary journal is disclosed separately and never replaces committed journal",pendingView.getBoolean("pending_file") && pendingView.getInt("journal_total")==3 && tree(r)==pendingBefore)
        verify("legacy stage has explicit file and byte counts",pendingView.getInt("pending_files")==1 && pendingView.getLong("pending_bytes")==pending.length())
        val orphan=File(jd,"callbacks.${UUID.randomUUID()}.pending").apply{writeBytes(byteArrayOf(0,1,2))}
        val emptyStage=File(jd,"callbacks.${UUID.randomUUID()}.pending").apply{writeBytes(byteArrayOf())}
        val stagedBefore=tree(r);val stagedView=StoredHistory(r).snapshot(key).getJSONObject("journal")
        verify("UUID orphan zero-length and legacy stages count separately from committed rows",stagedView.getInt("pending_files")==3 && stagedView.getLong("pending_bytes")==pending.length()+orphan.length() && stagedView.getInt("journal_total")==3 && tree(r)==stagedBefore)
        val capacity=StorageCapacity(r,File(r,"new-capacity-audit.json"),freeSpace={1024L*1024*1024}).refresh()
        verify("app capacity includes every preserved stage byte without opening or deleting content",capacity.complete && capacity.categories["temporary_or_backup"]==pending.length()+orphan.length()+emptyStage.length() && capacity.files==stagedBefore.size && tree(r)==stagedBefore)

        val activeRoot=root();val activeDir=journal(activeRoot)
        CallbackJournal(activeDir).use { j ->
            j.begin(UUID.randomUUID());val liveBefore=tree(activeRoot)
            val busy=JournalInspection.inspect(activeRoot,b,emptyMap())
            verify("active exclusive journal writer yields unreadable not zero",busy.getString("status")=="unreadable" && busy.getString("error")=="journal_busy" && busy.isNull("journal_total") && tree(activeRoot)==liveBefore)
        }
        val activeBefore=tree(activeRoot)
        val one=JournalInspection.inspect(activeRoot,b,emptyMap())
        verify("interrupted capture inspection adds no failure marker or ticket mutation",one.getInt("journal_total")==1 && JournalInspection.inspect(activeRoot,b,emptyMap()).getInt("journal_total")==1 && tree(activeRoot)==activeBefore)

        val only=root();val onlyDir=journal(only)
        CallbackJournal(onlyDir).use{it.begin(UUID.randomUUID())};catalog(only)
        val onlyBefore=tree(only);val onlySnapshot=StoredHistory(only).snapshot(key);val onlyJournal=onlySnapshot.getJSONObject("journal")
        verify("journal-only history exposes records without inventing empty queue",!onlySnapshot.getBoolean("queue_available") && onlySnapshot.isNull("total") && onlySnapshot.isNull("unconfirmed") && onlyJournal.getInt("journal_total")==1 && onlyJournal.isNull("queue_not_applied") && onlyJournal.getJSONArray("rows").getJSONObject(0).getString("status")=="queue_unavailable")
        verify("journal-only reconciliation remains rejected and no database owner created",runCatching{StoredHistory(only).inactive(key,true)}.isFailure && !File(AndroidQueueStore.directory(only,b),"queue.sqlite3").exists() && !File(AndroidQueueStore.directory(only,b),"owner.lock").exists() && tree(only)==onlyBefore)
        val diagnosis=OperatorRecovery(only).diagnose();val onlyScope=diagnosis.getJSONArray("scopes").getJSONObject(0)
        verify("operator diagnosis can show journal-only while recovery still fails closed",!onlyScope.getBoolean("queue_available") && onlyScope.getJSONObject("journal").getInt("journal_total")==1 && runCatching{OperatorRecovery(only).prepare(true)}.isFailure && onlyBefore.all{(p,h)->File(only,p).isFile && RecoveryPaths.hash(File(only,p).readBytes())==h} && !File(AndroidQueueStore.directory(only,b),"queue.sqlite3").exists())

        val valid=File(jd,"callbacks.bin").readBytes()
        fun malformed(name:String,bytes:ByteArray,writer:Boolean=true){
            val bad=root();val d=journal(bad).apply{mkdirs()};File(d,"callbacks.bin").writeBytes(bytes)
            if(writer)File(d,"writer.lock").writeBytes(byteArrayOf())
            val original=tree(bad);val value=JournalInspection.inspect(bad,b,emptyMap())
            verify(name,value.getString("status")=="unreadable" && value.isNull("journal_total") && value.isNull("queue_not_applied") && value.isNull("identity_conflict") && tree(bad)==original)
        }
        malformed("truncated journal is unknown not empty and stays byte exact",valid.copyOf(valid.size-1))
        malformed("oversized journal rejected before unbounded allocation",ByteArray(262145){7})
        malformed("trailing bytes are rejected without truncating them",valid+byteArrayOf(1))
        malformed("unknown format is rejected without recovery",byteArrayOf(0,0,0,0))
        malformed("missing writer lock is diagnosed without creating one",valid,false)
        val overflow=ByteArrayOutputStream().also{buffer->DataOutputStream(buffer).use{out->out.writeInt(0x53414631);out.writeUTF("");out.writeBoolean(false);out.writeInt(0);out.writeBoolean(false);out.writeUTF("");out.writeInt(129)}}.toByteArray()
        malformed("journal record limit checked before record allocation",overflow)

        val invalidRecord=root();val invalidDir=journal(invalidRecord)
        writeJournal(File(invalidDir,"callbacks.bin"),listOf(records[0].replace("\"fixture_only\":true","\"fixture_only\":false")))
        File(invalidDir,"writer.lock").writeBytes(byteArrayOf());val invalidBefore=tree(invalidRecord)
        val invalidView=JournalInspection.inspect(invalidRecord,b,emptyMap())
        verify("invalid record semantics cannot produce apparently valid counts",invalidView.getString("status")=="unreadable" && invalidView.isNull("journal_total") && tree(invalidRecord)==invalidBefore)
        val longRecord=root();val longDir=journal(longRecord);writeJournal(File(longDir,"callbacks.bin"),listOf("x".repeat(2049)))
        File(longDir,"writer.lock").writeBytes(byteArrayOf());val longBefore=tree(longRecord)
        verify("oversized individual record is rejected while bytes remain exact",JournalInspection.inspect(longRecord,b,emptyMap()).getString("status")=="unreadable" && tree(longRecord)==longBefore)
        val maximum=root();val maximumDir=journal(maximum)
        writeJournal(File(maximumDir,"callbacks.bin"),List(128){records[0].replace(e[0].requestId.toString(),UUID.randomUUID().toString())})
        File(maximumDir,"writer.lock").writeBytes(byteArrayOf());val maximumBefore=tree(maximum)
        val maximumView=JournalInspection.inspect(maximum,b,emptyMap())
        verify("full valid 128-record journal remains inspectable without recovery append",maximumView.getInt("journal_total")==128 && maximumView.getInt("queue_not_applied")==128 && maximumView.getJSONArray("rows").length()==128 && tree(maximum)==maximumBefore)

        val legacy=root();val legacyDir=journal(legacy);writeJournal(File(legacyDir,"callbacks.bin"),records,0x53414631);File(legacyDir,"writer.lock").writeBytes(byteArrayOf())
        val legacyBefore=tree(legacy);val legacyView=JournalInspection.inspect(legacy,b,emptyMap())
        verify("legacy journal is readable without migration or rewrite",legacyView.getInt("journal_total")==3 && legacyView.getInt("queue_not_applied")==3 && tree(legacy)==legacyBefore)
        val duplicate=root();val duplicateDir=journal(duplicate);writeJournal(File(duplicateDir,"callbacks.bin"),listOf(records[0],records[0]));File(duplicateDir,"writer.lock").writeBytes(byteArrayOf())
        val duplicateBefore=tree(duplicate);val duplicates=JournalInspection.inspect(duplicate,b,emptyMap())
        verify("duplicate journal UUID is a conflict not two new queue admissions",duplicates.getInt("identity_conflict")==2 && duplicates.getInt("queue_not_applied")==0 && tree(duplicate)==duplicateBefore)

        val tempOnly=root();val tempDir=journal(tempOnly).apply{mkdirs()};File(tempDir,"callbacks.pending").writeBytes(valid)
        val tempBefore=tree(tempOnly);val tempView=JournalInspection.inspect(tempOnly,b,emptyMap())
        verify("uncommitted-only journal cannot be mistaken for absence or auto promoted",tempView.getString("status")=="unreadable" && tempView.isNull("journal_total") && tempView.getBoolean("pending_file") && !File(tempDir,"callbacks.bin").exists() && tree(tempOnly)==tempBefore)
        val uniqueOnly=root();val uniqueDir=journal(uniqueOnly).apply{mkdirs()};File(uniqueDir,"callbacks.${UUID.randomUUID()}.pending").writeBytes(byteArrayOf(0,1))
        catalog(uniqueOnly);val uniqueBefore=tree(uniqueOnly);val uniqueView=StoredHistory(uniqueOnly).snapshot(key).getJSONObject("journal")
        verify("unique-stage-only scope remains visible without inventing empty committed records",JournalInspection.hasEvidence(uniqueOnly,b) && uniqueView.getString("status")=="unreadable" && uniqueView.getInt("pending_files")==1 && uniqueView.getLong("pending_bytes")==2L && uniqueView.isNull("journal_total") && !File(uniqueDir,"callbacks.bin").exists() && tree(uniqueOnly)==uniqueBefore)
        val invalidPending=root();val invalidPendingDir=journal(invalidPending).apply{mkdirs()};File(invalidPendingDir,"callbacks.pending").mkdir()
        val invalidPendingView=JournalInspection.inspect(invalidPending,b,emptyMap())
        verify("pending path measurement failure is unknown rather than zero",invalidPendingView.getString("status")=="unreadable" && invalidPendingView.isNull("pending_files") && invalidPendingView.isNull("pending_bytes") && invalidPendingView.isNull("journal_total") && File(invalidPendingDir,"callbacks.pending").isDirectory)
        val manyPending=root();val manyDir=journal(manyPending).apply{mkdirs()};repeat(65){File(manyDir,"evidence-$it").writeText("preserved")}
        val manyBefore=tree(manyPending);val manyView=JournalInspection.inspect(manyPending,b,emptyMap())
        verify("bounded pending enumeration failure preserves unknown counts and every original file",manyView.getString("error")=="journal_directory_limit" && manyView.isNull("pending_files") && manyView.isNull("pending_bytes") && tree(manyPending)==manyBefore)

        val aliasRoot=root();val aliasQueue=AndroidQueueStore.directory(aliasRoot,b).apply{mkdirs()};Os.symlink(jd.path,File(aliasQueue,"sdk-journal").path)
        val aliasBefore=tree(r);val alias=JournalInspection.inspect(aliasRoot,b,emptyMap())
        verify("journal symlink outside selected scope refused without touching target",alias.getString("status")=="unreadable" && alias.getString("error")=="journal_path_invalid" && alias.isNull("journal_total") && tree(r)==aliasBefore)
        // Only remove the two links created by this test. Keeping intentionally
        // invalid links would block unrelated app-wide capacity checks afterward.
        val aliasLink=File(aliasQueue,"sdk-journal");check(java.nio.file.Files.isSymbolicLink(aliasLink.toPath()) && aliasLink.delete())
        val brokenRoot=root();val brokenQueue=AndroidQueueStore.directory(brokenRoot,b).apply{mkdirs()};Os.symlink(File(parent,"does-not-exist").path,File(brokenQueue,"sdk-journal").path)
        verify("broken journal symlink cannot be misreported absent",JournalInspection.inspect(brokenRoot,b,emptyMap()).getString("status")=="unreadable")
        val brokenLink=File(brokenQueue,"sdk-journal");check(java.nio.file.Files.isSymbolicLink(brokenLink.toPath()) && brokenLink.delete())

        val corrupt=root();val corruptQueue=AndroidQueueStore.directory(corrupt,b).apply{mkdirs()};val corruptJournal=journal(corrupt).apply{mkdirs()}
        File(corruptJournal,"callbacks.bin").writeBytes(valid);File(corruptJournal,"writer.lock").writeBytes(byteArrayOf())
        File(corruptQueue,"queue.sqlite3").writeBytes(ByteArray(512){7});File(corruptQueue,"owner.lock").writeBytes(byteArrayOf())
        val corruptBefore=tree(corrupt);val corruptDiagnosis=OperatorRecovery(corrupt).diagnose().getJSONArray("scopes").getJSONObject(0)
        verify("corrupt queue diagnosis still displays journal without false zero comparison",!corruptDiagnosis.getBoolean("queue_available") && corruptDiagnosis.getJSONObject("journal").getInt("journal_total")==3 && corruptDiagnosis.getJSONObject("journal").isNull("queue_not_applied") && tree(corrupt)==corruptBefore)

        val lost=root();val lostJournal=journal(lost)
        CallbackJournal(lostJournal).use{it.begin(UUID.randomUUID())}
        val lostBefore=tree(lost)
        verify("missing legacy catalog with journal evidence never reports zero scopes",runCatching{StoredHistory(lost).list()}.isFailure && tree(lost)==lostBefore)
        val lostDiagnosis=OperatorRecovery(lost).diagnose()
        verify("missing catalog remains blocked after reader restart while diagnosis preserves journal",runCatching{StoredHistory(lost).list()}.isFailure && lostDiagnosis.getJSONArray("scopes").getJSONObject(0).getJSONObject("journal").getInt("journal_total")==1 && tree(lost)==lostBefore)
    }
}
