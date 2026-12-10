package safety.delivery

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.io.File

/** Approved demo origin, fresh emulator only. PC sends synthetic student SOS separately. */
internal object NativeNoticeHttps77 {
    fun run(ctx:Context):String {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        check(!FieldRuntime.running)
        val config=JSONObject(File(ctx.noBackupFilesDir,"notice-https77-config.json").readText())
        check(config.getString("origin")=="https://school.example.invalid")
        val store=FieldStore(ctx);store.importConfig(config)
        try{
            FieldRuntime.start(ctx,false)
            val until=SystemClock.elapsedRealtime()+45000
            while(!FieldRuntime.allowed() && SystemClock.elapsedRealtime()<until)Thread.sleep(100)
            check(FieldRuntime.allowed()){FieldRuntime.status}
            ctx.startActivity(Intent(ctx,FieldActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ready=File(ctx.noBackupFilesDir,"notice-https77-ready.json")
            check(ready.createNewFile());ready.writeText(JSONObject().put("at_ms",System.currentTimeMillis()).toString())
            val end=SystemClock.elapsedRealtime()+180000
            while(SystemClock.elapsedRealtime()<end){
                check(FieldRuntime.allowed()){FieldRuntime.status}
                FieldRuntime.location(0.0,0.0,5.0,System.currentTimeMillis())
                FieldRuntime.health(80,"granted","disconnected")
                Thread.sleep(5000)
            }
            return "180 seconds native foreground field feed completed; no physical sensors or human hearing"
        }finally{FieldRuntime.stop()}
    }
}
