package safety.delivery
import androidx.activity.ComponentActivity
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.widget.*
import com.meta.wearable.dat.core.Wearables
import org.json.JSONObject
import java.io.File
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
class FieldSetup:ComponentActivity(){
 private val scope=MainScope()
 private lateinit var stateText:TextView
 private lateinit var connect:Button
 private lateinit var update:Button
 private var initialized=false
 private var readinessStarted=false
 private var launched=false
 private var probe:com.meta.wearable.dat.core.session.DeviceSession?=null
 private val handler=android.os.Handler(android.os.Looper.getMainLooper())
 private fun stopProbe(){val session=probe;probe=null;session?.stop()}
 private fun trace(phase:String){
  val state=Wearables.registrationState.value
  android.util.Log.i("Safety73Register","phase=$phase state=$state devMode=${Wearables.isDevMode} devices=${Wearables.devices.value.size}")
  stateText.text="SDK 등록 상태 · $state"
  connect.isEnabled=state==RegistrationState.AVAILABLE && !launched
  update.isEnabled=state==RegistrationState.REGISTERED
 }
 override fun onResume(){
  super.onResume()
  if(intent.getBooleanExtra("report",false)||intent.hasExtra("audio_report")||intent.hasExtra("quiesce_test"))return
  if(checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return
  if(!initialized){
   Wearables.initialize(this)
   initialized=true
   scope.launch{Wearables.registrationState.collect{trace("state")}}
  }
  launched=false
  trace("resume")
  if(!readinessStarted && intent.hasExtra("sdk_probe")){
   readinessStarted=true
   val id=java.util.UUID.fromString(intent.getStringExtra("sdk_probe"))
   scope.launch{
    for(i in 0 until 20){if(Wearables.registrationState.value==RegistrationState.REGISTERED && Wearables.devices.value.size==1)break;kotlinx.coroutines.delay(250)}
    val report=SdkReadiness77.read().put("version",BuildInfo77.VERSION).put("source_sha256",BuildInfo77.SOURCE_SHA256)
    val file=File(noBackupFilesDir,"sdk-readiness77-$id.json");check(file.createNewFile());file.writeText(report.toString())
    stateText.text="등록·기기 상태 확인 기록 완료 · "+report.optString("registration")
   }
  }
 }
 override fun onStop(){stopProbe();super.onStop()}
 override fun onDestroy(){handler.removeCallbacksAndMessages(null);scope.cancel();super.onDestroy()}
 override fun onCreate(saved:Bundle?){super.onCreate(saved)
  check(Build.MODEL=="SM-G991N" && packageName.endsWith(".regfix73") && com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
  val ui=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL};setContentView(ui)
  val label=TextView(this);ui.addView(label);label.text="학생안전망 ${BuildInfo77.VERSION} · 시험 준비"
  stateText=TextView(this);ui.addView(stateText)
  fun button(title:String,action:()->Unit)=Button(this).apply{text=title;setOnClickListener{runCatching(action).onFailure{label.text=it.message}};ui.addView(this)}
  button("1. 시험 앱 권한 확인"){requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT,android.Manifest.permission.ACCESS_FINE_LOCATION,android.Manifest.permission.ACCESS_COARSE_LOCATION,android.Manifest.permission.POST_NOTIFICATIONS),73)}
  connect=button("2. Meta AI에서 안경 연결"){
   if(!launched && Wearables.registrationState.value==RegistrationState.AVAILABLE){
    launched=true;trace("connect");label.text="Meta 연결 응답 대기"
    try{Wearables.startRegistration(this)}catch(e:Exception){launched=false;trace("connect_failed");throw e}
   }
  }.apply{isEnabled=false}
  button("3. 시험 설정 적용 · 현장 화면 열기"){
   val name=intent.getStringExtra("config_run")?.let{"trial77-"+java.util.UUID.fromString(it)+".json"} ?: "trial73-regfix.json"
   val c=JSONObject(File(noBackupFilesDir,name).readText());val f=c.getJSONObject("field")
   val trusted=assets.open("join-origins.txt").bufferedReader().use{it.readLines()}
   check(f.getString("origin") in trusted && f.getString("origin").startsWith("https://") && !FieldRuntime.running)
   val devices=getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter{it.type==AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type==AudioDeviceInfo.TYPE_BLE_HEADSET}
   val choice=OutputRoute76.choose(devices.map{OutputRoute76.Candidate(it.id,it.productName.toString(),when(it.type){AudioDeviceInfo.TYPE_BLUETOOTH_A2DP->OutputRoute76.Profile.A2DP;AudioDeviceInfo.TYPE_BLUETOOTH_SCO->OutputRoute76.Profile.SCO;else->OutputRoute76.Profile.BLE})},0);FieldRuntime.outputDeviceId=choice.id ?: 0
   Thread{runCatching{FieldStore(this).importConfig(f);AndroidDeliveryHub.changeEndpoint(this,f.getString("origin"));AndroidDeliveryHub.importCredential(this,c.getJSONObject("video").toString().toByteArray(),preservationConfirmed=true)}.onSuccess{runOnUiThread{startActivity(Intent(this,FieldActivity::class.java))}}.onFailure{runOnUiThread{label.text=it.message}}}.start()
  }
  update=button("안경용 DAT 앱 업데이트 열기"){
   trace("update_tap")
   if(Wearables.registrationState.value==RegistrationState.REGISTERED){
    label.text="안경용 업데이트 화면 열기 요청"
    Wearables.openDATGlassesAppUpdate(this).onFailure{error,_->trace("update_failed_$error");label.text="이번 요청 실패 · $error"}
     .onSuccess{trace("update_opened");label.text="Meta 업데이트 화면 열기 성공"}
   }
  }.apply{isEnabled=false}
  button("4. 앱 홈 열기"){startActivity(Intent(this,DeliveryActivity::class.java))}
  button("안내음 3경로 비교 · 사람 확인 필요"){startActivity(Intent(this,AudioTrial76Activity::class.java))}
  button("30초 연결 점검"){
   if(!GlassesGate.ready()){label.text=GlassesGate.recovery;return@button}
   if(probe!=null)return@button
   Wearables.createSession(com.meta.wearable.dat.core.selectors.AutoDeviceSelector()).onSuccess{session->
    probe=session
    scope.launch{session.state.collect{android.util.Log.i("Safety74Session","state=$it")}}
    scope.launch{session.errors.collect{android.util.Log.i("Safety74Session","error=$it")}}
    handler.postDelayed({if(probe===session)stopProbe()},30000)
    session.start()
   }.onFailure{error,_->label.text=error.toString()}
  }
  if(intent.hasExtra("quiesce_test")){
   val id=java.util.UUID.fromString(intent.getStringExtra("quiesce_test"))
   FieldRuntime.quiesceTelemetry()
   AudioInbox.stop();AudioTrace76.persist()
   val out=File(noBackupFilesDir,"quiesce77-$id.json");check(out.createNewFile())
   java.io.FileOutputStream(out).use{it.write(JSONObject().put("telemetry_stopped",!FieldRuntime.telemetryInputEnabled()).put("sender_running",FieldRuntime.running).put("audio",AudioTrace76.snapshot()).toString().toByteArray());it.fd.sync()}
  }
  if(intent.hasExtra("audio_report"))Thread{try{
   val id=java.util.UUID.fromString(intent.getStringExtra("audio_report"))
   val store=FieldStore(this);val rows=org.json.JSONArray()
   for(file in File(store.root,"output-v070").listFiles().orEmpty().filter{it.name.endsWith(".result.enc")}){
    try{rows.put(JSONObject().put("file",file.name).put("result",store.read(file)))}
    catch(_:Exception){rows.put(JSONObject().put("file",file.name).put("read_failed",true))}
   }
   val out=File(noBackupFilesDir,"audio-report77-$id.json");check(out.createNewFile())
   java.io.FileOutputStream(out).use{it.write(JSONObject().put("rows",rows).put("private_device_names",true).toString().toByteArray());it.fd.sync()}
  }finally{runOnUiThread{finish()}}}.start()
  if(intent.getBooleanExtra("report",false))Thread{try{
   val fs=FieldStore(this);val c=checkNotNull(fs.config());val out=File(noBackupFilesDir,"readback-"+java.util.UUID.fromString(intent.getStringExtra("run"))+".jsonl");check(out.createNewFile())
   out.bufferedWriter().use{w->for(f in fs.items(c)){val item=fs.read(f);val b=item.getJSONObject("body");val r=fs.receipt(f);val ok=r!=null&&fs.confirmed(c,f,b,item.getString("channel"));w.appendLine(JSONObject().put("kind",b.getString("kind")).put("request",b.getString("request_id")).put("wire",FieldStore.wire(b.toString())).put("ok",ok).put("id",r?.optString("packet_id")).put("digest",r?.optString("digest")).toString())}}
   File(out.path+".done").createNewFile()
  }finally{runOnUiThread{finish()}}}.start()
 }
}
