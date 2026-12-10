package safety.media
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
object MediaRetryChecks {
    @JvmStatic fun main(args:Array<String>) {
        val dir=File(args[0],"retry-checks-v056");check(!dir.exists());check(dir.mkdirs())
        var now=1800000000000L;var count=0
        fun ok(value:Boolean){check(value);count++}
        val key="a".repeat(64);val other="b".repeat(64);val f=File(dir,"retry.log")
        var r=MediaRetry(f,{now},{0})
        ok(r.beforeAttempt(key));ok(!f.exists());r.failed(key,503)
        ok(r.snapshot().attempts==1 && r.waitMillis()==1000L);ok(!r.beforeAttempt(key))
        val raw=f.readBytes();r=MediaRetry(f,{now},{0});ok(r.waitMillis()==1000L && f.readBytes().contentEquals(raw))
        now+=1000;ok(r.beforeAttempt(key));ok(r.snapshot().attempts==2)
        // Process death after a retry was admitted must preserve the attempt and delay.
        r=MediaRetry(f,{now},{0});ok(r.waitMillis()==2000L && !r.beforeAttempt(key));now+=2000
        ok(r.beforeAttempt(key));r.failed(key,429,"120");ok(r.waitMillis()==120000L)
        now+=120000;ok(r.beforeAttempt(key));r.succeeded(key);ok(r.snapshot().key=="-" && r.waitMillis()==0L)
        ok(f.length()>raw.size);ok(r.beforeAttempt(other));r.failed(other,401);ok(r.snapshot().blocked)
        ok(!r.beforeAttempt(other));ok(runCatching{r.resumeByUser(false)}.isFailure);r.resumeByUser(true);ok(!r.snapshot().blocked)
        for(code in listOf(400,403,404,409,413,415,507,302)) {
            r.failed(key,code);ok(r.snapshot().blocked);r.resumeByUser(true)
        }
        for(code in listOf(null,408,425,429,500,502,503,504)) {
            r.failed(key,code);ok(!r.snapshot().blocked && r.waitMillis()>=1000);r.resumeByUser(true)
        }
        r.failed(key,200,invalidReceipt=true);ok(r.snapshot().blocked);r.resumeByUser(true)
        r.failed(key,429,"999999999999999999999999");ok(r.snapshot().blocked && r.snapshot().reason=="retry_after_review");r.resumeByUser(true)
        r.failed(key,503,"bad-date");ok(r.waitMillis()==1000L);r.resumeByUser(true)
        val date=DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now+60000).atZone(ZoneOffset.UTC))
        r.failed(key,503,date);ok(r.waitMillis()==60000L);r.resumeByUser(true)
        r.failed(key,null);now-=30000;ok(!r.beforeAttempt(key));now+=31000
        ok(!r.beforeAttempt(other) && r.snapshot().reason=="head_changed");r.resumeByUser(true)
        r.failed(key,null)
        while(!r.snapshot().blocked){now+=100000;ok(r.beforeAttempt(key));r.failed(key,503)}
        ok(r.snapshot().attempts==12 && r.snapshot().reason=="retry_exhausted")
        ok(MediaRetry(f,{now},{0}).snapshot().blocked)
        val corrupt=File(dir,"partial.log");corrupt.writeBytes(f.readBytes()+byteArrayOf(82))
        ok(runCatching{MediaRetry(corrupt,{now},{0})}.isFailure);ok(corrupt.readBytes().last()==82.toByte())
        val tamper=File(dir,"tamper.log");tamper.writeText(f.readText().replaceFirst("network_unconfirmed","network_confirmed"))
        ok(runCatching{MediaRetry(tamper,{now},{0})}.isFailure)
        val jitter=MediaRetry(File(dir,"jitter.log"),{now},{it});jitter.failed(key,503);ok(jitter.waitMillis()==1250L)
        val routeFile=File(dir,"route.log")
        var route=MediaRetry(routeFile,{now},{0})
        route.failed(key,null);route.onTransportRestored()
        ok(route.waitMillis()==0L && route.snapshot().attempts==1 && route.snapshot().key==key)
        val released=routeFile.readBytes();route.onTransportRestored()
        ok(released.contentEquals(routeFile.readBytes()))
        route=MediaRetry(routeFile,{now},{0});ok(route.beforeAttempt(key))
        route.onTransportRestored();ok(route.waitMillis()==2000L && route.snapshot().attempts==2)
        route.failed(key,503,"12");route.onTransportRestored();ok(route.waitMillis()==12000L)
        route.failed(key,429,"31");route.onTransportRestored();ok(route.waitMillis()==31000L)
        route.failed(key,403);route.onTransportRestored();ok(route.snapshot().blocked)
        route.resumeByUser(true);route.failed(key,200,invalidReceipt=true)
        route.onTransportRestored();ok(route.snapshot().blocked)
        File(args[0],"media-retry-checks.json").writeText("{\"passed\":$count,\"physical\":false}")
        println("MediaRetryChecks passed: $count")
    }
}
