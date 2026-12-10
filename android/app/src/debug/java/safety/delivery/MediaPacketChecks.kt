package safety.media
import java.io.File
import java.util.UUID
import safety.sender.SourceBinding
import safety.sender.Modality
object MediaPacketChecks {
    @JvmStatic fun main(args:Array<String>) {
        val id=UUID.fromString("55000000-0000-4000-8000-000000000055")
        val frame=NativeFrame(123,720,1280,false,byteArrayOf(0,0,0,1,38,1,-128))
        val p=MediaPacket(id,0,false,listOf(frame));val raw=p.encode();val copy=MediaPacket.decode(raw)
        check(copy.stream==id && copy.sequence==0L && copy.frames.single().bytes.contentEquals(frame.bytes))
        check(raw.size==55)
        var checks=3
        for(bytes in listOf(byteArrayOf(),raw.copyOf(30),raw.copyOf(raw.size-1),raw+1,raw.copyOf().also{it[0]=0},raw.copyOf().also{it[28]=2})) {
            check(runCatching{MediaPacket.decode(bytes)}.isFailure);checks++
        }
        check(runCatching{MediaPacket(id,0,false,listOf(frame.copy(width=2203,height=2938))).encode()}.isFailure);checks++
        check(runCatching{MediaPacket(id,0,true,listOf(frame)).encode()}.isFailure);checks++
        val root=File(args[0],"media-spool-contract");check(!root.exists());val spool=MediaSpool(root)
        val f=spool.commit(p);check(f.readBytes().contentEquals(raw));checks++
        check(spool.pending()==listOf(f));checks++
        check(MediaSpool(root).pending()==listOf(f));checks++ // process restart, no inferred receipt
        check(runCatching{spool.commit(p)}.isFailure);check(f.readBytes().contentEquals(raw));checks+=2
        check(runCatching{spool.confirm(f,"0".repeat(64))}.isFailure);checks++
        spool.confirm(f,MediaPacket.digest(raw));check(MediaSpool(root).pending().isEmpty());checks++
        check(f.exists() && f.readBytes().contentEquals(raw));checks++ // confirmed bytes retained too
        check(spool.pending().isEmpty());checks++
        val next=spool.commit(MediaPacket(id,1,true,emptyList()));check(spool.pending()==listOf(next));checks++
        spool.confirm(next,MediaPacket.digest(next.readBytes()));check(spool.pending().isEmpty());checks++
        File(f.path+".ack").writeText("0".repeat(64));check(runCatching{MediaSpool(root).pending()}.isFailure);checks++
        val root2=File(args[0],"media-spool-partial");val second=MediaSpool(root2)
        val g=second.commit(p);File(g.path+".pending").writeText("partial")
        check(runCatching{second.pending()}.isFailure);check(g.readBytes().contentEquals(raw));checks+=2
        val binding=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
        val receipt="""{"protocol":"SSV1","id":"$id","event_id":"${binding.eventId}","source_id":"${binding.sourceId}","stream_id":"$id","sequence":0,"bytes":55,"frames":1,"sha256":"${MediaPacket.digest(raw)}","terminal":false,"created":true}"""
        check(MediaReceipt.matches(receipt.toByteArray(),binding,p,raw));checks++
        for(bad in listOf(receipt.replace("\"sequence\":0","\"sequence\":0.5"),receipt.replace("\"bytes\":55","\"bytes\":\"55\""),receipt.replace("\"frames\":1","\"frames\":1,\"frames\":1"),receipt.replace("\"terminal\":false","\"terminal\":\"false\""),receipt.replace(binding.sourceId.toString(),UUID.randomUUID().toString()),receipt+" {}")) {
            check(!MediaReceipt.matches(bad.toByteArray(),binding,p,raw));checks++
        }
        val root3=File(args[0],"media-spool-corruption");val third=MediaSpool(root3);val h=third.commit(p)
        h.writeBytes(raw.copyOf().also{it[it.lastIndex]=0})
        check(runCatching{third.read(h)}.isFailure);checks++
        val recovery=MediaSpool(File(args[0],"recover-ended"))
        check(recovery.indexedPending()==null);checks++
        check(recovery.pending().isEmpty() && recovery.indexedPending()==(0 to 0L));checks++
        recovery.commit(p)
        check(recovery.indexedPending()==(1 to raw.size.toLong()));checks++
        check(recovery.recoverInterrupted{}==1 && recovery.recoverInterrupted{}==0);checks++
        check(recovery.pending().map{MediaPacket.decode(recovery.read(it)).terminal}==listOf(false,true));checks++
        check(recovery.indexedPending()==(2 to raw.size+31L));checks++
        val first=recovery.pending().first();recovery.confirm(first,MediaPacket.digest(recovery.read(first)))
        check(recovery.indexedPending()==(1 to 31L));checks++
        check(runCatching{second.recoverInterrupted{}}.isFailure && g.readBytes().contentEquals(raw));checks++
        check(runCatching{third.recoverInterrupted{}}.isFailure);checks++
        val gap=MediaSpool(File(args[0],"recover-gap"));gap.commit(p.copy(sequence=1))
        check(runCatching{gap.recoverInterrupted{}}.isFailure);checks++
        File(args[0],"media-packet-checks.json").writeText("{\"passed\":$checks,\"protocol\":\"SSV1\",\"packet_sha256\":\"${MediaPacket.digest(raw)}\",\"physical\":false}")
        println("MediaPacketChecks passed: $checks")
    }
}
