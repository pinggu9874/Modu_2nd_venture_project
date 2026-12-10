package safety.delivery

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import safety.sender.LocalEndpoint
import java.util.UUID

object FieldPolicy {
    const val LIMIT=256L*1024*1024
    fun retryDelay(attempt:Int)=minOf(60000L,1000L shl minOf(6,maxOf(0,attempt-1)))
    fun retryable(code:Int)=code==0||code==408||code==425||code==429||(code in 500..599&&code!=507)
    fun validLocation(lat:Double,lon:Double,accuracy:Double)=lat.isFinite()&&lon.isFinite()&&accuracy.isFinite()&&lat in -90.0..90.0&&lon in -180.0..180.0&&accuracy in 0.0..100000.0
}

/** Independent namespace. Never mutates prior video queues or their credentials. */
class FieldStore(val context:Context) {
    val root=File(context.noBackupFilesDir,"field-v057").apply{mkdirs()}
    private fun key(create:Boolean):SecretKey = synchronized(keyGate) {
        cachedKey?.let{return it}
        val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)};val name="student-safety-field-v057"
        if(ks.containsAlias(name))return (ks.getKey(name,null) as SecretKey).also{cachedKey=it}
        check(create){"field_key_unavailable"}
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{init(KeyGenParameterSpec.Builder(name,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())}.generateKey().also{cachedKey=it}
    }
    private fun aad(file:File)=(context.packageName+"/field/"+file.relativeTo(root).path).toByteArray()
    private fun sessionKey(file:File,create:Boolean):SecretKey {
        val session=UUID.fromString(file.parentFile!!.parentFile!!.name)
        val wrapped=File(root,"audio-keys-v069/$session.enc")
        return synchronized(keyGate){
            val marker=File(wrapped.path+".initialized")
            check(!File(wrapped.path+".new").exists() && !File(wrapped.path+".bak").exists())
            if(!wrapped.isFile){sessionKeys.remove(wrapped.path);check(!marker.exists()){"audio_session_key_missing"}}
            sessionKeys[wrapped.path] ?: run {
                val secret=if(wrapped.exists()){
                    val v=FieldStore(context).read(wrapped);check(v.getString("session")==session.toString())
                    android.util.Base64.decode(v.getString("key"),android.util.Base64.NO_WRAP)
                }else{
                    check(create){"audio_session_key_unavailable"}
                    check(wrapped.parentFile!!.mkdirs() || wrapped.parentFile!!.isDirectory)
                    check(marker.mkdir()){"audio_key_recovery_required"}
                    val raw=ByteArray(32).also{java.security.SecureRandom().nextBytes(it)}
                    FieldStore(context).write(wrapped,JSONObject().put("session",session.toString()).put("key",android.util.Base64.encodeToString(raw,android.util.Base64.NO_WRAP)))
                    raw
                }
                try{check(marker.isDirectory || marker.mkdir());check(secret.size==32);javax.crypto.spec.SecretKeySpec(secret,"AES").also{sessionKeys.put(wrapped.path,it)}}
                finally{secret.fill(0)}
            }
        }
    }
    private fun encrypt(file:File,plain:ByteArray):ByteArray {
        val audio=file.parentFile?.name=="audio" && file.parentFile?.parentFile?.parentFile?.name=="queue"
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,if(audio)sessionKey(file,true) else key(true))
        cipher.updateAAD(aad(file))
        return (if(audio)audioPrefix else byteArrayOf())+cipher.iv+cipher.doFinal(plain)
    }
    private fun decrypt(file:File,bytes:ByteArray):JSONObject {
        val tagged=bytes.size>=audioPrefix.size+28 && audioPrefix.indices.all{bytes[it]==audioPrefix[it]}
        fun open(offset:Int,k:SecretKey):JSONObject {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,k,GCMParameterSpec(128,bytes,offset,12));cipher.updateAAD(aad(file))
            return JSONObject(String(cipher.doFinal(bytes,offset+12,bytes.size-offset-12)))
        }
        if(tagged && file.parentFile?.name=="audio"){
            try{return open(audioPrefix.size,sessionKey(file,false))}
            catch(e:Exception){return try{open(0,key(false))}catch(_:Exception){throw e}}
        }
        return open(0,key(false))
    }
    @Synchronized fun write(file:File,value:JSONObject,replace:Boolean=false){
        check(file.canonicalPath.startsWith(root.canonicalPath+File.separator));check(replace||!file.exists())
        check(!File(file.path+".new").exists()&&!File(file.path+".bak").exists()){"field_recovery_required"}
        file.parentFile!!.mkdirs();val originalText=value.toString();val sealed=encrypt(file,originalText.toByteArray())
        val af=AtomicFile(file);val stream=af.startWrite()
        try{stream.write(sealed);af.finishWrite(stream)}catch(e:Exception){af.failWrite(stream);throw e}
        if(file.parentFile?.name=="packets" && file.parentFile?.parentFile?.parentFile?.parentFile?.name=="student"){
            val saved=JSONObject(originalText);val body=saved.optJSONObject("body")
            if(body!=null && listOf("request_id","session_id","kind").all { body.opt(it) is String } && saved.optString("digest")==digest(body)){
                val packet=StudentOriginal.from(body)
                if(packet.text.length<=32000)
                    recentStudent.put(file.path,RecentStudent(packet,MessageDigest.getInstance("SHA-256").digest(sealed)))
            }
        }
    }
    @Synchronized fun read(file:File):JSONObject {
        check(file.length() in 28..1000000);check(!File(file.path+".new").exists()&&!File(file.path+".bak").exists()){"field_recovery_required"}
        return decrypt(file,file.readBytes())
    }
    internal data class StudentOriginal(val id:String,val share:String,val kind:String,val text:String,val wireSha:String){
        companion object {
            fun from(body:JSONObject):StudentOriginal {
                val raw=body.toString()
                return StudentOriginal(body.getString("request_id"),body.getString("session_id"),body.getString("kind"),raw,wire(raw))
            }
        }
    }
    internal fun studentOriginal(file:File):StudentOriginal {
        check(file.length() in 28..1000000 && !File(file.path+".new").exists() && !File(file.path+".bak").exists())
        val sealed=file.readBytes()
        recentStudent.get(file.path)?.let { recent ->
            if(MessageDigest.isEqual(recent.hash,MessageDigest.getInstance("SHA-256").digest(sealed)))return recent.original
        }
        val row=decrypt(file,sealed);val body=row.getJSONObject("body")
        check(row.getString("digest")==digest(body))
        return StudentOriginal.from(body)
    }
    fun validateConfig(c:JSONObject){
        check(c.keys().asSequence().toSet()==setOf("origin","event_id","session_id","channels"));LocalEndpoint(c.getString("origin"),allowRemoteTls=true)
        UUID.fromString(c.getString("event_id"));UUID.fromString(c.getString("session_id"));val channels=c.getJSONObject("channels")
        check(channels.has("location")&&channels.keys().asSequence().all{it in setOf("location","audio")})
        channels.keys().forEach { k->val v=channels.getJSONObject(k);check(v.keys().asSequence().toSet()==setOf("source_id","token"));UUID.fromString(v.getString("source_id"));check(v.getString("token").matches(Regex("sd1\\.[0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}"))) }
    }
    private fun identity(c:JSONObject):String{val ch=c.getJSONObject("channels");return listOf(c.getString("origin"),c.getString("event_id"),c.getString("session_id"),ch.keys().asSequence().sorted().map{it+":"+ch.getJSONObject(it).getString("source_id")}.joinToString()).joinToString("|")}
    fun importConfig(c:JSONObject){validateConfig(c);val sid=c.getString("session_id");val anchor=File(root,"config-$sid.enc");if(anchor.exists())check(identity(read(anchor))==identity(c)){"session_scope_changed"}else write(anchor,c);val v=UUID.randomUUID().toString();write(File(root,"config-$sid-$v.enc"),c);write(File(root,"active.enc"),JSONObject().put("session_id",sid).put("version",v),true)}
    fun deactivate(){write(File(root,"active.enc"),JSONObject().put("disabled",true),true)}
    fun config():JSONObject? {val f=File(root,"active.enc");if(!f.exists())return null;val a=read(f);if(a.optBoolean("disabled",false))return null;val id=UUID.fromString(a.getString("session_id")).toString();val version=UUID.fromString(a.getString("version")).toString();return read(File(root,"config-$id-$version.enc")).also{validateConfig(it)}}
    internal val ledger get()=FieldLedger.get(context)
    fun base(c:JSONObject)=File(root,"queue/"+UUID.fromString(c.getString("session_id")))
    fun path(session:String,channel:String,id:String):File {
        require(channel in setOf("location","audio"))
        val dir=File(root,"queue/"+UUID.fromString(session))
        val name=UUID.fromString(id).toString()+".enc"
        val old=File(dir,name)
        return if(old.exists())old else File(File(dir,channel),name)
    }
    fun locate(c:JSONObject,id:String):File {
        val matches=listOf("location","audio").map{path(c.getString("session_id"),it,id)}.distinct().filter{it.exists()}
        return matches.single()
    }
    fun items(c:JSONObject):List<File>{
        val dir=base(c);if(!dir.exists())return emptyList()
        return listOf(dir,File(dir,"audio"),File(dir,"location")).filter{it.isDirectory}.flatMap{
            val files=it.listFiles()?:error("queue_unreadable")
            // Surface unfinished writes under the associated original ID even if the base file is missing.
            files.filter{it.isFile}.map{f->File(f.path.removeSuffix(".new").removeSuffix(".bak").removeSuffix(".receipt.enc").removeSuffix(".retry.enc"))}
                .filter{f->f.name.endsWith(".enc")}.distinct()
        }
    }
    fun seal(f:File,value:JSONObject):ByteArray {
        return encrypt(File(f.path+".receipt.enc"),value.toString().toByteArray())
    }
    fun receipt(f:File,sealed:ByteArray?=ledger.ack(f)):JSONObject? {
        if(sealed!=null){
            check(sealed.size>=28)
            return decrypt(File(f.path+".receipt.enc"),sealed)
        }
        val old=File(f.path+".receipt.enc")
        return if(old.exists()||File(old.path+".new").exists()||File(old.path+".bak").exists())read(old) else null
    }
    fun retry(f:File):JSONObject?=ledger.retry(f) ?: legacyRetry(f)
    fun legacyRetry(f:File):JSONObject?=File(f.path+".retry.enc").let{if(it.exists()||File(it.path+".new").exists()||File(it.path+".bak").exists())read(it) else null}
    fun confirmed(c:JSONObject,f:File,b:JSONObject,ch:String):Boolean {
        val r=receipt(f)?:return false
        check(r.getString("request_id")==b.getString("request_id") && r.getString("session_id")==c.getString("session_id")
            && r.getString("source_id")==c.getJSONObject("channels").getJSONObject(ch).getString("source_id")
            && r.getString("wire_sha256")==wire(b.toString()) && r.getString("digest").matches(Regex("[0-9a-f]{64}")))
        UUID.fromString(r.getString("packet_id"));java.time.Instant.parse(r.getString("received_at"));return true
    }
    fun pending(c:JSONObject)=items(c).filter{it.exists() || !tomb(c.getString("session_id"),it.name.removeSuffix(".enc")).exists()}.filter{f->val row=read(f);!confirmed(c,f,row.getJSONObject("body"),row.getString("channel"))}
    fun tomb(session:String,id:String)=File(root,"cleanup/"+UUID.fromString(session)+"/"+UUID.fromString(id)+".intent.enc")
    fun appBytes():Long {var total=0L;for(dir in listOf(context.filesDir,context.noBackupFilesDir,context.cacheDir,File(context.applicationInfo.dataDir,"databases"),File(context.applicationInfo.dataDir,"shared_prefs"))){if(dir.exists())for(f in dir.walkTopDown()){if(f.isFile)total+=f.length()}};return total}
    @Synchronized fun enqueue(c:JSONObject,channel:String,body:JSONObject){
        val cap=StorageCapacity.get(context);val f=path(c.getString("session_id"),channel,body.getString("request_id"))
        cap.fieldCollection(65536L){write(f,JSONObject().put("channel",channel).put("body",body).put("digest",digest(body)))}
        FieldRuntime.published(f,body)
    }
    /** Atomically publish under the legacy queue AAD; no partial file is visible to its readers. */
    private fun confirmedReplay(file:File)=receipt(file)!=null
    fun publishAudio(session:String,b:JSONObject){
        val id=UUID.fromString(b.getString("request_id"));val dst=path(session,"audio",id.toString())
        val intent=tomb(session,id.toString());if(intent.exists() && !dst.exists()){check(read(intent).getString("local_digest")==digest(b));return}
        fun verifyExisting(){
            val item=read(dst)
            check(item.getString("channel")=="audio" && item.getString("digest")==digest(b) &&
                item.getJSONObject("body").toString()==b.toString()){"audio_request_conflict"}
        }
        if(dst.exists()){verifyExisting();if(!confirmedReplay(dst))FieldRuntime.published(dst,b);return}
        check(dst.parentFile!!.mkdirs() || dst.parentFile!!.isDirectory)
        val staging=File(root,"audio-publish-v063");check(staging.mkdirs() || staging.isDirectory)
        val tmp=File.createTempFile("publish-",".enc",staging)
        val json=JSONObject().put("channel","audio").put("body",b).put("digest",digest(b))
        tmp.outputStream().use{it.write(encrypt(dst,json.toString().toByteArray()));it.fd.sync()}
        // One promotion executor owns these IDs. Both directories share the private app filesystem.
        try{java.nio.file.Files.move(tmp.toPath(),dst.toPath())}
        catch(e:java.nio.file.FileAlreadyExistsException){verifyExisting();check(tmp.delete())}
        FieldRuntime.published(dst,b)
    }
    fun countSummary(c:JSONObject)="미확인 ${pending(c).size} / 전체 ${items(c).size} · 앱 저장 ${appBytes()/1024/1024} MiB"
    companion object {
        private data class RecentStudent(val original:StudentOriginal,val hash:ByteArray)
        // Immutable, bounded, process-local accelerator. The encrypted disk file must match on every use.
        private val recentStudent=object:android.util.LruCache<String,RecentStudent>(512*1024){
            override fun sizeOf(key:String,value:RecentStudent)=2*(key.length+value.original.text.length)+512
        }
        private val audioPrefix="SSAF069A".toByteArray(Charsets.US_ASCII)
        private val sessionKeys=android.util.LruCache<String,SecretKey>(4)
        private val keyGate=Any()
        private var cachedKey:SecretKey?=null
        private val digits="0123456789abcdef"
        private fun hex(bytes:ByteArray)=buildString(bytes.size*2){
            for(byte in bytes){val v=byte.toInt() and 255;append(digits[v ushr 4]);append(digits[v and 15])}
        }
        fun wire(raw:String)=hex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()))
        fun canonical(v:Any?):String=when(v){is JSONObject->v.keys().asSequence().sorted().joinToString(",","{","}"){JSONObject.quote(it)+":"+canonical(v.get(it))};is JSONArray->(0 until v.length()).joinToString(",","[","]"){canonical(v.get(it))};null,JSONObject.NULL->"null";is String->JSONObject.quote(v);is Number->JSONObject.numberToString(v);else->v.toString()}
        fun digest(v:JSONObject)=wire(canonical(v))
    }
}
