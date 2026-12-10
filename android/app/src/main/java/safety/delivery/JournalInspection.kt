package safety.delivery

import org.json.JSONArray
import org.json.JSONObject
import safety.sender.SenderCore
import safety.sender.SourceBinding
import safety.capture.CallbackJournal
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Inspection never opens CallbackJournal: its constructor creates a writer lock
 * and can recover interrupted capture. This reader creates no files and never
 * replays, prunes, enqueues, or changes callback tickets. Counts concern committed
 * journal records, not server receipt or student safety confirmation. */
object JournalInspection {
    private const val MAX_BYTES=262144
    private class Unreadable(val reason:String):IllegalStateException(reason)
    private fun requireReadable(value:Boolean,reason:String){if(!value)throw Unreadable(reason)}
    private fun safe(root:File,f:File):File {
        requireReadable(f.absoluteFile==f.canonicalFile && f.canonicalPath.startsWith(root.canonicalPath+File.separator),"journal_path_invalid")
        var p:File?=f
        while(p!=null && p!=root){requireReadable(!Files.isSymbolicLink(p.toPath()),"journal_path_invalid");p=p.parentFile}
        requireReadable(p==root,"journal_path_invalid");return f
    }
    fun hasEvidence(rawRoot:File,binding:SourceBinding):Boolean {
        val root=rawRoot.canonicalFile
        val dir=safe(root,File(AndroidQueueStore.directory(root,binding),"sdk-journal"))
        return safe(root,File(dir,"callbacks.bin")).exists() || pendingEvidence(root,dir).first>0
    }
    /** Unknown/partial stages are counted as files only, never replayed or counted
     * as committed rows. Existing legacy callbacks.pending remains untouched. */
    private fun pendingEvidence(root:File,dir:File):Pair<Int,Long> {
        val directory=try{Files.readAttributes(dir.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)}
            catch(_:NoSuchFileException){return 0 to 0L}
        requireReadable(directory.isDirectory && !directory.isSymbolicLink,"journal_path_invalid")
        var entries=0;var count=0;var bytes=0L
        Files.newDirectoryStream(dir.toPath()).use { children ->
            for(path in children){
                requireReadable(++entries<=64,"journal_directory_limit")
                if(CallbackJournal.isPendingName(path.fileName.toString())){
                    val file=safe(root,path.toFile())
                    val attrs=Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
                    requireReadable(attrs.isRegularFile && !attrs.isSymbolicLink,"journal_path_invalid")
                    count++;bytes=Math.addExact(bytes,attrs.size())
                }
            }
        }
        return count to bytes
    }
    private fun unknown(queueAvailable:Boolean,error:String,pending:Boolean,count:Int?,bytes:Long?)=JSONObject()
        .put("status","unreadable").put("error",error).put("journal_total",JSONObject.NULL)
        .put("queue_not_applied",JSONObject.NULL).put("identity_conflict",JSONObject.NULL)
        .put("queue_applied",JSONObject.NULL).put("queue_available",queueAvailable)
        .put("pending_file",pending).put("pending_files",count ?: JSONObject.NULL)
        .put("pending_bytes",bytes ?: JSONObject.NULL).put("rows",JSONArray())

    /** knownIdentities must come from a validated, read-only queue snapshot,
     * including compacted receipt identities. null means comparison unavailable,
     * never an empty queue. Row counts (maximum 128) include physical duplicates. */
    fun inspect(rawRoot:File,binding:SourceBinding,knownIdentities:Map<String,String>?):JSONObject {
        val root=rawRoot.canonicalFile;var pending=false;var pendingCount:Int?=null;var pendingBytes:Long?=null
        return try {
            val dir=safe(root,File(AndroidQueueStore.directory(root,binding),"sdk-journal"))
            val file=safe(root,File(dir,"callbacks.bin"));val preserved=pendingEvidence(root,dir)
            pendingCount=preserved.first;pendingBytes=preserved.second;pending=preserved.first>0
            if(!file.exists()){
                requireReadable(!pending,"journal_uncommitted_only")
                requireReadable(!dir.exists() || dir.isDirectory,"journal_path_invalid")
                JSONObject().put("status","absent").put("error",JSONObject.NULL).put("journal_total",0)
                    .put("queue_not_applied",if(knownIdentities==null)JSONObject.NULL else 0)
                    .put("identity_conflict",if(knownIdentities==null)JSONObject.NULL else 0)
                    .put("queue_applied",if(knownIdentities==null)JSONObject.NULL else 0)
                    .put("queue_available",knownIdentities!=null).put("pending_file",false)
                    .put("pending_files",0).put("pending_bytes",0).put("rows",JSONArray())
            } else {
                requireReadable(file.isFile && file.length() in 1..MAX_BYTES.toLong(),"journal_size_invalid")
                val owner=safe(root,File(dir,"writer.lock"))
                requireReadable(owner.isFile,"journal_owner_missing")
                FileInputStream(owner).use { input ->
                    val lock=try{input.channel.tryLock(0,Long.MAX_VALUE,true)}catch(_:java.nio.channels.OverlappingFileLockException){null}
                    requireReadable(lock!=null,"journal_busy")
                    try {
                        val bytes=file.inputStream().use { source ->
                            val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096)
                            while(out.size()<=MAX_BYTES){val n=source.read(buffer,0,minOf(buffer.size,MAX_BYTES+1-out.size()));if(n<0)break;out.write(buffer,0,n)}
                            out.toByteArray()
                        }
                        requireReadable(bytes.size in 1..MAX_BYTES,"journal_size_invalid")
                        val records=parse(bytes)
                        val identities=records.map { raw ->
                            val envelope=MetaStatusEnvelope.parse(raw,binding)
                            envelope.requestId.toString() to SenderCore.digest(binding,envelope.requestId,envelope.body())
                        }
                        val duplicates=identities.groupingBy{it.first}.eachCount().filterValues{it>1}.keys
                        val rows=identities.mapIndexed { index,(id,digest) ->
                            val prior=knownIdentities?.get(id)
                            val state=when {
                                id in duplicates->"identity_conflict"
                                knownIdentities==null->"queue_unavailable"
                                prior==null->"queue_not_applied"
                                prior!=digest->"identity_conflict"
                                else->"queue_applied"
                            }
                            JSONObject().put("index",index+1).put("request_id",id).put("digest",digest).put("status",state)
                        }
                        JSONObject().put("status","ok").put("error",JSONObject.NULL).put("journal_total",rows.size)
                            .put("queue_not_applied",if(knownIdentities==null)JSONObject.NULL else rows.count{it.getString("status")=="queue_not_applied"})
                            .put("identity_conflict",if(knownIdentities==null)JSONObject.NULL else rows.count{it.getString("status")=="identity_conflict"})
                            .put("queue_applied",if(knownIdentities==null)JSONObject.NULL else rows.count{it.getString("status")=="queue_applied"})
                            .put("queue_available",knownIdentities!=null).put("pending_file",pending)
                            .put("pending_files",pendingCount).put("pending_bytes",pendingBytes).put("rows",JSONArray(rows))
                    } finally {lock!!.release()}
                }
            }
        } catch(e:Exception) {unknown(knownIdentities!=null,(e as? Unreadable)?.reason ?: "journal_unreadable",pending,pendingCount,pendingBytes)}
    }
    private fun parse(bytes:ByteArray):List<String> = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        fun bool(){requireReadable(input.readUnsignedByte() in 0..1,"journal_format_invalid")}
        val format=input.readInt();requireReadable(format==0x53414631 || format==0x53414632,"journal_format_invalid")
        val ticket=input.readUTF();if(ticket.isNotEmpty())UUID.fromString(ticket)
        bool();requireReadable(input.readInt() in 0..2,"journal_format_invalid");bool()
        requireReadable(input.readUTF().length<=80,"journal_format_invalid")
        val count=input.readInt();requireReadable(count in 0..128,"journal_record_limit")
        val records=List(count){input.readUTF().also{requireReadable(it.length<=2048,"journal_record_limit")}}
        if(format==0x53414632){
            val generation=input.readLong();val runs=input.readLong();val pruned=input.readLong();val lastCount=input.readInt();val selection=input.readUTF()
            requireReadable(generation>=0 && runs in 0..generation && pruned>=0 && lastCount in 0..32 && pruned>=lastCount,"journal_retention_invalid")
            requireReadable((runs==0L && lastCount==0 && selection.isEmpty()) || (runs>0 && lastCount>0 && selection.matches(Regex("[0-9a-f]{64}"))),"journal_retention_invalid")
        }
        requireReadable(input.read()==-1,"journal_trailing_bytes");records
    }
}
