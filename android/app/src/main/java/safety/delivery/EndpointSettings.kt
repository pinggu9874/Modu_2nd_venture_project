package safety.delivery
import android.content.Context
import android.util.AtomicFile
import safety.sender.LocalEndpoint
import java.io.File
object EndpointSettings {
    private fun path(context:Context)=File(context.noBackupFilesDir,"server-origin-v055.txt")
    fun load(context:Context):LocalEndpoint {
        val p=path(context)
        check(!File(p.path+".new").exists() && !File(p.path+".bak").exists()){"server_origin_recovery_required"}
        val value=if(p.exists()){check(p.length() in 1..512);p.readText()} else "http://127.0.0.1:18030"
        return LocalEndpoint(value,allowRemoteTls=true)
    }
    fun save(context:Context,value:String){
        val endpoint=LocalEndpoint(value.trim(),allowRemoteTls=true);check(endpoint.base.length<=512)
        val target=path(context);val f=AtomicFile(target);val stream=f.startWrite()
        try{stream.write(endpoint.base.toByteArray());f.finishWrite(stream)}catch(e:Exception){f.failWrite(stream);throw e}
    }
}
