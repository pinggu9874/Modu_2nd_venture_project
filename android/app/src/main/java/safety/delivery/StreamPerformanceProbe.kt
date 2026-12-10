package safety.delivery

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.UUID

/** Diagnostic metadata only. No frame buffers, paths, identifiers or file writes. */
object StreamPerformanceProbe {
    private val handler=Handler(Looper.getMainLooper())
    private var run=""
    private var active=false
    private var started=0L
    private var received=0L
    private var pictureUnits=0L
    private var configUnits=0L
    private var output=0L
    private var rendered=0L
    private var lastRx=0L
    private var lastRender=0L
    private var displayedAtMs=0L
    private var queueHigh=0
    private var overflows=0
    private var codec="unknown"
    private var width=0
    private var height=0
    private val rxGap=GapHistogram()
    private val renderGap=GapHistogram()
    private val latency=GapHistogram()
    private val arrival=LinkedHashMap<Long,Long>()
    private val tick=object:Runnable {
        override fun run() { synchronized(this@StreamPerformanceProbe) {
            if(active){ emit("sample");handler.postDelayed(this,1000) }
        } }
    }
    @Synchronized fun begin() {
        handler.removeCallbacks(tick)
        VideoDiagnostics82.reset();run=UUID.randomUUID().toString();active=true;started=System.nanoTime()
        received=0;pictureUnits=0;configUnits=0;output=0;rendered=0;lastRx=0;lastRender=0;displayedAtMs=0;queueHigh=0;overflows=0;codec="unknown"
        width=0;height=0;rxGap.clear();renderGap.clear();latency.clear();arrival.clear()
        emit("begin");handler.postDelayed(tick,1000)
    }
    @Synchronized fun receive(pts:Long,w:Int,h:Int) {
        if(!active)return
        val now=System.nanoTime();received++;width=w;height=h
        if(lastRx!=0L)rxGap.add((now-lastRx)/1_000_000);lastRx=now
        arrival[pts]=now
        if(arrival.size>256)arrival.remove(arrival.keys.first())
    }
    @Synchronized fun submitted(config:Boolean){if(active){if(config)configUnits++ else pictureUnits++}}
    @Synchronized fun output(){if(active)output++}
    @Synchronized fun renderStatus():String {
        if(!active || displayedAtMs==0L)return "렌더 대기"
        val seconds=(SystemClock.elapsedRealtime()-displayedAtMs)/1000
        return if(seconds<2)"표시 중" else "마지막 표시 ${seconds}초 전"
    }
    @Synchronized fun rendered(pts:Long,nanoTime:Long) {
        if(!active)return
        rendered++
        displayedAtMs=SystemClock.elapsedRealtime()
        if(lastRender!=0L&&nanoTime>=lastRender)renderGap.add((nanoTime-lastRender)/1_000_000)
        lastRender=nanoTime
        arrival.remove(pts)?.let{if(nanoTime>=it)latency.add((nanoTime-it)/1_000_000)}
    }
    @Synchronized fun queue(size:Int){if(active)queueHigh=maxOf(queueHigh,size)}
    @Synchronized fun overflow(){if(active)overflows++}
    @Synchronized fun codec(name:String){codec=name}
    @Synchronized fun end(){if(active){emit("decoder_stop");VideoDiagnostics82.reset();active=false;handler.removeCallbacks(tick)}}
    @Synchronized fun decoderReleased(success:Boolean) {
        Log.i("SafetyPerf52",JSONObject().put("event","decoder_released").put("run",run).put("success",success).toString())
    }
    fun awaitClosed(session:()->String,stream:()->String) {
        val deadline=SystemClock.elapsedRealtime()+5000
        handler.post(object:Runnable {
            override fun run(){
                val s=runCatching{session()}.getOrDefault("read_error")
                val v=runCatching{stream()}.getOrDefault("read_error")
                val ok=s in setOf("STOPPED","absent") && v in setOf("STOPPED","CLOSED","absent")
                if(ok||SystemClock.elapsedRealtime()>=deadline){
                    Log.i("SafetyPerf52",JSONObject().put("event","home_sdk_closed").put("run",run)
                        .put("session",s).put("stream",v).put("confirmed",ok).toString())
                } else handler.postDelayed(this,100)
            }
        })
    }
    private fun emit(event:String){
        Log.i("SafetyPerf52",JSONObject().put("event",event).put("run",run)
            .put("wearable_state",StreamReadiness77.cached())
            .put("elapsed_ms",(System.nanoTime()-started)/1_000_000)
            .put("picture_units_submitted",pictureUnits).put("config_units_submitted",configUnits)
            .put("received",received).put("output",output).put("rendered",rendered)
            .put("codec",codec).put("width",width).put("height",height)
            .put("queue_high",queueHigh).put("queue_overflows",overflows)
            .put("rx_gap",rxGap.json()).put("render_gap",renderGap.json()).put("rx_to_render_ms",latency.json()).toString())
    }
}

/** Bounded histogram; 1ms buckets through 999ms, overflow bucket plus exact maximum. */
internal class GapHistogram {
    private val bins=LongArray(1001)
    private var count=0L
    private var sum=0L
    private var max=0L
    private var over100=0L
    fun clear(){bins.fill(0);count=0;sum=0;max=0;over100=0}
    fun add(ms:Long){if(ms<0)return;count++;sum+=ms;max=maxOf(max,ms);bins[minOf(ms,1000).toInt()]++;if(ms>100)over100++}
    fun json():JSONObject {
        var cumulative=0L;var p95=0
        if(count>0)for(i in bins.indices){cumulative+=bins[i];if(cumulative>=(count*95+99)/100){p95=i;break}}
        return JSONObject().put("n",count).put("mean_ms",if(count==0L)0.0 else sum.toDouble()/count)
            .put("p95_ms_bucket",p95).put("max_ms",max).put("over100ms",over100)
    }
}
