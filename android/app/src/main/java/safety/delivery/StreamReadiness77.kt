package safety.delivery
import com.meta.wearable.dat.core.Wearables
import org.json.JSONObject

/** Cached StateFlow values only. No permissions, registration, session or connection calls. */
internal object StreamReadiness77 {
 fun cached():JSONObject=runCatching {
  val ids=Wearables.devices.value
  val d=ids.singleOrNull()?.let{Wearables.devicesMetadata[it]?.value}
  JSONObject().put("registration",Wearables.registrationState.value.toString())
   .put("dev_mode",Wearables.isDevMode).put("devices",ids.size)
   .put("battery_percent",d?.batteryLevel ?: -1)
   .put("link",d?.linkState?.name ?: "UNKNOWN")
   .put("thermal",d?.thermalLevel?.name ?: "UNKNOWN")
   .put("charging",d?.chargingState?.name ?: "UNKNOWN")
   .put("identifiers_saved",false)
 }.getOrElse{JSONObject().put("state","cached_sdk_unavailable")}
}
