package safety.delivery

import android.content.Context
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Debug-only read snapshots. No names, identifiers, credentials, media, reset or registration. */
object DatDiagnostics {
    @Synchronized fun snapshot(context:Context,phase:String) {
        if(!BuildConfig.DEBUG || !phase.matches(Regex("[a-zA-Z_]{1,64}")))return
        runCatching {
            val dir=File(context.noBackupFilesDir,"delivery-check/dat-readonly").apply{mkdirs()}
            // Preserve old snapshots; stop recording when bounded capacity is reached.
            if((dir.listFiles()?.size ?: 64)>=64)return
            val values=JSONArray()
            for(id in Wearables.devices.value.take(8)){
                val device=Wearables.devicesMetadata[id]?.value
                val v=JSONObject().put("metadata_available",device!=null)
                if(device!=null){
                    v.put("link",device.linkState.name).put("compatibility",device.compatibility.name)
                     .put("type",device.deviceType.name).put("thermal",device.thermalLevel.name)
                     .put("battery",device.batteryLevel).put("charging",device.chargingState.name)
                     .put("wearing",device.donState.name).put("hinge",device.hingeState.name)
                }
                values.put(v)
            }
            val proof=JSONObject().put("version",1).put("time_ms",System.currentTimeMillis()).put("phase",phase)
                .put("registration",Wearables.registrationState.value.name).put("developer_mode",Wearables.isDevMode)
                .put("device_count",Wearables.devices.value.size).put("devices",values)
                .put("identifiers_saved",false).put("read_only_sdk",true)
            File(dir,"snapshot-${System.currentTimeMillis()}-${UUID.randomUUID()}.json").writeText(proof.toString(2))
        }
    }
}
