package safety.delivery

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal data class MediaAttempt(val sequence: Long)

/** Opt-in diagnostics for a synthetic local test. No payloads, headers or credentials. */
internal class MediaWireTrace private constructor(private val seq: Long, private val network: ConnectivityManager) : EventListener() {
    companion object {
        private val serial = AtomicLong()
        fun forCall(call: Call, context: Context): EventListener {
            val request = call.request()
            val attempt = request.tag(MediaAttempt::class.java) ?: return NONE
            if (!com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG ||
                request.url.host != "127.0.0.1" || !File(context.noBackupFilesDir, "wire-trace-enabled").isFile) return NONE
            return MediaWireTrace(attempt.sequence, context.getSystemService(ConnectivityManager::class.java))
        }
    }
    private val id = serial.incrementAndGet()
    private var port = -1
    private var phase = "begin"
    private fun trace(what: String) {
        Log.i("MediaWireLab", "ms=${System.currentTimeMillis()} seq=$seq id=$id port=$port net=${network.activeNetwork != null} phase=$phase event=$what")
    }
    override fun callStart(call: Call) = trace("start")
    override fun connectionAcquired(call: Call, connection: Connection) {
        port = connection.socket().localPort
        phase = "acquired"
        trace("connected")
    }
    override fun requestHeadersEnd(call: Call, request: Request) { phase = "headers_sent" }
    override fun requestBodyEnd(call: Call, byteCount: Long) { phase = "body_sent" }
    override fun responseHeadersEnd(call: Call, response: Response) {
        phase = "response_headers"
        trace("http_${response.code}_${response.protocol}_close_${response.header("Connection").equals("close", true)}")
    }
    override fun callEnd(call: Call) = trace("end")
    override fun callFailed(call: Call, ioe: IOException) {
        val causes = generateSequence<Throwable>(ioe) { it.cause }.take(5).toList()
        val category = listOf("unexpected end of stream", "network is unreachable", "no route to host", "connection reset", "broken pipe", "failed to connect", "socket closed", "timeout").firstOrNull { text ->
            causes.any { it.message?.contains(text, ignoreCase=true)==true }
        }?.replace(' ', '_') ?: "other"
        trace("fail_${causes.joinToString("_") { it.javaClass.simpleName }}_$category")
    }
}
