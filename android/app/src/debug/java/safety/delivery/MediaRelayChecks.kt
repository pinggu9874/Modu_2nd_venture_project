package safety.delivery

import android.content.Context
import safety.media.*
import safety.sender.*
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Synthetic loopback-only relay checks. Never selects a real scope, camera or cloud source. */
object MediaRelayChecks {
    fun run(context:Context,verify:(String,Boolean)->Unit) {
        val id=UUID.randomUUID().toString();val testRoot=File(context.noBackupFilesDir,"media-relay-checks-v056/$id").apply{mkdirs()}
        val binding=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO)
        val capacity=StorageCapacity(testRoot,File(testRoot,"capacity.json"),{1024L*1024*1024})
        capacity.resumeByUser()
        val admission=AtomicBoolean(true)
        val server=ServerSocket(0,8,java.net.InetAddress.getByName("127.0.0.1"))
        val bodies=CopyOnWriteArrayList<ByteArray>();val errors=CopyOnWriteArrayList<String>()
        val active=AtomicBoolean(true);var relay:NativeMediaRelay?=null
        fun receive(socket:Socket) {
            socket.use { s ->
                s.soTimeout=5000;val input=s.getInputStream();val header=java.io.ByteArrayOutputStream()
                while(true){val b=input.read();check(b>=0 && header.size()<8192);header.write(b);val a=header.toByteArray();if(a.size>=4 && a.takeLast(4)==listOf<Byte>(13,10,13,10))break}
                val h=header.toString("UTF-8");val length=Regex("(?im)^Content-Length: ([0-9]+)").find(h)!!.groupValues[1].toInt();check(length in 31..MediaPacket.MAX)
                val raw=ByteArray(length);var offset=0;while(offset<length){val n=input.read(raw,offset,length-offset);check(n>0);offset+=n}
                bodies.add(raw);val packet=MediaPacket.decode(raw)
                val attempt=bodies.size
                val code=when(attempt){1->429;2->503;else->201}
                val receipt=if(code==201)"""{"protocol":"SSV1","id":"${UUID.randomUUID()}","event_id":"${binding.eventId}","source_id":"${binding.sourceId}","stream_id":"${packet.stream}","sequence":${packet.sequence},"sha256":"${MediaPacket.digest(raw)}","bytes":${raw.size},"frames":${packet.frames.size},"terminal":${packet.terminal},"created":true}""" else "{}"
                val payload=receipt.toByteArray();val text="HTTP/1.1 $code Test\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nRetry-After: 1\r\nConnection: close\r\n\r\n"
                s.getOutputStream().apply{write(text.toByteArray());write(payload);flush()}
            }
        }
        val worker=Thread({while(active.get())try{receive(server.accept())}catch(e:Exception){if(active.get())errors.add(e.javaClass.simpleName)}}).apply{isDaemon=true;start()}
        try {
            relay=NativeMediaRelay(context,binding,"http://127.0.0.1:${server.localPort}",{admission.get()},{"Device synthetic-loopback-only"},capacity)
            relay.enable();val stream=UUID.randomUUID();val frame=byteArrayOf(0,0,0,1,38,1,-128)
            relay.offer(stream,frame,123,720,1280,false)
            // Storage/control admission is now closed. A callback closes capture, but committed
            // bytes and the terminal must still drain through the retry path.
            admission.set(false);relay.offer(stream,frame,124,720,1280,false)
            val root=File(AndroidQueueStore.directory(context.noBackupFilesDir,binding),"media-v055")
            val until=System.nanoTime()+15000000000L
            while(System.nanoTime()<until && root.walkTopDown().count{it.isFile && it.name.endsWith(".ack")}<2)Thread.sleep(100)
            relay.pause();relay.close();relay=null
            verify("loopback 429 and 503 retried despite closed collection admission",bodies.size==4)
            verify("retry sends the exact same immutable packet",bodies.size>=3 && bodies[0].contentEquals(bodies[1]) && bodies[1].contentEquals(bodies[2]))
            val spool=MediaSpool(root);verify("committed packet and terminal both acknowledged",spool.pending().isEmpty() && root.walkTopDown().count{it.isFile && it.name.endsWith(".ssv")}==2)
            val packets=root.walkTopDown().filter{it.isFile && it.name.endsWith(".ssv")}.map{MediaPacket.decode(it.readBytes())}.toList()
            verify("no frame collected after admission closed",packets.sumOf{it.frames.size}==1 && packets.count{it.terminal}==1)
            val journal=File(root.parentFile,"media-retry-v056.log");verify("retry history is durable and contains no credential",journal.exists() && !journal.readText().contains("synthetic-loopback-only") && MediaRetry(journal).snapshot().key=="-")
            verify("test transport completed without hidden worker errors",errors.isEmpty())
            File(testRoot,"scope.txt").writeText("Synthetic only\nevent=${binding.eventId}\nsource=${binding.sourceId}\n")
        }finally{relay?.close();active.set(false);server.close();worker.join(6000)}
    }
}
