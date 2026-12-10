package safety.delivery

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/** Only call with fixed labels, SDK enum values and local timing/boolean counters. */
object StopTrace81 {
    private val sequence = AtomicLong()

    @Synchronized fun note(point: String, detail: String = "") {
        Log.i("SafetyStop81", "seq=${sequence.incrementAndGet()} mono=${SystemClock.elapsedRealtime()} wall=${System.currentTimeMillis()} point=$point $detail")
    }

    fun code(value: Any): String = (value as? Enum<*>)?.name ?: value.javaClass.simpleName
}
