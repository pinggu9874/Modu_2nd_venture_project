package safety.capture

import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.camera.types.StreamState
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.channels.FileChannel
import java.nio.channels.Channels
import java.util.UUID
import java.security.MessageDigest

class JournalBusyException:IllegalStateException("Diagnostic writer already active")
data class JournalRetentionStats(val generation:Long,val runs:Long,val pruned:Long,val lastCount:Int,val lastSelectionDigest:String)

/** Bounded private diagnostic journal. No media/token input and no networking. */
class CallbackJournal(private val directory: File, private val limit: Int = 128,
    private val recoverOnOpen:Boolean=true, private val checkpoint:(String)->Unit={}) : Closeable {
    companion object {
        const val MAX_PENDING_FILES=16
        const val MAX_PENDING_BYTES=4194304L
        const val MAX_JOURNAL_BYTES=262144L
        fun isPendingName(name:String)=name=="callbacks.pending" || (name.startsWith("callbacks.") && name.endsWith(".pending"))
    }
    private data class Snapshot(val ticket: UUID? = null, val active: Boolean = false,
        val permission: Int = 0, val seenStream: Boolean = false, val last: String = "",
        val records: List<String> = emptyList(),val generation:Long=0,val pruneRuns:Long=0,
        val pruned:Long=0,val lastPruneCount:Int=0,val lastSelectionDigest:String="")
    private val lockFile: RandomAccessFile
    private val lock: java.nio.channels.FileLock
    private val target = File(directory,"callbacks.bin")
    private var snapshot = Snapshot()
    private var closed = false
    init {
        require(limit in 2..128)
        require(directory.mkdirs() || directory.isDirectory)
        lockFile = RandomAccessFile(File(directory,"writer.lock"),"rw")
        try { lock = lockFile.channel.tryLock() ?: throw JournalBusyException() }
        catch (e: Exception) { lockFile.close(); if(e is java.nio.channels.OverlappingFileLockException)throw JournalBusyException();throw e }
        try {
            if (target.exists()) snapshot = read()
            // A process restart invalidates all old callback tickets, once and durably.
            if (recoverOnOpen) recoverInterrupted()
        } catch (e: Exception) { lock.release(); lockFile.close(); throw e }
    }
    private fun read(): Snapshot {
        require(target.length() <= 262144)
        return DataInputStream(FileInputStream(target)).use { input ->
            val format=input.readInt();require(format==0x53414631 || format==0x53414632)
            val raw=input.readUTF(); val ticket=if(raw.isEmpty()) null else UUID.fromString(raw)
            val active=input.readBoolean(); val permission=input.readInt(); require(permission in 0..2)
            val seen=input.readBoolean(); val last=input.readUTF(); require(last.length<=80)
            val count=input.readInt(); require(count in 0..limit)
            val records=List(count) { input.readUTF().also { require(it.length<=2048 && it.contains("\"fixture_only\":true")) } }
            val generation=if(format==0x53414632)input.readLong() else 0L
            val runs=if(format==0x53414632)input.readLong() else 0L
            val pruned=if(format==0x53414632)input.readLong() else 0L
            val lastCount=if(format==0x53414632)input.readInt() else 0
            val selection=if(format==0x53414632)input.readUTF() else ""
            require(generation>=0 && runs in 0..generation && pruned>=0 && lastCount in 0..32 && pruned>=lastCount)
            require((runs==0L && lastCount==0 && selection.isEmpty()) || (runs>0 && lastCount>0 && selection.matches(Regex("[0-9a-f]{64}"))))
            require(input.read()==-1)
            Snapshot(ticket,active,permission,seen,last,records,generation,runs,pruned,lastCount,selection)
        }
    }
    private fun save(next: Snapshot) {
        check(!closed)
        check(snapshot.generation<Long.MAX_VALUE)
        // Failed/legacy stages are evidence, not reusable scratch files. Never
        // promote, parse, prune, truncate or delete them as a side effect of save.
        var pendingCount=0;var pendingBytes=0L;var entries=0
        Files.newDirectoryStream(directory.toPath()).use { children ->
            for(path in children){
                check(++entries<=64){"Journal directory inspection limit; review preserved files"}
                if(isPendingName(path.fileName.toString())){
                    val attrs=Files.readAttributes(path,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
                    check(attrs.isRegularFile && !attrs.isSymbolicLink){"Pending journal path requires review"}
                    pendingCount++;pendingBytes=Math.addExact(pendingBytes,attrs.size())
                    check(pendingCount<MAX_PENDING_FILES && pendingBytes<=MAX_PENDING_BYTES-MAX_JOURNAL_BYTES){"Pending journal preservation limit; review before more writes"}
                }
            }
        }
        val committed=next.copy(generation=snapshot.generation+1)
        val bytes=ByteArrayOutputStream().also { buffer ->
            val out=DataOutputStream(buffer)
            out.writeInt(0x53414632); out.writeUTF(committed.ticket?.toString() ?: "")
            out.writeBoolean(committed.active); out.writeInt(committed.permission); out.writeBoolean(committed.seenStream)
            out.writeUTF(committed.last); out.writeInt(committed.records.size)
            committed.records.forEach { out.writeUTF(it) }
            out.writeLong(committed.generation);out.writeLong(committed.pruneRuns);out.writeLong(committed.pruned)
            out.writeInt(committed.lastPruneCount);out.writeUTF(committed.lastSelectionDigest)
            out.flush()
        }.toByteArray()
        check(bytes.size<=MAX_JOURNAL_BYTES){"Journal replacement size limit"}
        val temporary=File(directory,"callbacks.${UUID.randomUUID()}.pending")
        FileChannel.open(temporary.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE).use { channel ->
            checkpoint("journal_after_create")
            val out=Channels.newOutputStream(channel);val prefix=minOf(64,bytes.size)
            out.write(bytes,0,prefix);checkpoint("journal_after_prefix")
            out.write(bytes,prefix,bytes.size-prefix);out.flush();channel.force(true)
        }
        // Unsupported atomic replacement fails closed; never truncate the committed journal.
        checkpoint("journal_before_replace")
        Files.move(temporary.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        snapshot=committed
        checkpoint("journal_after_replace")
    }
    private fun append(next: Snapshot, failure: CaptureFailure? = null) {
        check(snapshot.records.size < limit) { "Diagnostic journal full; export/review before reset" }
        val record=CaptureRecord.mediaFixture(UUID.randomUUID(),MediaKind.VIDEO,true,null,CaptureClock.Unknown,failure)
        save(next.copy(records=snapshot.records+record.toJson()))
    }
    @Synchronized fun begin(ticket: UUID) {
        check(!closed)
        if (snapshot.active && snapshot.ticket==ticket) return
        check(!snapshot.active) { "Cancel previous attempt first" }
        append(snapshot.copy(ticket=ticket,active=true,permission=0,seenStream=false,last="begin"))
    }
    @Synchronized fun permission(ticket: UUID, status: PermissionStatus) {
        if (!accepts(ticket)) return
        require(status==PermissionStatus.Granted || status==PermissionStatus.Denied)
        val p=if(status==PermissionStatus.Granted) 1 else 2
        val key="permission:$p"; if(snapshot.last==key) return
        append(snapshot.copy(permission=p,last=key),if(p==2) CaptureFailure.PERMISSION_DENIED else null)
    }
    @Synchronized fun stream(ticket: UUID, state: StreamState) {
        if (!accepts(ticket)) return
        val key="stream:${state.name}"; if(snapshot.last==key) return
        val terminal=state==StreamState.CLOSED || state==StreamState.STOPPED && snapshot.seenStream
        val failure=when { snapshot.permission==2 -> CaptureFailure.PERMISSION_DENIED
            terminal -> CaptureFailure.DISCONNECTED; else -> null }
        append(snapshot.copy(last=key,active=!terminal,
            seenStream=snapshot.seenStream || state!=StreamState.STOPPED),failure)
    }
    @Synchronized fun fail(ticket: UUID) {
        if(accepts(ticket)) append(snapshot.copy(active=false,last="failure"),CaptureFailure.CAPTURE_FAILED)
    }
    @Synchronized fun cancel(ticket: UUID) {
        if(accepts(ticket)) append(snapshot.copy(active=false,last="cancel"),CaptureFailure.DISCONNECTED)
    }
    @Synchronized fun records(): List<String> { check(!closed); return snapshot.records.toList() }
    /** Caller owns scope/ACK proof. Never modifies session state or the bytes of retained records. */
    @Synchronized fun pruneConfirmed(confirmed:(String)->Boolean, batch:Int=32):Int {
        check(!closed);require(batch in 1..32)
        val remove=mutableSetOf<Int>()
        snapshot.records.forEachIndexed { index,raw -> if(remove.size<batch && confirmed(raw))remove.add(index) }
        if(remove.isNotEmpty()){
            check(snapshot.pruneRuns<Long.MAX_VALUE && snapshot.pruned<Long.MAX_VALUE-remove.size)
            val selection=snapshot.records.filterIndexed{i,_->i in remove}.joinToString("\n")
            val digest=MessageDigest.getInstance("SHA-256").digest(selection.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
            save(snapshot.copy(records=snapshot.records.filterIndexed{i,_->i !in remove},pruneRuns=snapshot.pruneRuns+1,
                pruned=snapshot.pruned+remove.size,lastPruneCount=remove.size,lastSelectionDigest=digest))
        }
        return remove.size
    }
    /** Recovery-open allows ACK pruning before an interrupted marker needs its reserved slot. */
    @Synchronized fun recoverInterrupted() {
        check(!closed)
        if(snapshot.active)append(snapshot.copy(active=false,last="interrupted"),CaptureFailure.CAPTURE_FAILED)
    }
    @Synchronized fun retentionStats():JournalRetentionStats {
        check(!closed);return JournalRetentionStats(snapshot.generation,snapshot.pruneRuns,snapshot.pruned,snapshot.lastPruneCount,snapshot.lastSelectionDigest)
    }
    private fun accepts(ticket: UUID)=!closed && snapshot.active && snapshot.ticket==ticket
    @Synchronized override fun close() {
        if(!closed) { closed=true; lock.release(); lockFile.close() }
    }
}
