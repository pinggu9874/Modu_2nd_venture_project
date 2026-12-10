package safety.delivery
import android.app.Instrumentation
import android.os.Bundle
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Shell-invoked debug instrumentation. Runs only on an emulator and a loopback synthetic origin. */
class FieldEmulatorChecks:Instrumentation(){
    private var dispatch:String?=null
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);dispatch=arguments?.getString("dispatch");start()}
    override fun onStart(){val result=Bundle();try{
        if(dispatch?.startsWith("offline80-")==true){result.putString("check",TeacherOfflineChecks80.run(this,dispatch!!.removePrefix("offline80-")));result.putString("passed","true");finish(-1,result);return}
        if(dispatch=="pages78"){result.putString("check",NoticePagesChecks78.run(this));result.putString("passed","true");finish(-1,result);return}
        if(dispatch=="query79"){result.putString("check",QueryChecks79.run(this));result.putString("passed","true");finish(-1,result);return}
        dispatch?.let{result.putString("check",DispatchTrial.run(targetContext,it));result.putString("passed","true");finish(-1,result);return}
        check(Build.HARDWARE in setOf("ranchu","goldfish"));val ctx=targetContext;val fixture=File(ctx.noBackupFilesDir,"v057-emulator-only.json");val cfg=JSONObject(fixture.readText());check(cfg.getString("origin")=="http://127.0.0.1:18457")
        val store=FieldStore(ctx);store.importConfig(cfg);val checks=mutableListOf<String>();fun ok(s:String){checks.add(s)}
        check(store.config()!!.getString("session_id")==cfg.getString("session_id"));check(!File(store.root,"active.enc").readBytes().toString(Charsets.UTF_8).contains(cfg.getString("session_id")));ok("keystore_config_roundtrip")
        check(!FieldRuntime.running);ok("no_automatic_capture")
        FieldRuntime.start(ctx,false);val limit=System.currentTimeMillis()+30000
        while(!FieldRuntime.allowed()&&System.currentTimeMillis()<limit)Thread.sleep(100);check(FieldRuntime.allowed()){FieldRuntime.status};ok("authenticated_server_feed")
        val before=store.items(cfg).size;FieldRuntime.location(37.123,127.123,5.0,System.currentTimeMillis());check(store.items(cfg).size==before+1);ok("real_android_queue_synthetic_location")
        val packet=store.items(cfg).last();val saved=store.read(packet);check(!packet.readBytes().toString(Charsets.UTF_8).contains("37.123"));ok("encrypted_packet")
        val timeout=System.currentTimeMillis()+30000;while(store.receipt(packet)==null&&System.currentTimeMillis()<timeout)Thread.sleep(100)
        check(store.receipt(packet)!=null){FieldRuntime.status};check(store.pending(cfg).none{it==packet});check(store.read(packet).getString("digest")==saved.getString("digest"));ok("exact_wire_receipt_and_original_retained")
        FieldRuntime.stop();FieldRuntime.location(37.0,127.0,5.0,System.currentTimeMillis());check(store.items(cfg).size==before+1);ok("stopped_capture_no_new_row")
        store.importConfig(cfg);check(store.items(cfg).size==before+1);ok("config_reimport_preserves_queue")
        val partial=File(packet.path+".new");partial.writeText("synthetic interrupted write");check(runCatching{store.items(cfg)}.isFailure);check(partial.exists());ok("partial_file_blocks_and_preserves")
        result.putString("checks",checks.joinToString(","));result.putString("passed","true");finish(-1,result)
    }catch(e:Throwable){result.putString("passed","false");result.putString("reason",e.javaClass.simpleName+":"+(e.message?:"").take(140));finish(0,result)}finally{FieldRuntime.stop()}}
}
