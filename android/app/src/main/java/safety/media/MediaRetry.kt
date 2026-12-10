package safety.media

import java.io.File
import java.io.FileOutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Bounded retries with an append-only, checksummed history. Never stores credentials or media. */
data class MediaRetryState(val key:String="-",val attempts:Int=0,val due:Long=0,val blocked:Boolean=false,val reason:String="ready")
class MediaRetry(private val file:File,private val now:()->Long={System.currentTimeMillis()},
    private val jitter:(Long)->Long={java.util.concurrent.ThreadLocalRandom.current().nextLong(it+1)},
    private val syncDirectory:(File)->Unit={}) {
    companion object {const val MAX_ATTEMPTS=12;const val MAX_WAIT=3600000L;const val MAX_BYTES=1048576L}
    private var generation=0L
    private var chain="0".repeat(64)
    private var state=MediaRetryState()
    init {
        if(file.exists()) {
            check(file.isFile && file.length() in 1..MAX_BYTES){"retry_history_invalid"}
            val raw=file.readBytes();check(raw.last()==10.toByte()){"retry_history_incomplete"}
            raw.toString(Charsets.UTF_8).split('\n').filter{it.isNotEmpty()}.forEach { line ->
                val p=line.split('|');check(p.size==10 && p[0]=="R1" && p[1].toLong()==generation+1 && p[2]==chain)
                check(p[9]==MediaPacket.digest(p.take(9).joinToString("|").toByteArray())){"retry_history_digest"}
                val key=p[3];val attempts=p[4].toInt();val due=p[5].toLong();val blocked=p[6]
                check((key=="-" || key.matches(Regex("[0-9a-f]{64}"))) && attempts in 0..MAX_ATTEMPTS && due>=0 && blocked in setOf("0","1") && p[7].matches(Regex("[a-z0-9_]{1,64}")) && p[8]=="preserved")
                state=MediaRetryState(key,attempts,due,blocked=="1",p[7]);generation++;chain=p[9]
            }
        }
    }
    @Synchronized fun snapshot()=state
    private fun append(s:MediaRetryState) {
        check(generation<Long.MAX_VALUE)
        val body=listOf("R1",generation+1,chain,s.key,s.attempts,s.due,if(s.blocked)1 else 0,s.reason,"preserved").joinToString("|")
        val hash=MediaPacket.digest(body.toByteArray());val bytes=(body+"|"+hash+"\n").toByteArray()
        check(file.length()+bytes.size<=MAX_BYTES){"retry_history_limit"}
        check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
        FileOutputStream(file,true).use{it.write(bytes);it.fd.sync()}
        syncDirectory(file.parentFile!!)
        state=s;chain=hash;generation++
    }
    @Synchronized fun waitMillis():Long {
        if(state.blocked)return MAX_WAIT
        // Backward wall-clock changes cannot overflow or cause an unbounded wait.
        val n=now().coerceAtLeast(0);return if(state.due<=n)0 else (state.due-n).coerceAtMost(MAX_WAIT)
    }
    @Synchronized fun onTransportRestored() {
        if(!state.blocked && state.reason=="network_unconfirmed" && waitMillis()>0){
            append(state.copy(due=0,reason="network_restored"))
        }
    }
    @Synchronized fun beforeAttempt(key:String):Boolean {
        require(key.matches(Regex("[0-9a-f]{64}")))
        if(state.blocked || waitMillis()>0)return false
        if(state.key!="-" && state.key!=key){append(state.copy(blocked=true,reason="head_changed"));return false}
        if(state.attempts>=MAX_ATTEMPTS){append(state.copy(blocked=true,reason="retry_exhausted"));return false}
        // First normal attempt needs no journal write. Retried attempts reserve their next wait
        // before network IO, so killing the app cannot reset the attempt budget.
        if(state.key==key){val a=state.attempts+1;append(state.copy(attempts=a,due=safeDue(delay(a)),reason="attempt_inflight"))}
        return true
    }
    private fun safeDue(ms:Long):Long {val n=now().coerceAtLeast(0);return if(n>Long.MAX_VALUE-ms)Long.MAX_VALUE else n+ms}
    private fun delay(attempt:Int):Long {val base=(1000L shl (attempt-1).coerceIn(0,6)).coerceAtMost(60000);return base+jitter(base/4).coerceIn(0,base/4)}
    private fun parseRetryAfter(value:String?):Long? {
        if(value==null)return null
        if(value.length>128)return MAX_WAIT+1
        val text=value.trim()
        if(text.matches(Regex("[0-9]+")))return text.toLongOrNull()?.let{if(it>MAX_WAIT/1000)MAX_WAIT+1 else it*1000} ?: (MAX_WAIT+1)
        return runCatching {val target=ZonedDateTime.parse(text,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();val n=now().coerceAtLeast(0);if(target<=n)0L else if(target-n>MAX_WAIT)MAX_WAIT+1 else target-n}.getOrNull()
    }
    @Synchronized fun failed(key:String,code:Int?,retryAfter:String?=null,invalidReceipt:Boolean=false) {
        require(key.matches(Regex("[0-9a-f]{64}")))
        val attempts=if(state.key==key)state.attempts.coerceAtLeast(1) else 1
        val retryable=!invalidReceipt && (code==null || code==408 || code==425 || code==429 || (code!=null && code in 500..599 && code!=507))
        val hint=parseRetryAfter(retryAfter)
        val blocked=!retryable || attempts>=MAX_ATTEMPTS || (hint!=null && hint>MAX_WAIT)
        val reason=when {invalidReceipt->"receipt_unconfirmed";hint!=null && hint>MAX_WAIT->"retry_after_review";attempts>=MAX_ATTEMPTS->"retry_exhausted";code==null->"network_unconfirmed";else->"http_$code"}
        append(MediaRetryState(key,attempts,safeDue(maxOf(delay(attempts),hint ?: 0)),blocked,reason))
    }
    @Synchronized fun succeeded(key:String) {if(state.key==key)append(MediaRetryState(reason="confirmed"))}
    @Synchronized fun resumeByUser(confirmed:Boolean) {check(confirmed);append(MediaRetryState(reason="user_resume"))}
}
