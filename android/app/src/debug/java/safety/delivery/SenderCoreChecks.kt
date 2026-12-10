package safety.sender.test

import safety.sender.*
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException

/** Test double only: rollback-capable memory store, NOT a persistent Android database. */
class MemoryStore(override val eventId: UUID, seed: List<QueueEntry> = emptyList()) : QueueStore {
    private var rows = seed.toList()
    private var inside = false
    var failCommit = false
    @Synchronized override fun <T> transaction(block: (MutableList<QueueEntry>) -> T): T {
        check(!inside) { "Reentrant transaction" }
        inside = true
        try {
            val working = rows.toMutableList()
            val result = block(working)
            if (failCommit) { failCommit = false; throw IOException("simulated commit failure") }
            rows = working.toList()
            return result
        } finally { inside = false }
    }
}

object SenderCoreChecks {
    private val passed = mutableListOf<String>()
    private fun test(name: String, block: () -> Unit) { println("RUN $name"); block(); passed.add(name); println("PASS $name") }
    private fun expect(block: () -> Unit) {
        try { block() } catch (e: IllegalArgumentException) { return }
        error("Expected validation rejection")
    }
    private fun id(n: Int) = UUID.fromString("00000000-0000-4000-8000-${n.toString().padStart(12, '0')}")
    private val event = id(1)
    private val source = SourceBinding(event, id(2), Modality.LOCATION)
    private val token = "sd1.${id(7)}." + "x".repeat(43)
    private val fixedTime = "2026-10-23T09:00:00+09:00"
    private fun envelope(n: Int = 10, time: String? = fixedTime) = ObservationEnvelope(id(n), Modality.LOCATION, time,
        ObservationStatus.OBSERVED, Payload.Location(37.5,127.0,3.0))
    private fun ack(request: SendRequest, status: Int = 201, receipt: UUID = id(900)): SendResponse {
        val requestId = Regex("\"request_id\":\"([^\"]+)\"").find(request.body)!!.groupValues[1]
        val segments = request.url.split('/')
        return SendResponse(status, mapOf("id" to receipt.toString(), "request_id" to requestId,
            "event_id" to segments[segments.indexOf("events")+1], "source" to mapOf("id" to segments[segments.indexOf("sources")+1])))
    }
    private class Rig(seed: List<QueueEntry> = emptyList()) {
        val store = MemoryStore(event, seed)
        var now = 100000L
        var credential: DeviceCredential? = DeviceCredential(source, token)
        var credentialLookup: (SourceBinding) -> DeviceCredential? = { credential }
        var send: (SendRequest) -> SendResponse = { ack(it) }
        val calls = mutableListOf<SendRequest>()
        fun worker() = SenderCore(store, CredentialProvider { credentialLookup(it) }, TransportPort {
            synchronized(calls) { calls.add(it) }; send(it)
        }, nowMs = { now })
        val core = worker()
        fun one() = core.snapshot().single()
        fun enqueue() = core.enqueue(source, envelope())
    }

    @JvmStatic fun main(args: Array<String>) {
        val out = File(args[0]); out.mkdirs()
        test("exact stable wire envelope and unknown observation clock") {
            val body = envelope().body()
            check(body.contains("\"observed_at\":\"$fixedTime\""))
            check(envelope(time=null).body().contains("\"observed_at\":null"))
            check(body == envelope().body() && !body.contains("token"))
        }
        test("typed envelope all modality/status variants") {
            for (m in Modality.entries) {
                ObservationEnvelope(id(20),m,null,ObservationStatus.MISSING,null)
                for (e in InputError.entries.filter { it != InputError.NONE })
                    ObservationEnvelope(id(21),m,null,ObservationStatus.ERROR,null,e)
                val p = if(m == Modality.LOCATION) Payload.Location(-90.0,180.0,100000.0) else Payload.Media(id(22),60000)
                ObservationEnvelope(id(23),m,fixedTime,ObservationStatus.OBSERVED,p,sourceConfidence=1.0)
            }
        }
        for ((label,value) in listOf("nan" to Double.NaN,"positive infinity" to Double.POSITIVE_INFINITY,"negative infinity" to Double.NEGATIVE_INFINITY)) {
            test("reject $label coordinates and accuracy") {
                expect { Payload.Location(value,0.0,1.0) }; expect { Payload.Location(0.0,value,1.0) }; expect { Payload.Location(0.0,0.0,value) }
            }
        }
        test("measurement and media boundaries") {
            for(p in listOf(Triple(90.1,0.0,1.0),Triple(0.0,-180.1,1.0),Triple(0.0,0.0,-0.1),Triple(0.0,0.0,100001.0)))
                expect { Payload.Location(p.first,p.second,p.third) }
            expect { Payload.Media(id(2),-1) }; expect { Payload.Media(id(2),60001) }
            Payload.Media(id(2),0); Payload.Location(90.0,-180.0,0.0)
        }
        for (time in listOf("2026-10-23T09:00:00", "2026-02-30T00:00:00Z", "x\"\n", "10000-01-01T00:00:00Z", "")) {
            test("reject invalid timestamp ${passed.size}") { expect { envelope(time=time) } }
        }
        test("reject status error mismatch stale payload and false confidence") {
            expect { envelope().copy(status=ObservationStatus.ERROR) }
            expect { envelope().copy(error=InputError.DISCONNECTED) }
            expect { envelope().copy(status=ObservationStatus.MISSING) }
            expect { envelope().copy(status=ObservationStatus.MISSING,payload=null,sourceConfidence=0.0) }
            for(c in listOf(-0.1,1.1,Double.NaN)) expect { envelope().copy(sourceConfidence=c) }
            expect { envelope().copy(modality=Modality.VIDEO) }
            expect { envelope().copy(payload=null) }
        }
        test("same request enqueue is idempotent including after delivery") {
            val r=Rig(); val seq=r.enqueue(); check(r.enqueue()==seq); r.core.flush(true)
            check(r.enqueue()==seq && r.core.snapshot().size==1 && r.one().state==DeliveryState.DELIVERED)
        }
        test("same request changed payload or timestamp rejected") {
            val r=Rig();r.enqueue()
            expect { r.core.enqueue(source,envelope().copy(payload=Payload.Location(0.0,0.0,1.0))) }
            expect { r.core.enqueue(source,envelope(time=null)) }
            check(r.one().attempts==0)
        }
        test("event and modality scopes enforced on enqueue") {
            val r=Rig()
            expect { r.core.enqueue(source.copy(eventId=id(99)),envelope()) }
            expect { r.core.enqueue(source.copy(modality=Modality.VIDEO),envelope()) }
            r.enqueue()
            expect { r.core.enqueue(source.copy(modality=Modality.AUDIO),ObservationEnvelope(id(30),Modality.AUDIO,null,ObservationStatus.MISSING,null)) }
        }
        test("request ID may repeat across distinct sources") {
            val r=Rig();r.enqueue();r.core.enqueue(source.copy(sourceId=id(3)),envelope());check(r.core.snapshot().size==2)
        }
        test("queue 1000 row limit preserves all rows and duplicate still resolves") {
            val r=Rig(); for(i in 0 until 1000)r.core.enqueue(source,envelope(1000+i))
            expect { r.core.enqueue(source,envelope(3000)) };check(r.core.enqueue(source,envelope(1000))==1L)
            check(r.core.snapshot().size==1000)
        }
        test("known offline consumes no attempts or credentials") {
            val r=Rig();r.enqueue();r.credentialLookup={error("must not read credential")}
            check(r.core.flush(false).isEmpty() && r.calls.isEmpty() && r.one().attempts==0)
        }
        test("POST exact endpoint fixture marker bounded transport configuration") {
            val r=Rig();r.enqueue();r.core.flush(true);val req=r.calls.single()
            check(req.url=="http://127.0.0.1:8080/api/device/events/$event/sources/${source.sourceId}/observations/")
            check(req.method=="POST" && req.headers()["Authorization"]=="Device $token")
            check(req.headers()["X-Input-Origin"]=="software_fixture" && req.headers().size==3)
            check(!req.followRedirects && req.timeoutMs==6000 && req.maxResponseBytes==262144)
        }
        for(base in listOf("https://example.com","http://example.com","http://127.0.0.1@evil.test","http://localhost/path",
            "http://localhost?token=x","http://localhost#fragment","http://localhost:0","http://localhost:65536","http://localhost:","http://[::1]:8080")) {
            test("reject non-approved endpoint $base") { expect { LocalEndpoint(base) } }
        }
        test("loopback endpoint forms accepted") { LocalEndpoint("http://localhost");LocalEndpoint("http://localhost:8080/");LocalEndpoint("http://127.0.0.1:80") }
        test("central endpoint requires explicit TLS opt in") {
            check(LocalEndpoint("https://203.0.113.10",allowRemoteTls=true).base=="https://203.0.113.10")
            for(value in listOf("http://203.0.113.10","https://user:pass@example.com","https://example.com/path","https://example.com?token=x"))expect{LocalEndpoint(value,allowRemoteTls=true)}
        }
        test("token malformed and header injection rejected") {
            for(t in listOf("",token+"\r\nX: x",token.dropLast(1),token.replace("sd1.","sd2."))) expect { DeviceCredential(source,t) }
            expect { DeviceCredential(source,token,-1) }
        }
        test("secret payload exception and response are not exposed by diagnostics") {
            val r=Rig();r.enqueue();r.core.flush(true)
            val text=listOf(r.credential,r.calls.single(),r.one(),envelope(),envelope().payload,SendResponse(500,mapOf("secret" to token))).joinToString()
            check(!text.contains(token) && !text.contains("37.5") && !text.contains(fixedTime))
        }
        for (code in listOf(200,201)) test("HTTP $code matching receipt delivers") {
            val r=Rig();r.enqueue();r.send={ack(it,code)};r.core.flush(true)
            check(r.one().state==DeliveryState.DELIVERED && r.one().receiptId==id(900));check(r.core.flush(true).isEmpty())
        }
        for (variant in listOf("null","id missing","id short","id number","request mismatch","event mismatch","source mismatch","source wrong type")) {
            test("invalid success receipt $variant remains pending") {
                val r=Rig();r.enqueue();r.send={req ->
                    val m=ack(req).decodedBody!!.entries.associate { it.key to it.value }.toMutableMap()
                    when(variant) {
                        "id missing"->m.remove("id");"id short"->m["id"]="1-1-1-1-1";"id number"->m["id"]=12
                        "request mismatch"->m["request_id"]=id(50).toString();"event mismatch"->m["event_id"]=id(50).toString()
                        "source mismatch"->m["source"]=mapOf("id" to id(50).toString());"source wrong type"->m["source"]="x"
                    };SendResponse(200,if(variant=="null")null else m)
                };r.core.flush(true);check(r.one().state==DeliveryState.PENDING && r.one().code=="invalid_receipt" && r.one().receiptId==null)
            }
        }
        for(code in listOf(202,204,301,302,307,308,400,401,403,404,409,410,422)) test("HTTP $code blocks without follow-on requests") {
            val r=Rig();r.enqueue();r.send={SendResponse(code)};r.core.flush(true)
            check(r.one().state==DeliveryState.BLOCKED && r.one().code==(if(code==410) "event_closed" else "http_$code"));check(r.core.flush(true).isEmpty() && r.calls.size==1)
        }
        for(code in listOf(408,429,500,502,503,599)) test("HTTP $code retry deadline enforced") {
            val r=Rig();r.enqueue();r.send={SendResponse(code)};r.core.flush(true)
            check(r.one().nextAttemptMs==102000L && r.one().state==DeliveryState.PENDING)
            r.now=101999;check(r.core.flush(true).isEmpty());r.now=102000;r.send={ack(it)};r.core.flush(true);check(r.one().state==DeliveryState.DELIVERED)
        }
        for((header,delay) in listOf("-5" to 1000L,"0" to 1000L,"1" to 1000L,"3601" to 3600000L," 4 " to 4000L,
            "oops" to 2000L,"Wed, 01 Jan 2027 00:00:00 GMT" to 2000L,"999999999999999999999999" to 3600000L)) {
            test("Retry-After $header bounded or fallback") { val r=Rig();r.enqueue();r.send={SendResponse(429,retryAfter=header)};r.core.flush(true);check(r.one().nextAttemptMs==r.now+delay) }
        }
        test("network failure same ID body timestamp then recovered ack") {
            val r=Rig();r.enqueue();r.send={throw IOException("contains $token")};r.core.flush(true)
            check(r.one().code=="network_unconfirmed" && r.one().state==DeliveryState.PENDING);r.now+=2000;r.send={ack(it)};r.core.flush(true)
            check(r.calls[0].body==r.calls[1].body && r.one().state==DeliveryState.DELIVERED)
        }
        test("server committed but response lost only one logical observation") {
            val r=Rig();r.enqueue();val server=mutableMapOf<String,UUID>()
            r.send={req -> val previous=server.putIfAbsent(req.body,id(900));if(previous==null)throw IOException("lost reply");ack(req,200,previous)}
            r.core.flush(true);r.now+=2000;r.core.flush(true)
            check(server.size==1 && r.calls.size==2 && r.one().receiptId==id(900))
        }
        test("commit failure rolls back local ack; recreated worker retries unchanged") {
            val r=Rig();r.enqueue();r.send={req -> r.store.failCommit=true;ack(req)}
            try { r.core.flush(true);error("must throw") } catch(e:IOException) { }
            check(r.one().state==DeliveryState.PENDING && r.one().attempts==0)
            r.send={ack(it,200)};r.worker().flush(true)
            check(r.one().state==DeliveryState.DELIVERED && r.calls[0].body==r.calls[1].body)
        }
        test("snapshot restore simulates restart preserves request and backoff") {
            val r=Rig();r.enqueue();r.send={throw IOException()};r.core.flush(true)
            val resumed=Rig(r.core.snapshot());check(resumed.core.flush(true).isEmpty());resumed.now+=2000;resumed.core.flush(true)
            check(resumed.one().state==DeliveryState.DELIVERED && r.calls.single().body==resumed.calls.single().body)
        }
        test("retry exhaustion ten attempts preserved manual recovery") {
            val r=Rig();r.enqueue();r.send={SendResponse(503)}
            repeat(10) { r.core.flush(true);r.now+=3600000 }
            check(r.calls.size==10 && r.one().code=="retry_exhausted" && r.one().attempts==10)
            r.core.resume(1);r.send={ack(it)};r.core.flush(true);check(r.one().state==DeliveryState.DELIVERED && r.one().attempts==11)
        }
        test("retry exhaustion manual resume gets one attempt not new automatic budget") {
            val r=Rig();r.enqueue();r.send={throw IOException()};repeat(10){r.core.flush(true);r.now+=3600000}
            r.core.resume(1);r.core.flush(true);check(r.one().state==DeliveryState.BLOCKED && r.calls.size==11)
        }
        test("only blocked entry may resume") { val r=Rig();r.enqueue();expect { r.core.resume(1) };expect { r.core.resume(99) };r.core.flush(true);expect { r.core.resume(1) } }
        for(cause in listOf("missing","scope","expired")) test("credential $cause blocks before network") {
            val r=Rig();r.enqueue();r.credential=when(cause){"missing"->null;"scope"->DeviceCredential(source.copy(sourceId=id(66)),token);else->DeviceCredential(source,token,r.now)}
            r.core.flush(true);check(r.calls.isEmpty() && r.one().state==DeliveryState.BLOCKED && r.one().code=="credential_$cause")
        }
        test("401 revoke rotate requires explicit resume unchanged body") {
            val r=Rig();r.enqueue();r.send={SendResponse(401)};r.core.flush(true)
            r.credential=DeviceCredential(source,token.replace("x","y"));check(r.core.flush(true).isEmpty())
            r.core.resume(1);r.send={ack(it)};r.core.flush(true)
            check(r.calls[0].body==r.calls[1].body && r.calls[0].headers()["Authorization"]!=r.calls[1].headers()["Authorization"])
        }
        test("blocked head stops same source but other source continues") {
            val r=Rig();r.enqueue();r.core.enqueue(source,envelope(11));val b=source.copy(sourceId=id(3));r.core.enqueue(b,envelope(12))
            r.credentialLookup={DeviceCredential(it,token)};r.send={if(it.url.contains("/${source.sourceId}/"))SendResponse(409) else ack(it)}
            r.core.flush(true);check(r.calls.size==2)
            check(r.core.snapshot().map{it.state}==listOf(DeliveryState.BLOCKED,DeliveryState.PENDING,DeliveryState.DELIVERED))
        }
        test("backoff head also stops same source while other source progresses") {
            val r=Rig();r.enqueue();r.core.enqueue(source,envelope(11));val b=source.copy(sourceId=id(3));r.core.enqueue(b,envelope(12))
            r.credentialLookup={DeviceCredential(it,token)};r.send={if(it.url.contains("/${source.sourceId}/"))SendResponse(503) else ack(it)}
            r.core.flush(true);check(r.calls.size==2 && r.core.snapshot()[1].attempts==0)
        }
        test("FIFO preserved despite reversed observation timestamps") {
            val r=Rig();r.enqueue();r.core.enqueue(source,envelope(11,"2020-01-01T00:00:00Z"));r.core.flush(true)
            check(r.calls.size==2 && r.calls[0].body.contains(id(10).toString()) && r.calls[1].body.contains(id(11).toString()))
        }
        test("sensor disconnected report delivered without ending transmission queue") {
            val r=Rig();r.core.enqueue(source,ObservationEnvelope(id(10),Modality.LOCATION,null,ObservationStatus.ERROR,null,InputError.DISCONNECTED))
            r.core.enqueue(source,envelope(11));r.core.flush(true);check(r.core.snapshot().all{it.state==DeliveryState.DELIVERED})
        }
        test("corrupted body binding and digest fail closed before HTTP") {
            for(change in listOf<(QueueEntry)->QueueEntry>({it.copy(body=it.body+" ")},{it.copy(binding=source.copy(eventId=id(40)))},{it.copy(digest="broken")})) {
                val r=Rig();r.enqueue();val other=Rig(listOf(change(r.one())));other.core.flush(true)
                check(other.calls.isEmpty() && other.one().code=="local_integrity")
            }
        }
        test("cancellation and unexpected transport bug rollback without receipt") {
            for(e in listOf(CancellationException(),IllegalStateException(),InterruptedException())) {
                val r=Rig();r.enqueue();r.send={throw e}
                try{r.core.flush(true);error("must throw")}catch(actual:Exception){check(actual===e)}
                check(r.one().state==DeliveryState.PENDING && r.one().attempts==0)
            }
        }
        test("interrupted IO rolls back instead of scheduling retry") {
            val r=Rig();r.enqueue();r.send={Thread.currentThread().interrupt();throw java.io.InterruptedIOException()}
            try { r.core.flush(true);error("must throw") } catch(e:java.io.InterruptedIOException) { }
            finally { Thread.interrupted() }
            check(r.one().attempts==0 && r.one().state==DeliveryState.PENDING)
        }
        test("oversized retry header does not enter unbounded integer parser") {
            val r=Rig();r.enqueue();r.send={SendResponse(503,retryAfter="9".repeat(129))};r.core.flush(true)
            check(r.one().nextAttemptMs==r.now+2000)
        }
        test("clock rollback retries once then backoff resumes; observed time stays fixed") {
            val r=Rig();r.enqueue();r.send={throw IOException()};r.core.flush(true);r.now-=60000;r.core.flush(true)
            check(r.calls.size==2 && r.one().nextAttemptMs==r.now+4000);check(r.core.flush(true).isEmpty())
            check(r.calls.all{it.body==envelope().body()})
        }
        test("clock forward upper bound and invalid clock") {
            val r=Rig();r.enqueue();r.send={SendResponse(503)};r.now=SenderCore.MAX_TIME_MS;r.core.flush(true,1)
            check(r.one().nextAttemptMs==SenderCore.MAX_TIME_MS)
            r.now=-1;expect{r.core.flush(true)}
        }
        test("flush limit checked and respected") {
            val r=Rig();r.enqueue();r.core.enqueue(source,envelope(11));expect{r.core.flush(true,0)};expect{r.core.flush(false,101)}
            check(r.core.flush(true,1).size==1 && r.calls.size==1)
        }
        test("32 concurrent workers share one exclusive store; each row sent once") {
            val r=Rig();for(i in 0 until 40)r.core.enqueue(source,envelope(100+i))
            val start=CountDownLatch(1);val pool=Executors.newFixedThreadPool(8)
            val jobs=(0 until 32).map { pool.submit { start.await();r.worker().flush(true) } }
            start.countDown();jobs.forEach{it.get(20,TimeUnit.SECONDS)};pool.shutdown();check(pool.awaitTermination(20,TimeUnit.SECONDS))
            check(r.calls.size==40 && r.calls.map{it.body}.toSet().size==40 && r.core.snapshot().all{it.state==DeliveryState.DELIVERED})
        }
        test("concurrent duplicate enqueue stores one immutable request") {
            val r=Rig();val pool=Executors.newFixedThreadPool(8)
            val jobs=(0 until 32).map{pool.submit<Long>{r.enqueue()}}
            check(jobs.map{it.get(20,TimeUnit.SECONDS)}.toSet()==setOf(1L));pool.shutdown();check(pool.awaitTermination(20,TimeUnit.SECONDS));check(r.core.snapshot().size==1)
        }
        test("transaction reentrancy rejected with rollback") {
            val r=Rig();r.enqueue();r.send={r.core.flush(true);ack(it)}
            try{r.core.flush(true);error("must throw")}catch(e:IllegalStateException){}
            check(r.one().attempts==0)
        }
        // Independent Python verifier reads exact Kotlin wire output and compares policy across all HTTP status values.
        val fixtures=Modality.entries.flatMap { m -> listOf(
            ObservationEnvelope(id(40),m,null,ObservationStatus.MISSING,null),
            ObservationEnvelope(id(41),m,fixedTime,ObservationStatus.ERROR,null,InputError.DISCONNECTED),
            ObservationEnvelope(id(42),m,fixedTime,ObservationStatus.OBSERVED,if(m==Modality.LOCATION)Payload.Location(37.5,127.0,3.0)else Payload.Media(id(80),1000))) }
        File(out,"envelopes.json").writeText(fixtures.joinToString(",","[","]"){"{\"modality\":\"${it.modality.wire}\",\"envelope\":${it.body()}}"})
        val r=Rig();r.enqueue();val row=r.one()
        val vectors=(100..599).map { code ->
            val d=ReceiptPolicy.classify(row,SendResponse(code))
            "{\"status\":$code,\"state\":\"${d.state.name.lowercase()}\",\"code\":\"${d.code}\",\"delay_ms\":${d.delayMs}}"
        }
        File(out,"policy-vectors.json").writeText(vectors.joinToString(",","[","]"))
        File(out,"kotlin-sender-jvm-checks.json").writeText("{\"version\":\"0.15\",\"scope\":\"JVM core with in-memory transactional store and fake transport; not Android or HTTP integration\",\"passed\":${passed.size},\"checks\":"+
            passed.joinToString(",","[","]"){"\"$it\""}+",\"android_runtime\":\"NOT_RUN\"}")
        println("Sender core: ${passed.size} checks passed")
    }
}
