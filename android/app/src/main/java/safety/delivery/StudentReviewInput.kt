package safety.delivery

import android.content.Context
import org.json.JSONObject

/** Enabled only by the dedicated debug review harness. Never reads a physical sensor. */
internal object StudentReviewInput {
    @Volatile var enabled=false
        private set
    fun enable(context:Context){
        check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        check(context.packageName=="com.meta.wearable.dat.externalsampleapps.cameraaccess.fieldtrial72")
        enabled=true
    }
    private val pcm=android.util.Base64.encodeToString(ByteArray(8000){i->(i%251).toByte()},android.util.Base64.NO_WRAP)
    fun audio()=JSONObject().put("codec","pcm_s16le").put("sample_rate",16000).put("channels",1)
        .put("pcm",pcm).put("presentation_time_us",android.os.SystemClock.elapsedRealtimeNanos()/1000).put("origin","synthetic")
    fun location()=JSONObject().put("lat",1).put("lon",1).put("accuracy_m",5)
}

