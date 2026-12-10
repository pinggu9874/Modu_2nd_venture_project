package safety.delivery

import android.media.*
import org.json.JSONObject

/** Detailed device names stay inside the encrypted local result, never in shared logs. */
internal class OutputProbe76(private val manager:AudioManager,private val mode:Int){
    private val details=JSONObject().put("probe_version",76).put("trial_mode",mode)
    private var result:JSONObject?=null
    private val oldMode=manager.mode
    private val oldCommunication=manager.communicationDevice
    private var selectedCommunication:Int?=null
    init {
        details.put("mode_before",oldMode).put("sco_before",manager.isBluetoothScoOn)
            .put("communication_before",device(oldCommunication))
            .put("music_volume",manager.getStreamVolume(AudioManager.STREAM_MUSIC))
            .put("system_volume",manager.getStreamVolume(AudioManager.STREAM_SYSTEM))
            .put("voice_volume",manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL))
            .put("recent_dat_pcm",AudioInbox.hasRecentInput())
    }
    fun select(target:AudioDeviceInfo){details.put("selected",device(target))}
    fun communication(target:AudioDeviceInfo,active:()->Boolean):Boolean {
        if(oldMode!=AudioManager.MODE_NORMAL && oldMode!=AudioManager.MODE_IN_COMMUNICATION)return false
        if(!manager.setCommunicationDevice(target))return false
        selectedCommunication=target.id;manager.mode=AudioManager.MODE_IN_COMMUNICATION
        val until=android.os.SystemClock.elapsedRealtime()+3000
        while(active() && manager.communicationDevice?.id!=target.id && android.os.SystemClock.elapsedRealtime()<until)Thread.sleep(25)
        return active() && manager.communicationDevice?.id==target.id
    }
    fun finish(value:JSONObject,actual:AudioDeviceInfo?=null):JSONObject{
        details.put("mode_during",manager.mode).put("sco_during",manager.isBluetoothScoOn).put("actual",device(actual))
        value.put("route_probe",details).put("human_ack",false);result=value
        android.util.Log.i("SafetyOutput76","mode=$mode state=${value.optString("state")} type=${actual?.type ?: -1} audioMode=${manager.mode} sco=${manager.isBluetoothScoOn}")
        return value
    }
    fun restore(){
        val changed=selectedCommunication
        if(changed==null){details.put("communication_changed",false);return}
        val restored=runCatching{
            // Never overwrite a route changed by another app during the trial.
            check(manager.communicationDevice?.id==changed){"route_changed_elsewhere"}
            manager.clearCommunicationDevice()
            if(oldCommunication!=null && manager.availableCommunicationDevices.any{it.id==oldCommunication.id})check(manager.setCommunicationDevice(oldCommunication))
            if(manager.mode==AudioManager.MODE_IN_COMMUNICATION)manager.mode=oldMode
            val until=android.os.SystemClock.elapsedRealtime()+3000
            while(oldCommunication!=null && manager.communicationDevice?.id!=oldCommunication.id && android.os.SystemClock.elapsedRealtime()<until)Thread.sleep(25)
            check(manager.mode==oldMode){"mode_restore_unconfirmed"}
            if(oldCommunication!=null)check(manager.communicationDevice?.id==oldCommunication.id){"device_restore_unconfirmed"}
            true
        }.getOrDefault(false)
        details.put("communication_changed",true).put("restore_requested_ok",restored).put("mode_after",manager.mode)
        if(!restored)result?.put("restore_check_required",true)
    }
    private fun device(d:AudioDeviceInfo?):JSONObject=JSONObject().put("id",d?.id ?: -1).put("type",d?.type ?: -1).put("name",d?.productName?.toString()?.take(120) ?: "absent")
}
