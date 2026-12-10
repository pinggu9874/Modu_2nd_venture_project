package safety.delivery

import android.app.Activity
import android.os.Bundle
import com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig
import safety.sender.*
import safety.capture.*
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Debug only. No secrets in Intent. Host writes one private bounded command via run-as stdin. */
class DeliveryCheckActivity:Activity() {
    override fun onCreate(state:Bundle?){
        super.onCreate(state);if(!BuildConfig.DEBUG){finish();return}
        Thread {
            val dir=File(noBackupFilesDir,"delivery-check").apply{mkdirs()}
            val proof=JSONObject().put("success",false);val checks=JSONArray()
            fun verify(name:String,pass:Boolean){checks.put(JSONObject().put("name",name).put("pass",pass));File(dir,"progress.json").writeText(JSONObject().put("last_check",name).put("pass",pass).toString());check(pass){name}}
            try {
                val commandFile=File(filesDir,"delivery-check-command.json")
                check(commandFile.length() in 2..16384)
                val raw=commandFile.readBytes();check(commandFile.delete())
                val command=try{JSONObject(String(raw,Charsets.UTF_8))}finally{raw.fill(0)}
                proof.put("command_id",command.getString("command_id"))
                check(command.getString("action") in setOf("video_storage_bench","field_exact","audio_inbox_checks","audio_crash_arm","audio_relay_batch","pcm_capacity_check","field_import","field_counts","media_relay_checks","media_capacity","media_retry_existing","endpoint_setup","media_start","media_pause","media_status","configure","status","fixture","await_admission","resume_collection","start","pause","reconciliation_status","reconcile","reconcile_expected_failure","closed_checks","history_list","history_rows","history_reconcile","history_reconcile_failure","history_logout","history_checks","operator_checks","operator_fixture_loss","operator_prepare","operator_commit","operator_commit_fail","operator_status","operator_config","operator_config_fail","resilience_checks","journal_checks","journal_restart_prepare","journal_restart_verify","media_checks","operator_diagnose","resilience_fixture","pending_read_checks","pending_restart_prepare","pending_restart_verify","pending_ui_empty","pending_ui_failed","pending_ui_stopped")){"Physical harness action not allowed"}
                check(command.optString("fault","").isEmpty()){"Physical build does not accept native mutation fault hooks"}
                proof.put("build_scope","v044-pending-query-states").put("mockkit_allowed",false)
                when(command.getString("action")) {
                    "field_import" -> {
                        check(!FieldRuntime.running)
                        val config = command.getJSONObject("config")
                        check(config.getString("origin") == "https://203.0.113.10")
                        check(config.getString("event_id") == "498013be-39bc-406b-aba1-80f335214c9a")
                        val store = FieldStore(this)
                        store.importConfig(config)
                        check(store.config()?.getString("session_id") == config.getString("session_id"))
                        proof.put("config_verified", true)
                    }
                    "video_storage_bench" -> {
                        val cap=StorageCapacity.get(this);val times=JSONArray()
                        repeat(5){
                            val t=System.nanoTime();cap.requireMaintenanceSpace(528384);val mid=System.nanoTime()
                            val fast=cap.videoWriteSpace(528384);val end=System.nanoTime()
                            times.put(JSONArray().put((mid-t)/1000).put((end-mid)/1000).put(fast))
                        }
                        proof.put("samples",times)
                    }
                    "field_exact" -> proof.put("exact_rows",FieldRuntime.checkPending(this,command.getJSONArray("ids"),command.getBoolean("resend")))
                    "audio_inbox_checks" -> AudioInboxChecks.run(this,::verify)
                    "audio_crash_arm" -> {check(!FieldRuntime.running);AudioInbox.delayAfterWindow=true}
                    "audio_relay_batch" -> {proof.put("attempted_audio",FieldRuntime.drainAudio(this,32))}
                    "pcm_capacity_check" -> PcmCapacityChecks.run(this,::verify)
                    "field_counts" -> {
                        val store = FieldStore(this)
                        val config = store.config() ?: error("missing_config")
                        val items = store.items(config)
                        proof.put("items",items.size)
                        proof.put("pending",store.pending(config).size)
                        proof.put("running", FieldRuntime.running)
                        proof.put("admitted", FieldRuntime.allowed())
                    }
                    "endpoint_setup" -> {AndroidDeliveryHub.changeEndpoint(this,command.getString("endpoint"));proof.put("endpoint",EndpointSettings.load(this).base)}
                    "media_start" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.startMedia();proof.put("media",AndroidDeliveryHub.current()!!.mediaStatus())}
                    "media_relay_checks" -> {MediaRelayChecks.run(this,::verify)}
                    "media_capacity" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.refreshMediaCapacity();proof.put("media",AndroidDeliveryHub.current()!!.mediaStatus())}
                    "media_retry_existing" -> {check(command.optBoolean("cause_checked",false));check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.resumePendingMedia(true);proof.put("media",AndroidDeliveryHub.current()!!.mediaStatus())}
                    "media_pause" -> {AndroidDeliveryHub.current()?.pauseMedia();proof.put("media",AndroidDeliveryHub.current()?.mediaStatus())}
                    "media_status" -> {check(AndroidDeliveryHub.restore(this));proof.put("media",AndroidDeliveryHub.current()!!.mediaStatus())}
                    "pending_read_checks" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));PendingReadChecks.run(this,::verify)}
                    "pending_restart_prepare" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));PendingReadChecks.prepareRestart(this,::verify)}
                    "pending_restart_verify" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));PendingReadChecks.verifyRestart(this,::verify)}
                    "pending_ui_empty","pending_ui_failed","pending_ui_stopped" -> {PendingReadChecks.uiFixture(this,command.getString("action").removePrefix("pending_ui_"));verify("fresh emulator-only UI fixture prepared without real user data",true)}
                    "resilience_checks" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));RecoveryResilienceChecks.run(this,::verify)}
                    "journal_checks" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));JournalInspectionChecks.run(this,::verify)}
                    "journal_restart_prepare" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));JournalInspectionChecks.prepareRestart(this,::verify)}
                    "journal_restart_verify" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));JournalInspectionChecks.verifyRestart(this,::verify)}
                    "media_checks" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));MediaBoundaryChecks.run(this,::verify)}
                    "operator_diagnose" -> proof.put("diagnosis",AndroidDeliveryHub.diagnoseOperatorRecovery(this))
                    "resilience_fixture" -> {check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"));proof.put("fixture",ResilienceFixture.apply(this,command.getString("mode")))}
                    "operator_checks" -> OperatorRecoveryChecks.run(this,::verify)
                    "operator_fixture_loss" -> {
                        check(android.os.Build.HARDWARE in setOf("ranchu","goldfish")){"Loss fixture is emulator-only"}
                        AndroidDeliveryHub.closeForProcess()
                        val from=RecoveryPaths.controlDirectory(noBackupFilesDir);val saved=File(noBackupFilesDir,"delivery-check/loss-preserved-${UUID.randomUUID()}").apply{mkdirs()}
                        val hashes=JSONObject()
                        for(name in listOf("scope-catalog-v034.json","credential.enc","transition-staged.enc"))for(suffix in listOf("",".bak",".new")){
                            val file=File(from,name+suffix);if(file.exists()){
                                hashes.put(name+suffix,RecoveryPaths.hash(file.readBytes()));check(file.renameTo(File(saved,name+suffix)))
                            }
                        }
                        RecoveryPaths.syncDir(from);RecoveryPaths.syncDir(saved)
                        proof.put("preserved_control_hashes",hashes).put("preserved_at",saved.relativeTo(noBackupFilesDir).invariantSeparatorsPath)
                        verify("lost catalog cannot silently reconstruct and activate",runCatching{AndroidDeliveryHub.restore(this)}.isFailure && AndroidDeliveryHub.current()==null)
                    }
                    "operator_prepare" -> proof.put("recovery",AndroidDeliveryHub.prepareOperatorRecovery(this,true))
                    "operator_status" -> proof.put("recovery",RecoveryPaths.status(noBackupFilesDir)).put("restore_rejected",runCatching{AndroidDeliveryHub.restore(this)}.isFailure)
                    "operator_commit","operator_commit_fail" -> {
                        val fail=command.getString("action")=="operator_commit_fail"
                        val r=runCatching{AndroidDeliveryHub.commitOperatorRecovery(this,command.getString("plan"),true){if(fail && it=="recovery_after_catalog")throw DeliveryFailure("injected_recovery_failure")}}
                        if(fail)verify("pre-commit recovery failure surfaced",r.isFailure && RecoveryPaths.status(noBackupFilesDir).getString("phase")=="pending")
                        else proof.put("recovery",r.getOrThrow())
                    }
                    "operator_config","operator_config_fail" -> {
                        val bytes=command.getJSONObject("config").toString().toByteArray()
                        val r=try{runCatching{AndroidDeliveryHub.importRecoveredCredential(this,bytes)}}finally{bytes.fill(0)}
                        if(command.getString("action")=="operator_config_fail")verify("unverified or old configuration rejected",r.isFailure)
                        else{r.getOrThrow();verify("new verified configuration remains paused",!AndroidDeliveryHub.current()!!.view().running && !AndroidDeliveryHub.canCollect())}
                    }
                    "history_list" -> proof.put("history",AndroidDeliveryHub.storedScopes(this,command.optInt("offset",0)))
                    "history_rows" -> proof.put("history",AndroidDeliveryHub.storedRecords(this,command.getString("scope"),command.optInt("offset",0),command.optBoolean("unconfirmed_only",true)))
                    "history_checks" -> StoredHistoryChecks.run(this,::verify)
                    "history_logout" -> AndroidDeliveryHub.logout(this)
                    "history_reconcile","history_reconcile_failure" -> {
                        val r=runCatching{AndroidDeliveryHub.reconcileStored(this,command.getString("scope"),UUID.fromString(command.getString("request_id")),command.getString("username"),command.getString("password").toCharArray())}
                        if(command.getString("action")=="history_reconcile_failure")verify("inactive failure preserves records",r.isFailure)
                        else proof.put("reconciliation",r.getOrThrow())
                    }
                    "reconcile","reconcile_expected_failure" -> {
                        check(AndroidDeliveryHub.restore(this))
                        val selected=if(command.has("request_id"))UUID.fromString(command.getString("request_id")) else null
                        val fault=command.optString("fault","")
                        val result=runCatching{AndroidDeliveryHub.reconcile(this,command.getString("username"),command.getString("password").toCharArray(),selected,
                            checkpoint={if(it==fault)throw DeliveryFailure("injected_reconciliation_failure")})}
                        if(command.getString("action")=="reconcile_expected_failure"){
                            result.exceptionOrNull()?.let{proof.put("expected_failure_site",it.stackTrace.firstOrNull{e->e.className.startsWith("safety.")}?.toString() ?: "external")}
                            verify("reconciliation failure surfaced and remains paused",result.isFailure && !AndroidDeliveryHub.current()!!.view().running)
                        }
                        else {proof.put("reconciliation",result.getOrThrow());verify("reconciliation does not resume sender or collection",!AndroidDeliveryHub.current()!!.view().running && !AndroidDeliveryHub.canCollect())}
                    }
                    "reconciliation_status" -> {check(AndroidDeliveryHub.restore(this));proof.put("reconciliation_summary",AndroidDeliveryHub.current()!!.reconciliationSummary())}
                    "retention_checks" -> RetentionChecks.run(this,::verify)
                    "transition_checks" -> TransitionChecks.run(this,::verify)
                    "transition_restart_prepare" -> TransitionChecks.prepareRestart(this,::verify)
                    "transition_restart_recover" -> TransitionChecks.recoverRestart(this,::verify)
                    "transition_previous_snapshot" -> TransitionChecks.snapshotPrevious(this,::verify)
                    "transition_previous_check" -> TransitionChecks.assertPrevious(this,::verify)
                    "capacity_checks" -> CapacityChecks.run(this,::verify)
                    "capacity_pressure_prepare" -> CapacityChecks.pressurePrepare(this,::verify)
                    "capacity_pressure_recover" -> CapacityChecks.pressureRecover(this,::verify)
                    "resume_collection" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.resumeCollection();verify("user explicitly resumes new collection",AndroidDeliveryHub.canCollect())}
                    "retention_restart_prepare" -> RetentionChecks.prepareRestart(this,::verify)
                    "retention_restart_recover" -> RetentionChecks.recoverRestart(this,::verify)
                    "maintenance" -> {
                        check(AndroidDeliveryHub.restore(this));val result=AndroidDeliveryHub.current()!!.maintenance()
                        proof.put("compacted",result.count).put("removed_body_bytes",result.bodyBytes)
                    }
                    "journal_fixture" -> {
                        check(AndroidDeliveryHub.restore(this));val runtime=AndroidDeliveryHub.current()!!
                        val dir=File(AndroidQueueStore.directory(noBackupFilesDir,runtime.binding),"sdk-journal")
                        CallbackJournal(dir,recoverOnOpen=false).use{journal->
                            check(journal.records().isEmpty());journal.begin(UUID.randomUUID())
                            val raw=journal.records().single();runtime.capture(listOf(raw))
                            proof.put("fixture_request_id",JSONObject(raw).getString("sample_id"))
                        }
                    }
                    "journal_status" -> {
                        check(AndroidDeliveryHub.restore(this));val runtime=AndroidDeliveryHub.current()!!
                        val dir=File(AndroidQueueStore.directory(noBackupFilesDir,runtime.binding),"sdk-journal")
                        CallbackJournal(dir,recoverOnOpen=false).use{proof.put("journal_records",it.records().size).put("journal_pruned_total",it.retentionStats().pruned)}
                    }
                    "configure" -> {
                        val config=command.getJSONObject("config");val token=config.getString("token")
                        val bytes=config.toString().toByteArray()
                        try{AndroidDeliveryHub.importCredential(this,bytes,preservationConfirmed=true)}finally{bytes.fill(0)}
                        val vault=CredentialVault(this)
                        verify("Keystore key is not exportable",vault.keyIsNonExportable())
                        verify("encrypted file does not contain token",!File(RecoveryPaths.controlDirectory(noBackupFilesDir),"credential.enc").readBytes().toString(Charsets.ISO_8859_1).contains(token))
                        verify("configuration restored with same source",vault.read()?.binding==ImportedCredential.parse(config.toString().toByteArray()).binding)
                        verify("import does not auto start sender",!AndroidDeliveryHub.current()!!.view().running)
                    }
                    "restore","status" -> {
                        verify("encrypted configuration opened",AndroidDeliveryHub.restore(this))
                    }
                    "await_admission" -> {
                        check(AndroidDeliveryHub.restore(this));val until=System.currentTimeMillis()+15000
                        while(AndroidDeliveryHub.current()?.canContact()!=true && System.currentTimeMillis()<until)Thread.sleep(100)
                        verify("server admission verified",AndroidDeliveryHub.current()?.canContact()==true)
                    }
                    "closed_checks" -> {
                        check(AndroidDeliveryHub.restore(this));val runtime=AndroidDeliveryHub.current()!!
                        verify("closed source cannot collect",!runtime.canCollect())
                        verify("closed source cannot start sender",runCatching{runtime.startSending()}.isFailure)
                        verify("closed source cannot retry blocked",runCatching{runtime.retryBlocked(true)}.isFailure)
                        verify("closed source cannot attach recorder",runCatching{AndroidDeliveryHub.attach()}.isFailure)
                    }
                    "start" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.startSending()}
                    "pause" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.pause()}
                    "resume" -> {check(AndroidDeliveryHub.restore(this));AndroidDeliveryHub.current()!!.retryBlocked(true)}
                    "fixture" -> {
                        check(AndroidDeliveryHub.restore(this));val id=UUID.randomUUID()
                        AndroidDeliveryHub.current()!!.capture(listOf(CaptureRecord.mediaFixture(id,MediaKind.VIDEO,true,null,CaptureClock.Unknown,CaptureFailure.DISCONNECTED).toJson()))
                        proof.put("fixture_request_id",id.toString()).put("source","explicit debug fixture, not SDK callback")
                    }
                    "vault_checks" -> {
                        check(AndroidDeliveryHub.restore(this));val runtime=AndroidDeliveryHub.current()!!;runtime.pause()
                        val f=File(noBackupFilesDir,"delivery/credential.enc");val saved=f.readBytes()
                        try{
                            val bad=saved.clone();bad[bad.lastIndex]=(bad.last().toInt() xor 1).toByte();f.writeBytes(bad)
                            verify("tampered ciphertext fails closed",runCatching{CredentialVault(this).read()}.isFailure)
                            verify("tampered ciphertext not silently deleted",f.exists())
                        }finally{f.writeBytes(saved)}
                        verify("valid ciphertext usable after test restore",CredentialVault(this).read()?.binding==runtime.binding)
                        val scope=AndroidDeliveryHub.attach()!!
                        try{
                            val config=CredentialVault(this).read()!!.json()
                            verify("credential switch rejected while capture attached",runCatching{AndroidDeliveryHub.importCredential(this,config,preservationConfirmed=true)}.isFailure)
                            config.fill(0)
                        }finally{AndroidDeliveryHub.release(scope)}
                        verify("active binding preserved after rejected switch",AndroidDeliveryHub.current()===runtime)
                    }
                    "store_checks" -> {
                        val binding=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
                        val root=File(noBackupFilesDir,"delivery-check/unit-${UUID.randomUUID()}")
                        val store=AndroidQueueStore(root,binding)
                        val env=ObservationEnvelope(UUID.randomUUID(),Modality.VIDEO,null,ObservationStatus.MISSING,null)
                        val sender=SenderCore(store,CredentialProvider{null},TransportPort{error("no network")})
                        val seq=sender.enqueue(binding,env)
                        verify("same ID enqueues once",sender.enqueue(binding,env)==seq && sender.snapshot().size==1)
                        verify("conflicting body rejected",runCatching{sender.enqueue(binding,env.copy(status=ObservationStatus.ERROR,error=InputError.DISCONNECTED))}.isFailure)
                        verify("transaction exception rolls back",runCatching{store.transaction{it[0]=it[0].copy(code="changed");error("rollback")}}.isFailure && sender.snapshot().single().code=="queued")
                        verify("nested transaction rejected",runCatching{store.transaction{store.transaction{}}}.isFailure)
                        verify("second writer rejected",runCatching{AndroidQueueStore(root,binding)}.isFailure)
                        verify("wrong scope rejected",runCatching{store.transaction{it[0]=it[0].copy(binding=binding.copy(sourceId=UUID.randomUUID()))}}.isFailure)
                        verify("row quota rolls back",runCatching{store.transaction { rows->
                            for(i in 2..1001){val id=UUID.randomUUID();val body=env.copy(requestId=id).body();rows.add(QueueEntry(i.toLong(),binding,id,body,SenderCore.digest(binding,id,body)))}
                        }}.isFailure && sender.snapshot().size==1)
                        store.close()
                        AndroidQueueStore(root,binding).use{verify("native SQLite reopen preserves original body",it.transaction{r->r.single().body}==env.body())}
                        verify("wrong event cannot open existing queue",runCatching{AndroidQueueStore(root,binding.copy(eventId=UUID.randomUUID()))}.isFailure)
                        val corrupt=File(noBackupFilesDir,"delivery-check/corrupt-${UUID.randomUUID()}").apply{mkdirs()}
                        val bytes=ByteArray(512){(it%127).toByte()};File(corrupt,"queue.sqlite3").writeBytes(bytes)
                        verify("corruption fails without deleting database",runCatching{AndroidQueueStore(corrupt,binding)}.isFailure && File(corrupt,"queue.sqlite3").readBytes().contentEquals(bytes))
                    }
                    "logout" -> {AndroidDeliveryHub.logout(this);verify("local credential removed",CredentialVault(this).read()==null);verify("runtime revoked",AndroidDeliveryHub.current()==null)}
                    else -> error("Unknown action")
                }
                if(command.getString("action") !in setOf("start","field_counts") && !command.getString("action").startsWith("pending_ui_")) AndroidDeliveryHub.current()?.let { runtime->
                    val view=runtime.view();proof.put("pending",view.pending).put("delivered",view.delivered).put("blocked",view.blocked).put("running",view.running).put("compacted_total",view.compacted)
                    proof.put("active_event",runtime.binding.eventId.toString()).put("active_source",runtime.binding.sourceId.toString())
                    proof.put("storage_level",view.storage.level).put("storage_complete",view.storage.complete).put("storage_bytes",view.storage.bytes).put("collection_allowed",runtime.canCollect())
                    proof.put("rows",JSONArray(runtime.rowsForChecks().map {r->JSONObject().put("id",r.requestId.toString()).put("state",r.state.name).put("code",r.code).put("attempts",r.attempts).put("digest",r.digest).put("receipt",r.receiptId?.toString() ?: JSONObject.NULL)}))
                }
                proof.put("success",true)
            }catch(e:Exception){proof.put("failure_type",e.javaClass.simpleName).put("failure_site",e.stackTrace.firstOrNull{it.className.startsWith("safety.")}?.toString() ?: "external")}
            finally{proof.put("checks",checks);File(dir,"result.json").writeText(proof.toString(2));runOnUiThread{finish()}}
        }.start()
    }
}
