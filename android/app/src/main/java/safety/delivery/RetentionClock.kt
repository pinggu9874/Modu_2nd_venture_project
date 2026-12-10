package safety.delivery
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID
data class RetentionStamp(val wall:Long,val elapsed:Long,val boot:String)
/** Wall-clock changes never earn retention age; unknown boot gaps earn zero. */
object RetentionClock {
    private val epoch="process-"+UUID.randomUUID()
    fun provider(context:Context):()->RetentionStamp {
        val boot=runCatching{Settings.Global.getInt(context.contentResolver,Settings.Global.BOOT_COUNT)}.getOrNull()
        val id=if(boot!=null && boot>=0)"boot-$boot" else epoch
        return {RetentionStamp(System.currentTimeMillis(),SystemClock.elapsedRealtime(),id)}
    }
    fun processStamp()=RetentionStamp(System.currentTimeMillis(),SystemClock.elapsedRealtime(),epoch)
    const val DAY_MS=86_400_000L
    const val POLICY="ack-retention-v032-24h"
}
