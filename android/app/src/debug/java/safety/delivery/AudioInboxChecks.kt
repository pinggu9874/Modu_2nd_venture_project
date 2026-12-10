package safety.delivery

import android.content.Context
import android.util.Base64
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

object AudioInboxChecks{
    fun run(ctx:Context,verify:(String,Boolean)->Unit){
        check(!FieldRuntime.running)
        val f=File.createTempFile("audio-slot-test-",".synthetic",ctx.cacheDir)
        try{RandomAccessFile(f,"rw").use{raf->
            raf.setLength(128*8192L)
            val m=raf.channel.map(FileChannel.MapMode.READ_WRITE,0,raf.length())
            val id=UUID.randomUUID();val key=SecretKeySpec(ByteArray(32){it.toByte()},"AES")
            val s=AudioSegment(id,key,m);val plain=ByteArray(2048){(it%173).toByte()}
            s.append(ByteBuffer.wrap(plain),plain.size,12000L);s.flush()
            val reopened=AudioSegment(id,key,raf.channel.map(FileChannel.MapMode.READ_ONLY,0,raf.length()))
            val session=UUID.randomUUID().toString();val b=reopened.packet(0,session)
            verify("reopened ciphertext exact",Base64.decode(b.getJSONObject("payload").getString("pcm"),0).contentEquals(plain))
            verify("stable replay identity",b.toString()==s.packet(0,session).toString())
            m.putInt(8192,-1)
            verify("interrupted next slot preserved",runCatching{reopened.packet(1,session)}.isFailure && reopened.length(1)==-1 && reopened.packet(0,session).toString()==b.toString())
            m.put(8,(m.get(8).toInt() xor 1).toByte())
            verify("modified ciphertext rejected",runCatching{reopened.packet(0,session)}.isFailure)
            verify("previous slot never overwritten",runCatching{reopened.append(ByteBuffer.wrap(plain),plain.size,0)}.isFailure)
        }}finally{check(f.delete())}
    }
}
