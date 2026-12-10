package safety.sender.http

import safety.sender.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.Socket
import javax.net.SocketFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Actual loopback-only HTTP adapter, with caller-owned lifetime. Android wiring remains separate.
 * One exchange = at most one HTTP request. Retry policy belongs exclusively to SenderCore.
 * cancelInFlight cancels this adapter's currently registered attempts; future calls can still run.
 */
class LocalHttpTransport(private val timeoutMs: Int = 6000,private val nativeSource:Boolean=false) : TransportPort, AutoCloseable {
    private class Attempt {
        @Volatile var cancelled=false
        var call: Call?=null
        @Volatile var retryAfter: String?=null
    }
    private val gate=Any()
    private var closed=false
    private val active=mutableSetOf<Attempt>()
    init { require(timeoutMs in 50..6000) }
    private val client=OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        // JDK's default Socket can still consult the ambient SOCKS ProxySelector.
        .socketFactory(object:SocketFactory() {
            override fun createSocket():Socket=Socket(Proxy.NO_PROXY)
            override fun createSocket(h:String,p:Int):Socket=throw UnsupportedOperationException()
            override fun createSocket(h:String,p:Int,l:InetAddress,lp:Int):Socket=throw UnsupportedOperationException()
            override fun createSocket(h:InetAddress,p:Int):Socket=throw UnsupportedOperationException()
            override fun createSocket(h:InetAddress,p:Int,l:InetAddress,lp:Int):Socket=throw UnsupportedOperationException()
        })
        .dns(object : Dns { override fun lookup(hostname: String): List<InetAddress> {
            // Do not trust system DNS/hosts for the development-only localhost name.
            return if(hostname in setOf("localhost","127.0.0.1"))listOf(InetAddress.getByAddress(byteArrayOf(127,0,0,1))) else Dns.SYSTEM.lookup(hostname)
        } })
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .protocols(listOf(Protocol.HTTP_1_1)).connectionSpecs(listOf(ConnectionSpec.MODERN_TLS,ConnectionSpec.CLEARTEXT))
        .connectionPool(ConnectionPool(0,1,TimeUnit.MILLISECONDS))
        .callTimeout(timeoutMs.toLong(),TimeUnit.MILLISECONDS)
        .connectTimeout(timeoutMs.toLong(),TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs.toLong(),TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs.toLong(),TimeUnit.MILLISECONDS)
        .addNetworkInterceptor { chain ->
            val response=chain.proceed(chain.request())
            val attempt=chain.request().tag(Attempt::class.java)!!
            val values=response.headers.values("Retry-After")
            attempt.retryAfter=values.singleOrNull()?.takeIf { it.length<=128 }
            // OkHttp 4.12 can internally retry 503 + Retry-After:0, or parse an overflowing int.
            // Preserve original policy input above; suppress only that library-internal follow-up.
            if(response.code==503)response.newBuilder().header("Retry-After","1").build() else response
        }.build()

    override fun exchange(request: SendRequest): SendResponse {
        if(Thread.currentThread().isInterrupted)throw CancellationException("Transmission interrupted")
        val uri=URI(request.url)
        LocalEndpoint("${uri.scheme}://${uri.rawAuthority}",allowRemoteTls=uri.scheme=="https")
        val uuid="[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"
        require(uri.rawQuery==null && uri.rawFragment==null &&
            uri.rawPath.matches(Regex("/api/device/events/$uuid/sources/$uuid/(observations|control)/")))
        val bytes=request.body.toByteArray(Charsets.UTF_8)
        require(bytes.size<=32768 && request.method=="POST" && !request.followRedirects)
        val headers=request.headers()
        require(headers["Authorization"]?.matches(Regex("Device sd1\\.$uuid\\.[A-Za-z0-9_-]{43}"))==true)
        require(headers["X-Input-Origin"]=="software_fixture")
        val attempt=Attempt()
        val body=object:RequestBody() {
            override fun contentType()="application/json; charset=utf-8".toMediaType()
            override fun contentLength()=bytes.size.toLong()
            override fun isOneShot()=true
            override fun writeTo(sink:BufferedSink){sink.write(bytes)}
        }
        val builder=Request.Builder().url(request.url).post(body).tag(Attempt::class.java,attempt)
        for((key,value)in headers)if(!(nativeSource && key=="X-Input-Origin"))builder.header(key,value)
        // Do not request gzip (or silently accept a decompression bomb); no connection reuse.
        builder.header("Accept-Encoding","identity").header("Connection","close")
        val call=client.newCall(builder.build());attempt.call=call
        synchronized(gate) {
            if(closed)throw CancellationException("Transport closed")
            active.add(attempt)
        }
        try {
            val answer=call.execute().use { response ->
                if(attempt.cancelled || Thread.currentThread().isInterrupted)throw CancellationException("Transmission cancelled")
                val status=response.code
                if(status!=200 && status!=201) {
                    // Preserve permanent rejection even when its body is huge, malformed, or stalls.
                    call.cancel()
                    return@use SendResponse(status,retryAfter=attempt.retryAfter)
                }
                val decoded=if(validRepresentation(response)) {
                    val length=response.body?.contentLength() ?: -1
                    if(length>request.maxResponseBytes) null
                    else readBounded(response,request.maxResponseBytes)?.let(StrictReceiptJson::decode)
                } else null
                if(decoded==null)call.cancel()
                SendResponse(status,decoded,attempt.retryAfter)
            }
            synchronized(gate) {
                if(attempt.cancelled || Thread.currentThread().isInterrupted)throw CancellationException("Transmission cancelled")
                active.remove(attempt)
            }
            return answer
        } catch(e:IOException) {
            if(attempt.cancelled || Thread.currentThread().isInterrupted)throw CancellationException("Transmission cancelled")
            // No URL, headers, body, token, or original exception cause enters outward diagnostics.
            throw IOException("HTTP exchange unconfirmed")
        } finally {
            call.cancel()
            synchronized(gate){active.remove(attempt)}
        }
    }
    private fun validRepresentation(response:Response):Boolean {
        val types=response.headers.values("Content-Type")
        val type=types.singleOrNull()?.toMediaTypeOrNull() ?: return false
        if(type.type!="application" || type.subtype!="json")return false
        val charset=type.parameter("charset")
        if(charset!=null && !charset.equals("utf-8",ignoreCase=true))return false
        val encoding=response.headers.values("Content-Encoding")
        if(encoding.size>1 || encoding.singleOrNull()?.equals("identity",ignoreCase=true)==false)return false
        val lengths=response.headers.values("Content-Length")
        if(lengths.size>1 || lengths.any{it.toLongOrNull()==null || it.toLong()<0})return false
        if(lengths.isNotEmpty() && response.header("Transfer-Encoding")!=null)return false
        return true
    }
    private fun readBounded(response:Response,max:Int):ByteArray? {
        val stream=response.body?.byteStream() ?: return null
        val output=ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        while(true) {
            val size=stream.read(buffer,0,minOf(buffer.size,max+1-output.size()))
            if(size<0)return output.toByteArray()
            output.write(buffer,0,size)
            if(output.size()>max)return null
        }
    }
    fun activeCalls():Int=synchronized(gate){active.size}
    fun cancelInFlight()=synchronized(gate) {
        active.forEach { it.cancelled=true;it.call!!.cancel() }
    }
    override fun close() {
        synchronized(gate){closed=true;cancelInFlight()}
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
    override fun toString()="LocalHttpTransport(loopback, redacted)"
}
