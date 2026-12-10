package safety.media

import java.io.*
import java.util.UUID
import java.security.MessageDigest

data class NativeFrame(val pts:Long,val width:Int,val height:Int,val config:Boolean,val bytes:ByteArray)
data class MediaPacket(val stream:UUID,val sequence:Long,val terminal:Boolean,val frames:List<NativeFrame>) {
    companion object {
        const val MAX=524288
        fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        fun decode(bytes:ByteArray):MediaPacket {
            require(bytes.size in 31..MAX)
            val d=DataInputStream(ByteArrayInputStream(bytes));require(d.readInt()==0x53535631)
            val stream=UUID(d.readLong(),d.readLong());val seq=d.readLong();val end=d.readUnsignedByte();val count=d.readUnsignedShort()
            require(seq in 0..1000000 && end in 0..1 && count in 0..32 && (end==1)==(count==0))
            val frames=(0 until count).map {
                val pts=d.readLong();val w=d.readUnsignedShort();val h=d.readUnsignedShort();val config=d.readUnsignedByte();val length=d.readInt()
                require(pts>=0 && (w to h) in setOf(720 to 1280,1280 to 720,504 to 896,896 to 504,360 to 640,640 to 360) && config in 0..1 && length in 1..(MAX-48) && length<=d.available())
                NativeFrame(pts,w,h,config==1,ByteArray(length).also{d.readFully(it)})
            }
            require(d.available()==0);return MediaPacket(stream,seq,end==1,frames)
        }
    }
    fun encode():ByteArray {
        val out=ByteArrayOutputStream();DataOutputStream(out).use{d->
            d.writeInt(0x53535631);d.writeLong(stream.mostSignificantBits);d.writeLong(stream.leastSignificantBits)
            d.writeLong(sequence);d.writeByte(if(terminal)1 else 0);d.writeShort(frames.size)
            frames.forEach{d.writeLong(it.pts);d.writeShort(it.width);d.writeShort(it.height);d.writeByte(if(it.config)1 else 0);d.writeInt(it.bytes.size);d.write(it.bytes)}
        }
        return out.toByteArray().also{decode(it)}
    }
}

/** Append-only spool. Incomplete writes and unconfirmed packets are retained, never removed. */
class MediaSpool(private val root:File,private val syncDirectory:(File)->Unit={}) {
    // This process is the sole writer. Verify disk receipts once on reopen, then update the
    // in-memory index only after a durable commit; never reread all confirmed video per send.
    private val usedSequences=mutableMapOf<File,MutableSet<String>>()
    private var pendingIndex:MutableList<File>?=null
    private var indexedBytes=0L
    @Volatile private var pendingSummary:Pair<Int,Long>?=null
    fun indexedPending():Pair<Int,Long>?=pendingSummary
    private fun publishSummary(){pendingSummary=pendingIndex?.let{it.size to indexedBytes}}
    init {check(root.mkdirs() || root.isDirectory)}
    /** Run once before starting either worker's first transmission. Never skip an ambiguous sequence. */
    @Synchronized fun recoverInterrupted(beforeWrite:()->Unit):Int {
        val dirs=root.listFiles() ?: error("media_inventory_failed")
        check(dirs.size<=1000)
        val unfinished=mutableListOf<MediaPacket>()
        for(dir in dirs){
            val stream=UUID.fromString(dir.name)
            check(dir.isDirectory && stream.toString()==dir.name)
            val entries=dir.listFiles() ?: error("media_inventory_failed")
            // A temporary acknowledgement is never proof. Keep the interrupted write for
            // inspection and ask the server for the receipt again using the committed bytes.
            for(temp in entries.filter{it.name.endsWith(".ssv.ack.pending")}){
                val original=File(dir,temp.name.removeSuffix(".ack.pending"))
                check(temp.isFile && original.isFile)
                read(original)
                beforeWrite()
                val saved=File(root.parentFile,"media-interrupted-receipts")
                check(saved.isDirectory || saved.mkdirs())
                val copy=File(saved,"${dir.name}-${temp.name}-${UUID.randomUUID()}")
                check(!copy.exists() && temp.renameTo(copy))
                syncDirectory(saved);syncDirectory(dir);syncDirectory(root.parentFile!!)
            }
            val files=dir.listFiles() ?: error("media_inventory_failed")
            check(files.size<=50000 && files.all{it.isFile})
            val note=File(dir,"interrupted-v064")
            val payloads=files.filter{it.name.endsWith(".ssv")}.sortedBy{it.name}
            val names=payloads.mapTo(hashSetOf()){it.name}
            check(files.all{it.name in names || it==note || (it.name.endsWith(".ack") && it.name.removeSuffix(".ack") in names)}){"media_partial_write_preserved"}
            var ended=false
            for((i,file) in payloads.withIndex()){
                val bytes=read(file);val terminal=bytes[28].toInt()==1
                check(!ended && file.name.startsWith("%07d-".format(i)) && (!terminal || i>0)){"media_sequence_uncertain"}
                val ack=File(file.path+".ack")
                if(ack.exists())check(ack.length()==64L && ack.readText()==file.name.substringAfter('-').removeSuffix(".ssv"))
                ended=terminal
            }
            val next=if(ended)payloads.size-1 else payloads.size
            val evidence="interruption_observed\n$stream\n$next\n"
            if(note.exists())check(payloads.isNotEmpty() && note.length()<=128 && note.readText()==evidence)
            if(!ended && payloads.isNotEmpty())unfinished.add(MediaPacket(stream,next.toLong(),true,emptyList()))
        }
        for(packet in unfinished){
            beforeWrite()
            val dir=File(root,packet.stream.toString());val note=File(dir,"interrupted-v064")
            if(!note.exists()){
                val tmp=File(dir,"interrupted-v064.pending")
                check(tmp.createNewFile())
                FileOutputStream(tmp).use{it.write("interruption_observed\n${packet.stream}\n${packet.sequence}\n".toByteArray());it.fd.sync()}
                check(tmp.renameTo(note));syncDirectory(dir)
            }
            commit(packet)
        }
        return unfinished.size
    }
    @Synchronized fun commit(packet:MediaPacket):File {
        val bytes=packet.encode();val dir=File(root,packet.stream.toString());check(dir.mkdirs() || dir.isDirectory)
        val prefix="%07d-".format(packet.sequence)
        val sequences=usedSequences.getOrPut(dir){
            (dir.list() ?: error("media_inventory_failed")).mapTo(mutableSetOf()){it.take(8)}
        }
        check(prefix !in sequences){"media_identity_exists"}
        val file=File(dir,prefix+MediaPacket.digest(bytes)+".ssv");val pending=File(file.path+".pending")
        check(!file.exists() && !pending.exists()){"media_identity_exists"}
        try {
            FileOutputStream(pending).use{it.write(bytes);it.fd.sync()}
            check(pending.renameTo(file)){"media_commit_unconfirmed"};syncDirectory(dir);syncDirectory(root)
            sequences.add(prefix);pendingIndex?.let{it.add(file);indexedBytes+=bytes.size;publishSummary()}
        }catch(e:Exception){usedSequences.remove(dir);pendingIndex=null;publishSummary();throw e}
        return file
    }
    @Synchronized fun nextPending():File? {
        if(pendingIndex==null)pending()
        return pendingIndex?.firstOrNull()
    }
    @Synchronized fun hasConfirmedDigest(digest:String):Boolean {
        val ack=root.walkTopDown().maxDepth(2).firstOrNull{it.isFile && it.name.endsWith("-$digest.ssv.ack")} ?: return false
        return ack.length()==64L && ack.readText()==digest && MediaPacket.digest(read(File(ack.path.removeSuffix(".ack"))))==digest
    }
    @Synchronized fun pending():List<File> {
        pendingIndex?.let{return it.toList()}
        val dirs=root.listFiles() ?: error("media_inventory_failed");check(dirs.size<=1000)
        val result=dirs.sortedBy{it.name}.flatMap{dir->
            UUID.fromString(dir.name);check(dir.isDirectory)
            val files=dir.listFiles() ?: error("media_inventory_failed");check(files.size<=50000)
            check(files.none{it.name.endsWith(".pending")}){"media_partial_write_preserved"}
            files.filter{it.name.endsWith(".ssv")}.sortedBy{it.name}.filter{f->
                val ack=File(f.path+".ack")
                if(!ack.exists())true else {check(ack.length()==64L && ack.readText()==MediaPacket.digest(read(f))){"media_receipt_corrupt"};false}
            }
        }
        indexedBytes=result.sumOf{it.length()};pendingIndex=result.toMutableList();publishSummary();return result
    }
    fun read(file:File):ByteArray {
        check(file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) && file.length() in 31..MediaPacket.MAX.toLong())
        check(file.name.matches(Regex("[0-9]{7}-[0-9a-f]{64}\\.ssv")))
        return file.readBytes().also{
            val packet=MediaPacket.decode(it)
            check(file.name=="%07d-".format(packet.sequence)+MediaPacket.digest(it)+".ssv" && file.parentFile!!.name==packet.stream.toString()){"media_packet_corrupt"}
        }
    }
    @Synchronized fun confirm(file:File,digest:String) {
        check(digest==MediaPacket.digest(read(file)))
        val ack=File(file.path+".ack");if(ack.exists()){check(ack.readText()==digest);return}
        val pending=File(ack.path+".pending");check(!pending.exists())
        try {
            FileOutputStream(pending).use{it.write(digest.toByteArray());it.fd.sync()}
            check(pending.renameTo(ack));syncDirectory(file.parentFile!!)
            if(pendingIndex?.remove(file)==true){indexedBytes-=file.length();publishSummary()}
        }catch(e:Exception){pendingIndex=null;publishSummary();throw e}
    }
}
