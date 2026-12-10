package safety.delivery

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import safety.sender.*
import safety.sender.http.StrictReceiptJson
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ImportedCredential private constructor(val binding:SourceBinding,private val token:String,val expires:Long?) {
    fun credential()=DeviceCredential(binding,token,expires)
    internal fun json():ByteArray=JSONObject().put("version",1).put("local_test_only",true).put("event_id",binding.eventId.toString())
        .put("source_id",binding.sourceId.toString()).put("modality",binding.modality.wire).put("token",token)
        .apply{if(expires!=null)put("expires_at_ms",expires)}.toString().toByteArray()
    override fun toString()="ImportedCredential(redacted)"
    companion object {
        fun parse(bytes:ByteArray):ImportedCredential {
            require(bytes.size<=8192)
            val j=StrictReceiptJson.decode(bytes) ?: throw DeliveryFailure("credential_format")
            val fields=setOf("version","local_test_only","event_id","source_id","modality","token")
            require(j.keys.containsAll(fields) && j.keys.all{it in fields || it=="expires_at_ms"})
            require(j["version"].toString()=="1" && j["local_test_only"]==true)
            val binding=SourceBinding(UUID.fromString(j["event_id"] as String),UUID.fromString(j["source_id"] as String),
                Modality.entries.single{it.wire==j["modality"]})
            require(binding.modality==Modality.VIDEO) // This unit handles only explicit Meta status fixtures.
            val expiry=j["expires_at_ms"]?.toString()?.toLong() // invalid values fail closed
            return ImportedCredential(binding,j["token"] as String,expiry).also{it.credential()}
        }
    }
}

/** AES-GCM key is non-exportable AndroidKeyStore material. Emulator is NOT hardware-backed evidence. */
class CredentialVault(private val context:Context,root:File=context.noBackupFilesDir,slot:String="credential",namespace:String="") {
    private val alias="student-safety-v030-device"
    init{require(slot in setOf("credential","transition-staged"));require(namespace.matches(Regex("[a-zA-Z0-9_-]{0,80}")))}
    private val file=AtomicFile(File(RecoveryPaths.controlDirectory(root),"$slot.enc").also{it.parentFile!!.mkdirs()})
    private val aad=(context.packageName+"/device-config/v1"+(if(slot=="credential" && namespace.isEmpty())"" else "/$namespace/$slot")).toByteArray()
    private fun key(create:Boolean):SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        if(ks.containsAlias(alias))return ks.getKey(alias,null) as SecretKey
        if(!create)throw DeliveryFailure("credential_key_unavailable")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).setKeySize(256).build())
        }.generateKey()
    }
    @Synchronized fun save(value:ImportedCredential) {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key(true));cipher.updateAAD(aad)
        val plain=value.json()
        val encrypted=try{cipher.doFinal(plain)}finally{plain.fill(0)}
        val out=file.startWrite()
        try{out.write(byteArrayOf(1));out.write(cipher.iv);out.write(encrypted);file.finishWrite(out)}
        catch(e:Exception){file.failWrite(out);throw DeliveryFailure("credential_write_failed")}
    }
    @Synchronized fun read():ImportedCredential? {
        if(!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists())return null
        try {
            val bytes=file.openRead().use{input -> val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(1024);while(out.size()<=8192){val n=input.read(buffer,0,minOf(buffer.size,8193-out.size()));if(n<0)break;out.write(buffer,0,n)};out.toByteArray()}
            require(bytes.size in 30..8192 && bytes[0].toInt()==1)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,bytes.copyOfRange(1,13)));cipher.updateAAD(aad)
            val plain=cipher.doFinal(bytes.copyOfRange(13,bytes.size))
            return try{ImportedCredential.parse(plain)}finally{plain.fill(0)}
        }catch(e:Exception){throw DeliveryFailure("credential_unavailable")}
    }
    @Synchronized fun clear(){file.delete()}
    fun keyIsNonExportable()=key(false).encoded==null
}
