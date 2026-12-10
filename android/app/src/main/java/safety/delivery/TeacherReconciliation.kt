package safety.delivery

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import safety.sender.*
import safety.sender.http.StrictReceiptJson
import java.net.Proxy
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Created only by a successful, bounded teacher-session HTTP exchange. No file-import trust path. */
class VerifiedReconciliation private constructor(value:JSONObject,val logoutConfirmed:Boolean) {
    private val encoded=value.toString()
    val value:JSONObject get()=JSONObject(encoded)
    companion object {
        private fun json(bytes:ByteArray):JSONObject {
            check(StrictReceiptJson.decode(bytes)!=null){"Invalid reconciliation response"}
            return JSONObject(String(bytes,Charsets.UTF_8))
        }
        fun fetch(endpoint:LocalEndpoint,b:SourceBinding,row:QueueEntry,query:UUID,username:String,password:CharArray):VerifiedReconciliation {
            require(endpoint.base.startsWith("http://127.0.0.1:")){"Local teacher verification only"}
            require(username.length in 1..150 && password.size in 1..1024)
            val cookies=mutableListOf<Cookie>()
            val jar=object:CookieJar {
                override fun saveFromResponse(url:HttpUrl,incoming:List<Cookie>){incoming.forEach{c->cookies.removeAll{it.name==c.name && it.path==c.path};cookies.add(c)}}
                override fun loadForRequest(url:HttpUrl)=cookies.filter{it.matches(url) && it.expiresAt>System.currentTimeMillis()}
            }
            val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(6,TimeUnit.SECONDS).readTimeout(6,TimeUnit.SECONDS).callTimeout(10,TimeUnit.SECONDS).cookieJar(jar).build()
            var csrf="";var actor="";var result:JSONObject?=null;var logout=false
            fun call(path:String,body:JSONObject?=null):JSONObject {
                val request=Request.Builder().url(endpoint.base+path)
                if(body!=null){val raw=body.toString().toByteArray();check(raw.size<=32768);request.post(raw.toRequestBody("application/json".toMediaType())).header("X-CSRFToken",csrf)}
                if(actor.isNotEmpty())request.header("X-Workflow-Actor",actor)
                return client.newCall(request.build()).execute().use{response->
                    check(response.code==200){"Teacher reconciliation HTTP rejected"}
                    val source=response.body?.source() ?: error("Missing response")
                    val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096)
                    source.inputStream().use{input->while(out.size()<=65536){val n=input.read(buffer,0,minOf(buffer.size,65537-out.size()));if(n<0)break;out.write(buffer,0,n)}}
                    val bytes=out.toByteArray();check(bytes.size<=65536);json(bytes)
                }
            }
            try {
                csrf=call("/api/input/session/").getString("csrf_token")
                val login=call("/api/input/reconciliation/session/login/",JSONObject().put("username",username).put("password",String(password)))
                check(login.getBoolean("authenticated") && !login.isNull("user_id"));actor=login.get("user_id").toString();check(actor.matches(Regex("[1-9][0-9]{0,18}")))
                csrf=login.getString("csrf_token")
                val q=JSONObject().put("schema_version","1.0").put("reconciliation_id",query.toString()).put("request_id",row.requestId.toString())
                    .put("modality",b.modality.wire).put("digest",row.digest).put("body",row.body)
                val r=call("/api/input/events/${b.eventId}/sources/${b.sourceId}/reconcile/",q)
                check(r.keys().asSequence().toSet()==setOf("schema_version","reconciliation_id","actor_id","event_id","source_id","modality","request_id","digest","status","receipt_id","received_at"))
                check(r.getString("schema_version")=="1.0" && r.getString("actor_id")==actor && r.getString("reconciliation_id")==query.toString())
                check(r.getString("event_id")==b.eventId.toString() && r.getString("source_id")==b.sourceId.toString() && r.getString("modality")==b.modality.wire)
                check(r.getString("request_id")==row.requestId.toString() && r.getString("digest")==row.digest)
                check(r.getString("status") in setOf("confirmed","unknown","conflict"))
                if(r.getString("status")=="confirmed"){UUID.fromString(r.getString("receipt_id"));OffsetDateTime.parse(r.getString("received_at"))}
                else check(r.isNull("receipt_id") && r.isNull("received_at"))
                result=r
            } finally {
                password.fill('\u0000')
                if(actor.isNotEmpty())logout=runCatching{!call("/api/input/session/logout/",JSONObject()).getBoolean("authenticated")}.getOrDefault(false)
                cookies.clear();csrf="";actor="";client.connectionPool.evictAll();client.dispatcher.executorService.shutdown()
            }
            return VerifiedReconciliation(result ?: error("No verified response"),logout)
        }
    }
}

object TeacherReconciliation {
    fun run(store:AndroidQueueStore,endpoint:LocalEndpoint,username:String,password:CharArray,selected:UUID?,checkpoint:(String)->Unit={}):JSONObject {
        try {
            val (query,row)=store.prepareReconciliation(selected)
            checkpoint("reconcile_after_intent")
            val proof=VerifiedReconciliation.fetch(endpoint,store.binding,row,query,username,password)
            checkpoint("reconcile_after_response")
            val result=store.applyReconciliation(proof)
            checkpoint("reconcile_after_commit")
            return result.put("logout_confirmed",proof.logoutConfirmed)
        } finally {password.fill('\u0000')}
    }
}
