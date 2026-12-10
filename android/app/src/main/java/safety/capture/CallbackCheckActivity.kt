package safety.capture

import android.app.Activity
import android.os.Bundle
import java.io.File
import com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig

/** Debug-only component registered only in the isolated validation APK. */
class CallbackCheckActivity: Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(!BuildConfig.DEBUG) { finish(); return }
        val output=File(noBackupFilesDir,"callback-checks")
        Thread {
            try {
                CallbackJournalChecks.run(output)
                // Same private journal survives separate Activity/process launches.
                CallbackJournal(File(noBackupFilesDir,"android-restart-probe")).use { journal ->
                    if(journal.records().isEmpty()) journal.begin(java.util.UUID.randomUUID())
                    File(output,"restart-records.jsonl").writeText(journal.records().joinToString("\n",postfix="\n"))
                }
                val errors=java.util.concurrent.atomic.AtomicInteger()
                val diagnostics=AndroidCallbackDiagnostics(application) { errors.incrementAndGet() }
                val id=diagnostics.begin()
                diagnostics.permission(id,com.meta.wearable.dat.core.types.PermissionStatus.Denied)
                diagnostics.permission(id,com.meta.wearable.dat.core.types.PermissionStatus.Granted)
                diagnostics.stream(id,com.meta.wearable.dat.camera.types.StreamState.STREAMING)
                diagnostics.cancel()
                diagnostics.stream(id,com.meta.wearable.dat.camera.types.StreamState.CLOSED)
                diagnostics.close()
                val directory=File(noBackupFilesDir,"safety-callback-diagnostics-v011")
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10000) { diagnostics.awaitClosed() } }
                val saved=CallbackJournal(directory).use { it.records() }
                check(saved.size>=5 && errors.get()==0)
                check(saved.takeLast(5).all { it.contains("\"data\":null") })
                File(output,"android-worker-checks.json").writeText("{\"success\":true,\"records\":${saved.size},\"errors\":${errors.get()}}\n")
            }
            catch(_:Exception) {
                output.mkdirs()
                File(output,"callback-checks.json").writeText("{\"success\":false}\n")
            } finally { runOnUiThread { finish() } }
        }.start()
    }
}
