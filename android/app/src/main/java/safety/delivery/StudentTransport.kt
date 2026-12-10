package safety.delivery

import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/** Cookies remain in the platform cookie jar. No session secrets enter queue records. */
object StudentTransport {
    class HttpError(val status:Int, val code:String=""):java.io.IOException("student_http_$status"){
        val retryable get()=status in setOf(408,425,429)||status in 500..599&&status!=507
    }
    data class Session(val actor:Long,val csrf:String)
    fun origin(value:String):String {
        val uri=URI(value)
        check(uri.userInfo==null && uri.rawQuery==null && uri.rawFragment==null)
        check(uri.path.isNullOrEmpty() || uri.path=="/")
        check(uri.scheme=="https" || (uri.scheme=="http" && uri.host in setOf("127.0.0.1","localhost")))
        check(!uri.host.isNullOrBlank())
        return value.trimEnd('/')
    }
    fun request(origin:String,path:String,actor:Long?=null,csrf:String?=null,body:JSONObject?=null):JSONObject {
        check(path.startsWith("/api/") && !path.contains(".."))
        val connection=URL(origin(origin)+path).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects=false
        connection.connectTimeout=6000;connection.readTimeout=6000
        connection.setRequestProperty("Cookie",CookieManager.getInstance().getCookie(origin) ?: "")
        connection.setRequestProperty("Accept","application/json")
        if(actor!=null)connection.setRequestProperty("X-Workflow-Actor",actor.toString())
        if(csrf!=null)connection.setRequestProperty("X-CSRFToken",csrf)
        try{
            if(body!=null){
                connection.requestMethod="POST";connection.doOutput=true
                connection.setRequestProperty("Content-Type","application/json")
                connection.outputStream.use{it.write(body.toString().toByteArray(Charsets.UTF_8))}
            }
            if(connection.responseCode!=200){
                val errorCode=runCatching { connection.errorStream?.use {
                    JSONObject(String(it.readNBytes(4096),Charsets.UTF_8)).optString("code")
                } }.getOrNull().orEmpty()
                throw HttpError(connection.responseCode,errorCode)
            }
            val bytes=connection.inputStream.use{it.readNBytes(1048577)}
            check(bytes.size<=1048576){"student_response_large"}
            return JSONObject(String(bytes,Charsets.UTF_8))
        }finally{connection.disconnect()}
    }
    fun session(origin:String,expected:Long?=null):Session {
        val value=request(origin,"/api/input/session/")
        check(value.optBoolean("authenticated")){"student_session_required"}
        val actor=value.getLong("user_id")
        check(expected==null || actor==expected){"student_account_changed"}
        return Session(actor,value.getString("csrf_token"))
    }
    fun wire(body:JSONObject):String=FieldStore.wire(body.toString())
}
