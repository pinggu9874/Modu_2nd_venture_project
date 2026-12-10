package safety.delivery

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal object AudioOutput76Checks {
    fun run(ctx:Context):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(!FieldRuntime.running && !AudioInbox.hasRecentInput())
        // Android 15+ permits focus only for a foreground app or foreground service.
        // Open the inert diagnostic screen; it does not request permissions or start sensors.
        ctx.startActivity(android.content.Intent(ctx,AudioTrial76Activity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1000)
        val manager=ctx.getSystemService(AudioManager::class.java)
        val beforeMode=manager.mode;val beforeDevice=manager.communicationDevice?.id
        val results=JSONArray()
        val file=File(ctx.noBackupFilesDir,"output76-"+UUID.randomUUID()+".json");check(file.createNewFile())
        for(mode in 0..2){
            val id="output76-emulator:"+UUID.randomUUID()
            FieldOutput.enqueue(ctx,id,0,"학생 SOS, 1조 합성가",mode)
            val until=SystemClock.elapsedRealtime()+18000
            var value=FieldOutput.state(ctx,id)
            while(!value.has("human_ack") && SystemClock.elapsedRealtime()<until){Thread.sleep(100);value=FieldOutput.state(ctx,id)}
            results.put(value)
            file.writeText(JSONObject().put("results",results).put("human_hearing_verified",false).put("partial",true).toString())
            check(value.has("human_ack")){"output_result_missing_$mode"}
            check(value.optBoolean("rendered")){"output_not_rendered_${mode}_${value.optString("state")}_${value.optString("error_type")}_${value.optString("error_step")}"}
            check(!value.optBoolean("human_ack"))
            check(manager.mode==beforeMode && manager.communicationDevice?.id==beforeDevice){"communication_restore_failed"}
        }
        val out=JSONObject().put("source","Android emulator speaker; no physical Bluetooth or hearing proof")
            .put("results",results).put("mode_restored",true).put("human_hearing_verified",false)
        file.writeText(out.toString())
        return JSONObject().put("results",3).put("file",file.name).put("emulator",true).toString()
    }
}
