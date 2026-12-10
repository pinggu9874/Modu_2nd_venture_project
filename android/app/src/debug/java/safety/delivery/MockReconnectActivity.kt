package safety.delivery

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelStore
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import com.meta.wearable.dat.externalsampleapps.cameraaccess.camera.CameraViewModel
import com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables.WearablesViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File

/** Local-only SDK integration test. No paired or physical device can enter this activity. */
class MockReconnectActivity:ComponentActivity(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        if(Build.HARDWARE !in setOf("ranchu","goldfish")){finish();return}
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val fixture=File(noBackupFilesDir,"v069-mock-input.json")
        if(!fixture.isFile){finish();return}
        val cfg=JSONObject(fixture.readText())
        val field=cfg.getJSONObject("field")
        check(field.getString("origin")=="http://127.0.0.1:18467")
        val kit=MockDeviceKit.getInstance(applicationContext)
        scope.launch{
            val outcome=JSONObject().put("success",false)
            val store=ViewModelStore()
            var glasses:MockGlasses?=null
            val policy=VideoContinuation()
            val stageFile=File(noBackupFilesDir,"v069-mock-"+field.getString("session_id")+"-stage.txt")
            fun stage(name:String){stageFile.writeText(name);outcome.put("stage",name)}
            try{
                stage("setup")
                withContext(Dispatchers.IO){
                    FieldStore(applicationContext).importConfig(field)
                    AndroidDeliveryHub.changeEndpoint(applicationContext,field.getString("origin"))
                    AndroidDeliveryHub.importCredential(applicationContext,cfg.getJSONObject("video").toString().toByteArray(),preservationConfirmed=true)
                    FieldRuntime.start(applicationContext,cfg.optBoolean("synthetic_channel_load"))
                }
                withTimeout(65000){
                    val diagnostic=File(noBackupFilesDir,"demo74-gate-"+field.getString("session_id")+".txt")
                    while(!AndroidDeliveryHub.canCollect()){
                        diagnostic.writeText(FieldRuntime.status+" | "+FieldRuntime.profileLabel()+" | "+AndroidDeliveryHub.current()?.gateSummary())
                        delay(500)
                    }
                }
                withContext(Dispatchers.IO){AndroidDeliveryHub.current()!!.startMedia()}
                stage("pair")
                withContext(Dispatchers.Default){kit.enable()}
                val device=withContext(Dispatchers.Default){kit.pairGlasses(GlassesModel.RAYBAN_META).getOrThrow()}
                glasses=device
                withContext(Dispatchers.Default){device.powerOn();device.unfold();device.don()}
                val feed=File(cacheDir,"mock-fixture-069.mp4")
                withContext(Dispatchers.IO){assets.open("plant.mp4").use{src->feed.outputStream().use{src.copyTo(it)}}}
                device.services.camera.setCameraFeed(Uri.fromFile(feed))
                val wear=WearablesViewModel(application);store.put("wear",wear)
                wear.onPermissionsResult(mapOf("android.permission.BLUETOOTH_CONNECT" to true)){}
                withTimeout(25000){wear.uiState.first{it.hasActiveDevice && it.isRegistered}}
                kit.permissions.set(Permission.CAMERA,PermissionStatus.Granted)
                kit.permissions.setRequestResult(Permission.CAMERA,PermissionStatus.Granted)
                val vm=CameraViewModel(application,wear);store.put("camera",vm)
                vm.disableSafetyAudioForTest()
                setContent {
                    val ui by vm.uiState.collectAsState()
                    val w by wear.uiState.collectAsState()
                    VideoStatusPanel(this@MockReconnectActivity,policy,ui.isStreaming,ui.hasSession,ui.isSessionActive,ui.isBusy,
                        ui.hasStream,w.hasActiveDevice,ui.showCameraPermissionRedirectConfirm,vm::startSession,vm::startStreaming,vm::stopStreaming)
                }
                val diagnostic=File(noBackupFilesDir,"v069-diag-"+field.getString("session_id")+".txt")
                scope.launch{
                    while(isActive){
                        val u=vm.uiState.value
                        diagnostic.appendText(stageFile.readText()+" "+policy.description()+" generation="+FieldRuntime.captureGeneration.get()+
                            " dev="+wear.uiState.value.hasActiveDevice+" focus="+hasWindowFocus()+" session="+u.sessionState.name+
                            " stream="+u.streamState.name+" busy="+u.isBusy+" dialog="+u.showCameraPermissionRedirectConfirm+
                            " "+AndroidDeliveryHub.current()?.gateSummary()?.replace("\n"," / ")+"\n")
                        delay(1500)
                    }
                }
                stage("first_stream")
                vm.startSession()
                withTimeout(20000){vm.uiState.first{it.isSessionActive}}
                policy.enabled=true;policy.userPreview();vm.startStreaming()
                withTimeout(30000){vm.uiState.first{it.isStreaming && it.hasReceivedFirstFrame}};delay(1500)
                val hold=cfg.optInt("hold_seconds",0)
                if(hold>0){
                    require(hold in setOf(60,3600))
                    stage("continuous_sdk_stream")
                    val started=android.os.SystemClock.elapsedRealtime()
                    // Only this emulator activity can supply synthetic PCM and coordinates.
                    // The SDK microphone stays disabled while its camera supplies actual mock frames.
                    val synthetic=if(cfg.optBoolean("synthetic_channel_load"))async(Dispatchers.Default){
                        val pcm=ByteArray(2048){(it%229).toByte()}
                        var audio=0;var locations=0;var status=0;var nextLocation=0
                        for(i in 0 until hold*1000/64){
                            val remaining=started+i*64L-android.os.SystemClock.elapsedRealtime()
                            if(remaining>0)delay(remaining)
                            if(FieldRuntime.audioEnabled()){FieldRuntime.pcm(java.nio.ByteBuffer.wrap(pcm),i*64000L);audio++}
                            if(i*64>=nextLocation*5000 && nextLocation<hold/5){
                                if(FieldRuntime.allowed()){
                                    FieldRuntime.location(0.0,0.0,4.0,System.currentTimeMillis());locations++
                                    if(nextLocation%2==0){FieldRuntime.health(80,"granted","connected");status++}
                                }
                                nextLocation++
                            }
                        }
                        JSONObject().put("audio",audio).put("location",locations).put("status",status)
                    } else null
                    while(android.os.SystemClock.elapsedRealtime()-started<hold*1000L){
                        check(vm.uiState.value.isStreaming && vm.uiState.value.hasReceivedFirstFrame){"mock_stream_interrupted"}
                        delay(250)
                    }
                    outcome.put("sdk_stream_ms",android.os.SystemClock.elapsedRealtime()-started)
                    synthetic?.let{outcome.put("synthetic_field_generated",it.await())}
                }
                stage("power_off")
                withContext(Dispatchers.Default){device.powerOff()}
                withTimeout(20000){vm.uiState.first{!it.hasSession && !it.hasStream}}
                delay(2500)
                stage("rewear")
                withContext(Dispatchers.Default){device.powerOn();device.unfold();device.don()}
                withTimeout(35000){vm.uiState.first{it.isStreaming && it.hasReceivedFirstFrame}}
                outcome.put("rewear_resumed",true);delay(1500)
                stage("interrupt_feed")
                withTimeout(22000){vm.uiState.first{!it.hasStream}}
                stage("restore_feed")
                withTimeout(35000){vm.uiState.first{it.isStreaming && it.hasReceivedFirstFrame}}
                outcome.put("network_resumed",true);delay(1000)
                stage("teacher_stop")
                policy.stop();vm.endSession()
                withTimeout(18000){vm.uiState.first{!it.hasSession && !it.hasStream}}
                delay(6500);check(!vm.uiState.value.hasSession && !vm.uiState.value.hasStream)
                outcome.optJSONObject("synthetic_field_generated")?.let { made ->
                    withContext(Dispatchers.IO){
                        val saved=FieldStore(applicationContext)
                        val inputs=made.getInt("audio")+made.getInt("location")+made.getInt("status")
                        withTimeout(120000){
                            while(true){
                                val counts=saved.ledger.readableDatabase.rawQuery(
                                    "SELECT COUNT(*),COUNT(ack) FROM items WHERE path LIKE ?",arrayOf(saved.base(field).path+"/%")
                                ).use{it.moveToFirst();it.getInt(0) to it.getInt(1)}
                                if(counts.first>=inputs && counts.first==counts.second)break
                                delay(250)
                            }
                        }
                    }
                }
                outcome.put("manual_stop_retained",true).put("success",true)
            }catch(e:Exception){outcome.put("failure",e.javaClass.simpleName)}
            finally{
                policy.stop();store.clear()
                try{glasses?.let{kit.unpairDevice(it)};kit.disable()}finally{
                    withContext(Dispatchers.IO){FieldRuntime.stop();AndroidDeliveryHub.current()?.pauseMedia()}
                    File(noBackupFilesDir,"v069-mock-"+field.getString("session_id")+"-result.json").writeText(outcome.toString())
                    finish()
                }
            }
        }
    }
    override fun onDestroy(){scope.cancel();super.onDestroy()}
}
