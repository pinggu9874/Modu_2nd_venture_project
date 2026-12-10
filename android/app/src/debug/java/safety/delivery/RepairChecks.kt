package safety.delivery

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Synthetic Android instrumentation. The caller enforces the emulator and loopback origin. */
internal object RepairChecks {
    private fun awaitCondition(timeout:Long, condition:()->Boolean){
        val until=SystemClock.elapsedRealtime()+timeout
        while(!condition()){check(SystemClock.elapsedRealtime()<until){"condition timeout"};Thread.sleep(50)}
    }

    fun reconnect(){
        val g=FieldRuntime.captureGeneration.get()
        val intent=VideoContinuation()
        intent.enabled=true
        check(!intent.shouldRetry(0,false,true,g))
        intent.userPreview()
        check(!intent.shouldRetry(0,false,true,g))
        check(!intent.shouldRetry(0,true,true,g))
        check(!intent.shouldRetry(300000,false,false,g))
        check(intent.shouldRetry(300001,false,true,g))
        check(!intent.shouldRetry(301000,false,true,g))
        for(i in 1..5)check(intent.shouldRetry(300001L+i*5000,false,true,g))
        check(!intent.shouldRetry(999000,false,true,g))
        check(!intent.shouldRetry(999100,true,true,g))
        check(!intent.shouldRetry(1002000,false,true,g+1))
        intent.userPreview();intent.shouldRetry(0,true,true,g);intent.stop()
        check(!intent.shouldRetry(10000,false,true,g))
    }

    fun cold(ctx:Context,c:JSONObject):String{
        val store=FieldStore(ctx)
        val runtime=FieldRuntime::class.java
        val build=runtime.getDeclaredMethod("loadIndex",FieldStore::class.java,JSONObject::class.java).apply{isAccessible=true}
        val lock=runtime.getDeclaredField("indexGate").apply{isAccessible=true}.get(FieldRuntime)
        val building=runtime.getDeclaredField("building").apply{isAccessible=true}
        val q=runtime.getDeclaredField("queue").apply{isAccessible=true}
        val session=c.getString("session_id")
        fun packet(i:Int)=JSONObject().put("request_id",UUID.randomUUID().toString()).put("session_id",session)
            .put("kind","audio").put("sequence",i).put("observed_at",Instant.now().toString())
        repeat(1500){store.publishAudio(session,packet(it))}
        val failure=AtomicReference<Throwable?>(null)
        val worker=Thread{try{build.invoke(FieldRuntime,store,c)}catch(e:Throwable){failure.set(e)}}
        worker.start()
        awaitCondition(10000){synchronized(lock){building.get(FieldRuntime)==store.base(c)}}
        val b=packet(1500)
        val t=SystemClock.elapsedRealtime()
        store.publishAudio(session,b)
        val wait=SystemClock.elapsedRealtime()-t
        worker.join(120000)
        check(!worker.isAlive && failure.get()==null)
        val count=synchronized(lock){(q.get(FieldRuntime) as DispatchQueue).size}
        check(count==1501 && wait<1000){"publish_ms=$wait selected=$count"}
        return "cold_overlap=1501 publish_ms=$wait preserved=true"
    }

    fun stream(ctx:Context,c:JSONObject):String{
        val store=FieldStore(ctx)
        val cfg=c.getString("session_id")
        val input=ByteArray(2048){(it%231).toByte()}
        val clock=SystemClock.elapsedRealtime()
        var count=0
        val interrupted=AtomicReference<Throwable?>(null)
        FieldRuntime.start(ctx,true)
        try{
            awaitCondition(50000){FieldRuntime.allowed()}
            val cls=AudioInbox::class.java
            val lane=cls.getDeclaredField("lane").apply{isAccessible=true}.get(null)
            val offer=cls.getDeclaredMethod("offer",ByteBuffer::class.java,Long::class.javaPrimitiveType,Long::class.javaPrimitiveType).apply{isAccessible=true}
            val target=2813
            val first=SystemClock.elapsedRealtime()
            val tele=Thread{
                try{
                    repeat(36){i->
                        val delay=first+i*5000L-SystemClock.elapsedRealtime()
                        if(delay>0)Thread.sleep(delay)
                        FieldRuntime.location(0.0,0.0,3.0,System.currentTimeMillis())
                        if(i%2==0)FieldRuntime.health(80,"granted","synthetic")
                    }
                }catch(e:Throwable){interrupted.set(e)}
            }
            tele.start()
            try{
                while(count<target){
                    val delay=first+count*64L-SystemClock.elapsedRealtime()
                    if(delay>0)Thread.sleep(delay)
                    check(FieldRuntime.allowed()){FieldRuntime.status}
                    offer.invoke(lane,ByteBuffer.wrap(input),count*64000L,SystemClock.elapsedRealtimeNanos())
                    count++
                }
            }finally{tele.interrupt();tele.join()}
            check(interrupted.get()==null){"telemetry interrupted"}
            val dir=File(store.base(c),"audio")
            awaitCondition(90000){dir.listFiles()?.count{it.name.endsWith(".enc")}==target}
            awaitCondition(120000){store.ledger.paths(store.base(c)).size>=target+54 && store.items(c).all{store.ledger.ack(it)!=null}}
            FieldRuntime.stop()
            check(store.pending(c).isEmpty())
            check(store.items(c).size==target+54)
            return "seconds=180 audio=$count telemetry=54 receipts="+store.items(c).size+" pending=0 session="+cfg+" wall_ms="+(SystemClock.elapsedRealtime()-clock)
        }finally{if(FieldRuntime.running)FieldRuntime.stop()}
    }
}
