package safety.delivery

import android.content.Context
import android.os.StatFs
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import android.system.Os
import android.system.OsConstants

data class StorageSnapshot(val bytes:Long=0,val freeBytes:Long=0,val files:Int=0,
    val scopes:Map<String,Long> = emptyMap(),val categories:Map<String,Long> = emptyMap(),
    val complete:Boolean=false,val level:String="BLOCKED",val reason:String="measurement_pending",
    val reserved:Long=0,val collectionAllowed:Boolean=false)

/** Admission control, not a filesystem quota. No data files are opened, truncated, or deleted. */
class StorageCapacity internal constructor(private val root:File,originalAudit:File,
    private val freeSpace:()->Long={StatFs(root.path).availableBytes},
    private var warn:Long=192*MIB,private var hard:Long=256*MIB,private val minimumFree:Long=64*MIB,
    // Inventory may precede profile restoration, including after a larger event.
    private var maxEntries:Int=100000*(PhoneProfile.sizes.max()/256),
    private val listChildren:(File)->Array<File>?={ it.listFiles() }) {
    companion object {
        const val MIB=1024L*1024
        const val NEW_WRITE_RESERVE=MIB // conservative allowance for a status callback and journal replacement
        private var instance:StorageCapacity?=null
        @Synchronized fun get(context:Context):StorageCapacity {
            val root=context.applicationContext.dataDir.canonicalFile
            return instance?.also{check(it.root==root)} ?: StorageCapacity(root,File(context.noBackupFilesDir,"storage-capacity-v033.json")).also{instance=it}
        }
    }
    private val auditRecovery=CapacityAuditRecovery(root,originalAudit)
    private var audit=originalAudit
    private var reserved=0L
    // Unused field credits are part of reserved, including when other channels check admission.
    // A full inventory releases only unused credits. In-flight reservations remain charged.
    private var fieldCredit=0L
    private var creditUntil=0L
    private val growth=java.util.concurrent.atomic.AtomicLong(0)
    private fun releaseCredit(){reserved-=fieldCredit;fieldCredit=0;creditUntil=0}

    // Every process starts paused. A lost audit write can never cause automatic collection on restart.
    private var latched=true
    private var generation=0L
    private var blocks=0L
    private var resumes=0L
    private var lastReason="user_review_required"
    private var auditHealthy=true
    @Volatile private var state=StorageSnapshot()
    private fun loadAudit() {
        check(audit.isFile && !File(audit.path+".bak").exists() && !File(audit.path+".new").exists())
        check(audit.length() in 2..4096);val j=JSONObject(String(RecoveryPaths.read(audit,4096),Charsets.UTF_8))
        check(j.get("version")==1)
        fun counter(name:String):Long{val v=j.get(name);check(v is Int || v is Long);return (v as Number).toLong()}
        generation=counter("generation");blocks=counter("blocks");resumes=counter("resumes")
        check(generation>=0 && generation<Long.MAX_VALUE && blocks>=0 && resumes>=0 && blocks<=generation && resumes==generation-blocks)
        lastReason=j.getString("reason");check(lastReason.matches(Regex("[a-z_]{1,64}")))
    }
    init {
        require(warn>0 && hard>warn && minimumFree>0 && maxEntries>0)
        try{audit=auditRecovery.selected()}catch(_:Exception){auditHealthy=false;lastReason="audit_unconfirmed"}
        if(auditHealthy && (audit.exists() || File(audit.path+".bak").exists() || File(audit.path+".new").exists())) {
            try {
                // Do not recover/replace a pending audit file during read-only accounting.
                loadAudit()
            }catch(_:Exception){auditHealthy=false;lastReason="audit_unconfirmed"}
        }
    }
    private fun event(reason:String,resume:Boolean) {
        check(auditHealthy);check(generation<Long.MAX_VALUE && blocks<Long.MAX_VALUE && resumes<Long.MAX_VALUE)
        val j=JSONObject().put("version",1).put("generation",generation+1).put("blocks",blocks+if(resume)0 else 1)
            .put("resumes",resumes+if(resume)1 else 0).put("reason",reason)
        val f=AtomicFile(audit);check(audit.parentFile!!.mkdirs() || audit.parentFile!!.isDirectory)
        val stream=f.startWrite()
        try {stream.write(j.toString().toByteArray(Charsets.UTF_8));f.finishWrite(stream)}
        catch(e:Exception){f.failWrite(stream);throw e}
        generation++;if(resume)resumes++ else blocks++;lastReason=reason
    }
    private fun measure():StorageSnapshot {
        var bytes=0L;var count=0;var files=0
        val scopes=linkedMapOf<String,Long>();val categories=linkedMapOf<String,Long>()
        val prefix=root.path.trimEnd(File.separatorChar)+File.separator
        fun visit(file:File,depth:Int,a:android.system.StructStat){
            check(depth<=64 && ++count<=maxEntries)
            if(OsConstants.S_ISDIR(a.st_mode)){
                // Resolve a whole directory before charging any entries. A writer can publish an
                // atomic replacement between listFiles and lstat, including over an old name.
                var resolved:List<Pair<File,android.system.StructStat>>?=null
                for(attempt in 1..3){
                    val children=listChildren(file) ?: error("unreadable")
                    check(children.size<=maxEntries-count)
                    try {
                        resolved=children.map { it to Os.lstat(it.path) }
                        break
                    } catch(e:android.system.ErrnoException) {
                        if(e.errno!=OsConstants.ENOENT || attempt==3)throw e
                    }
                }
                checkNotNull(resolved).forEach { (child,stat)->visit(child,depth+1,stat) }
            } else {
                // lstat never follows links. Sockets, symlinks and unreadable entries still block collection.
                check(OsConstants.S_ISREG(a.st_mode));files++;val size=a.st_size;check(size>=0);bytes=Math.addExact(bytes,size)
                val path=file.path.substring(prefix.length)
                if(path.startsWith("delivery/queues/") || path.contains("/delivery/queues/")){
                    val parts=path.split('/')
                    val q=parts.indexOf("queues")
                    if(q>=1 && parts[q-1]=="delivery" && parts.size>q+3){val key=parts.subList(q+1,q+4).joinToString("/");scopes[key]=Math.addExact(scopes[key]?:0,size)}
                }
                val name=file.name
                val category=when {
                    name.endsWith("-wal") || name.endsWith("-shm") || name.endsWith("-journal")->"db_auxiliary"
                    name.endsWith(".pending") || name.endsWith(".tmp") || name.endsWith(".bak") || name.endsWith(".new")->"temporary_or_backup"
                    name=="queue.sqlite3"->"queue_database"
                    name=="callbacks.bin"->"callback_journal"
                    else->"other_managed_files"
                }
                categories[category]=Math.addExact(categories[category]?:0,size)
            }
        }
        // Transient disappearing SQLite/cache files retry; any unresolved scan error blocks new collection.
        visit(root,0,Os.lstat(root.path));val available=freeSpace();check(available>=0)
        return StorageSnapshot(bytes,available,files,scopes,categories,true)
    }
    @Volatile private var measuredAt=0L
    @Synchronized fun refreshIfDue():StorageSnapshot {
        val age=android.os.SystemClock.elapsedRealtime()-measuredAt
        return if(state.complete && age in 0 until 60000)state else refresh()
    }
    @Synchronized fun refresh():StorageSnapshot {
        releaseCredit()
        // Reset before scanning so writes concurrent with this inventory remain conservatively counted.
        growth.set(0)

        var measured:StorageSnapshot?=null
        repeat(3){if(measured==null)measured=runCatching{measure()}.getOrNull()}
        val m=measured ?: StorageSnapshot()
        val reason=when {
            !auditHealthy->"audit_unconfirmed"
            !m.complete->"measurement_failed"
            m.bytes>=hard || reserved>=hard-m.bytes->"managed_limit"
            m.freeBytes<minimumFree || reserved>m.freeBytes-minimumFree->"device_free_low"
            else->"ok"
        }
        if(reason!="ok") {
            latched=true
            if(auditHealthy && lastReason!=reason)try{event(reason,false)}catch(_:Exception){auditHealthy=false}
        }
        val level=if(reason!="ok")"BLOCKED" else if(m.bytes+reserved>=warn)"WARNING" else "NORMAL"
        state=m.copy(level=level,reason=if(reason!="ok")reason else if(latched)"user_review_required" else "ok",reserved=reserved,collectionAllowed=reason=="ok" && !latched)
        measuredAt=android.os.SystemClock.elapsedRealtime()
        return state
    }
    @Volatile var profileMiB=256
        private set
    fun availableForStart()=freeSpace()
    @Synchronized fun activateProfile(mib:Int){
        check(PhoneProfile.canStart(mib,freeSpace())){"profile_free_space"}
        hard=PhoneProfile.limit(mib);warn=if(mib==256)192*MIB else PhoneProfile.warning(mib)
        maxEntries=100000*(mib/256);profileMiB=mib
        check(resumeByUser().collectionAllowed){"profile_storage_blocked"}
    }
    fun snapshot()=state
    /** Only previously admitted video and receipt writes use this bounded maintenance check. */
    fun videoWriteSpace(bytes:Long):Boolean {
        require(bytes in 1..2*MIB)
        val at=measuredAt;val s=state
        if(at>0 && android.os.SystemClock.elapsedRealtime()-at in 0..60000 && s.complete &&
            s.collectionAllowed && s.bytes+s.reserved+growth.get()+16*MIB<hard &&
            freeSpace()>=minimumFree+s.reserved+32*MIB+bytes){growth.addAndGet(bytes);return true}
        requireMaintenanceSpace(bytes);return false
    }
    /** Recovery preparation must not append even a pause event to an original audit. */
    @Synchronized fun pauseForOperatorRecovery(){releaseCredit();latched=true;state=state.copy(collectionAllowed=false,reason="operator_recovery_hold")}
    /** Independent read-only measurement: audit health never gates recovery, but unknown/low space does. */
    @Synchronized fun requireRecoverySpace(expectedAdditional:Long=16*MIB):StorageSnapshot {
        require(expectedAdditional in 0..512*MIB);latched=true;check(reserved==0L){"capacity_recovery_inflight"}
        var measured:StorageSnapshot?=null;repeat(3){if(measured==null)measured=runCatching{measure()}.getOrNull()}
        val m=measured ?: StorageSnapshot();val needed=maxOf(minimumFree,Math.addExact(expectedAdditional,16*MIB))
        state=m.copy(level=if(m.complete && m.freeBytes>=needed)"NORMAL" else "BLOCKED",reason="operator_recovery_hold",collectionAllowed=false)
        check(m.complete && m.freeBytes>=needed){"capacity_recovery_space_unconfirmed"};return state
    }
    @Synchronized fun recoverAuditByUser(confirmed:Boolean,id:String,checkpoint:(String)->Unit={}):JSONObject {
        check(confirmed){"operator_confirmation_required"};pauseForOperatorRecovery();requireRecoverySpace()
        if(auditRecovery.matches(id))try{audit=auditRecovery.selected();loadAudit();auditHealthy=true;return JSONObject().put("phase","complete").put("already_committed",true).put("collection_allowed",false)}catch(_:Exception){}
        auditHealthy=false
        try{audit=auditRecovery.create(id,{requireRecoverySpace()},checkpoint);loadAudit();auditHealthy=true}
        catch(e:Exception){lastReason="audit_unconfirmed";state=state.copy(level="BLOCKED",reason=lastReason,collectionAllowed=false);throw e}
        // No refresh/event here: creation is the only mutation and no collection is armed.
        return JSONObject().put("phase","complete").put("already_committed",false).put("collection_allowed",false)
    }
    fun pauseForTransition()=pauseForWriteFailure("scope_transition")
    @Synchronized private fun pauseForWriteFailure(reason:String) {
        latched=true
        if(auditHealthy)try{event(reason,false)}catch(_:Exception){auditHealthy=false}
        refresh()
    }
    @Synchronized fun resumeByUser():StorageSnapshot {
        val s=refresh();check(s.complete && s.level!="BLOCKED" && auditHealthy){"Storage review required"}
        try{event("user_resume",true)}catch(e:Exception){auditHealthy=false;latched=true;refresh();throw e}
        latched=false;return refresh()
    }
    @Synchronized private fun reserve(amount:Long):Long {
        return reserveFrom(amount,refresh())
    }
    private fun reserveFrom(amount:Long,s:StorageSnapshot):Long {
        require(amount in 1..16*MIB)
        check(s.collectionAllowed){"New collection paused"}
        val reason=when {
            amount>hard-s.bytes-reserved->"projected_managed_limit"
            amount>s.freeBytes-minimumFree-reserved->"device_free_low"
            else->null
        }
        if(reason!=null){latched=true;try{event(reason,false)}catch(_:Exception){auditHealthy=false};refresh();throw DeliveryFailure("storage_admission_blocked")}
        reserved=Math.addExact(reserved,amount);state=state.copy(reserved=reserved);return amount
    }
    fun <T> newCollection(amount:Long=NEW_WRITE_RESERVE,action:()->T):T {
        val lease=reserve(amount)
        try{return action()}
        catch(e:Exception){pauseForWriteFailure("write_failed");throw e}
        finally{synchronized(this){reserved-=lease;check(reserved>=0);refresh()}}
    }
    @Synchronized private fun fieldReservation(amount:Long){
        require(amount in 1..2*MIB)
        val now=android.os.SystemClock.elapsedRealtime()
        val safety=2*MIB
        val projected=state.bytes+reserved+growth.get()
        if(state.collectionAllowed && !latched && auditHealthy && fieldCredit>=amount && now<creditUntil &&
            projected+safety<hard && !(state.level=="NORMAL" && projected>=warn) &&
            freeSpace()>=minimumFree+reserved+safety){
            fieldCredit-=amount
            return
        }
        val current=refresh()
        val margin=minOf(hard-current.bytes-reserved,current.freeBytes-minimumFree-reserved)
        val grant=if(margin>=4*MIB && current.bytes+2*MIB< (if(current.level=="NORMAL")warn else hard))2*MIB else amount
        reserveFrom(grant,current)
        fieldCredit=grant-amount
        creditUntil=now+15000
    }
    /** Only bounded telemetry files and physically preallocated PCM segments draw from this lease. */
    fun <T> fieldCollection(amount:Long,action:()->T):T{
        fieldReservation(amount)
        try{return action()}
        catch(e:Exception){pauseForWriteFailure("write_failed");throw e}
        finally{synchronized(this){
            reserved-=amount;check(reserved>=0)
            growth.addAndGet(amount);state=state.copy(reserved=reserved)
        }}
    }
    /** A second encrypted representation of already admitted data still needs managed and physical headroom. */
    fun <T> retainedWrite(amount:Long,action:()->T):T {
        require(amount in 1..16*MIB)
        synchronized(this){
            val age=android.os.SystemClock.elapsedRealtime()-measuredAt
            val s=if(state.complete && age in 0..60000)state else refresh()
            check(s.complete && auditHealthy && amount<=freeSpace()-minimumFree-reserved){"audio_recovery_space_required"}
            reserved+=amount
        }
        try{return action()}finally{synchronized(this){reserved-=amount;growth.addAndGet(amount)}}
    }
    /** Explicit bounded teacher notes/snapshots; same hard/free limits, never unpause sensor capture. */
    fun <T> manualRecord80(amount:Long,action:()->T):T {
        require(amount in 1..256*1024L)
        synchronized(this){
            val s=refresh()
            check(s.complete && auditHealthy && amount<=hard-s.bytes-reserved && amount<=freeSpace()-minimumFree-reserved){"manual_record_storage_full_preserved"}
            reserved+=amount
        }
        try{return action()}finally{synchronized(this){reserved-=amount;growth.addAndGet(amount)}}
    }
    /** Existing data transmission, recovery and bounded terminal markers do not consume new-collection admission. */
    @Synchronized fun requireMaintenanceSpace(expectedAdditional:Long=2*MIB) {
        require(expectedAdditional>=0 && expectedAdditional<=512*MIB)
        val age=android.os.SystemClock.elapsedRealtime()-measuredAt
        val s=if(state.complete && age in 0 until 60000)state else refresh()
        val needed=maxOf(minimumFree,Math.addExact(expectedAdditional,16*MIB))
        if(!(s.complete && auditHealthy && freeSpace()>=needed+reserved)){
            pauseForWriteFailure("write_reserve_low");throw DeliveryFailure("storage_write_reserve_low")
        }
        growth.addAndGet(expectedAdditional)
    }
    fun message():String {
        val s=state
        val reason=when {
            !s.complete->"전체 저장량을 확인할 수 없어 새 수집을 중단했습니다."
            s.level=="BLOCKED"->"저장 한도 또는 여유 공간을 확인해야 하므로 새 수집을 중단했습니다."
            !s.collectionAllowed->"새 수집은 일시정지 상태입니다. 저장 공간 재확인 후 직접 허용해 주세요."
            s.level=="WARNING"->"저장량이 경고 기준에 도달했습니다."
            else->"새 수집이 허용되어 있습니다."
        }
        return reason+" 기존 미확인 기록은 자동 삭제하지 않습니다."
    }
}
