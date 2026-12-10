package safety.delivery

import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Passive SDK query only. Never launches a permission, registration, update or session UI. */
internal object SdkReadiness77 {
    suspend fun read():JSONObject {
        val ids=Wearables.devices.value
        val device=ids.singleOrNull()?.let{Wearables.devicesMetadata[it]?.value}
        val result=JSONObject().put("registration",Wearables.registrationState.value.toString())
            .put("dev_mode",Wearables.isDevMode).put("devices",ids.size)
            .put("battery_percent",device?.batteryLevel ?: -1)
            .put("link",device?.linkState?.name ?: "UNKNOWN")
            .put("thermal",device?.thermalLevel?.toString() ?: "UNKNOWN")
            .put("charging",device?.chargingState?.toString() ?: "UNKNOWN")
            .put("names_and_identifiers_excluded",true)
        for((key,permission) in listOf("camera" to Permission.CAMERA,"microphone" to Permission.MICROPHONE)){
            var status="UNKNOWN"
            try{
                withTimeoutOrNull(2500){
                    Wearables.checkPermissionStatus(permission).onSuccess{status=if(it==PermissionStatus.Granted)"GRANTED" else "NOT_GRANTED"}
                }
            }catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(_:Exception){status="SDK_ERROR"}
            result.put(key,status)
        }
        return result
    }
}
