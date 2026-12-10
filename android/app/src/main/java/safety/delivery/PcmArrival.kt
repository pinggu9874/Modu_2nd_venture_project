package safety.delivery

import android.os.SystemClock
import android.util.Log

/** One timed subscription. This probe receives only length and timestamps. */
class PcmArrival {
    private val start=SystemClock.elapsedRealtimeNanos()
    private var entries=0
    private var denied=0
    private var closed=false
    init { Log.i("SafetyArrival","begin") }
    fun record(bytes:Int,ptsUs:Long){
        val elapsed=SystemClock.elapsedRealtimeNanos()-start
        if(elapsed>=30_000_000_000L){close();return}
        if(!FieldRuntime.audioEnabled()){denied++;return}
        Log.i("SafetyArrival","row ${++entries} $elapsed $ptsUs $bytes")
    }
    fun close(){
        if(closed)return
        closed=true
        Log.i("SafetyArrival","end ${SystemClock.elapsedRealtimeNanos()-start} $entries $denied")
    }
}
