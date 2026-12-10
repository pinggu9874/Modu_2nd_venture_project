package safety.delivery
import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

class FieldService:Service() {
    private lateinit var locations:FieldLocations
    private lateinit var manager:LocationManager
    private val sensorThread=HandlerThread("field-location-v057").apply{start()}
    private val handler=Handler(sensorThread.looper)
    @Volatile private var closed=false
    private fun closeIntent(){
        if(closed)return
        closed=true
        FieldRuntime.quiesceTelemetry()
        lifecycle.execute { FieldRuntime.stop() }
    }
    private var gps=false
    private var lastHealth=0L
    private val tick=object:Runnable{override fun run(){
        if(!FieldRuntime.running){stopSelf();return}
        FieldRuntime.observeCapacity(this@FieldService)
        val permitted=FieldRuntime.telemetryInputEnabled() && (FieldRuntime.allowed() || FieldRuntime.offline("location")) &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED
        if(permitted!=gps){
            try {
                if(permitted) gps=locations.start()
                else {locations.stop();gps=false}
            } catch(_:SecurityException) {
                gps=false
                FieldRuntime.status="위치 권한 변경 · 마지막 측정 시각 확인 필요"
            }
        }
        val now=SystemClock.elapsedRealtime()
        if(FieldRuntime.telemetryInputEnabled() && (FieldRuntime.allowed() || FieldRuntime.offline("status")) && now-lastHealth>=10000){
        lastHealth=now
        val battery=registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED));val level=battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,0)?:0;val scale=battery?.getIntExtra(BatteryManager.EXTRA_SCALE,100)?:100
        fun permission(name:String)=if(checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED)"granted" else "denied"
        val connectivity=getSystemService(ConnectivityManager::class.java)
        val capabilities=connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val network=when{
            capabilities==null->"offline"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->"wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->"cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)->"ethernet"
            else->"other"
        }
        val storage=StorageCapacity.get(this@FieldService).snapshot()
        val details=JSONObject().put("storage_bytes",storage.bytes).put("free_bytes",storage.freeBytes)
            .put("network",network).put("capture",if(FieldRuntime.allowed())"allowed" else "offline_allowed")
            .put("location_permission",permission(Manifest.permission.ACCESS_FINE_LOCATION))
            .put("microphone_permission",permission(Manifest.permission.RECORD_AUDIO))
            .put("notification_permission",if(Build.VERSION.SDK_INT>=33)permission(Manifest.permission.POST_NOTIFICATIONS) else "granted")
        if(battery?.hasExtra(BatteryManager.EXTRA_TEMPERATURE)==true){
            val value=battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)
            if(value in -400..1250)details.put("phone_temperature_deci_c",value)
        }
        val glass=StreamReadiness77.cached()
        if(glass.optString("link")=="CONNECTED"){
            val level=glass.optInt("battery_percent",-1)
            if(level in 1..100)details.put("glasses_battery_percent",level)
        }
        VideoDiagnostics82.snapshot()?.let{details.put("video_received",it)}
        FieldRuntime.health(if(scale>0)level*100/scale else 0,permission(Manifest.permission.ACCESS_FINE_LOCATION),if(capabilities!=null)"connected" else "disconnected",details)
        }
        handler.postDelayed(this,250)
    }}
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent==null){stopSelf();return START_NOT_STICKY}
        if(intent.action=="stop"){closeIntent();stopSelf();return START_NOT_STICKY}
        try{
            val nm=getSystemService(NotificationManager::class.java);nm.createNotificationChannel(NotificationChannel("field-capture","현장 위치 수집",NotificationManager.IMPORTANCE_LOW))
            val stop=PendingIntent.getService(this,21,Intent(this,FieldService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val note=Notification.Builder(this,"field-capture").setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("학생안전망 위치 수집").setContentText("교사 위치·서버 알림 · 눌러 중지").setOngoing(true).addAction(Notification.Action.Builder(null,"수집 중지",stop).build()).build()
            startForeground(5701,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            check(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED){"location_permission_required"}
            manager=getSystemService(LocationManager::class.java)
            if(!::locations.isInitialized)locations=FieldLocations(manager,sensorThread.looper)
            val includeAudio=intent.getBooleanExtra("glasses_audio",false)
            lifecycle.execute {
                if(!closed)try{
                    if(!FieldRuntime.running)FieldRuntime.start(this,includeAudio){!closed}
                    if(!closed){lastHealth=0;handler.removeCallbacks(tick);handler.post(tick)}
                }catch(_:Exception){
                    FieldRuntime.status="현장 수집 시작 실패 · 보존 자료 유지"
                    stopSelfResult(startId)
                }
            }
        }catch(_:Exception){closeIntent();FieldRuntime.status="위치 권한·서비스 시작 확인 필요";stopSelf()}
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        handler.removeCallbacksAndMessages(null)
        closeIntent()
        handler.post { if(::locations.isInitialized)runCatching{locations.stop()};sensorThread.quitSafely() }
        super.onDestroy()
    }
    companion object {
        private val lifecycle=java.util.concurrent.Executors.newSingleThreadExecutor()
        fun notifyStorage(ctx:Context,mib:Int){
            val nm=ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("field-storage","현장 저장 공간",NotificationManager.IMPORTANCE_HIGH))
            val open=PendingIntent.getActivity(ctx,68,Intent(ctx,FieldActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(5768,Notification.Builder(ctx,"field-storage").setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("저장 프로필 80% 도달").setContentText(PhoneProfile.label(mib)+" · 남은 수집 시간을 확인하세요")
                .setContentIntent(open).setAutoCancel(true).build())
        }
        fun notifyAlert(ctx:Context,priority:Int){
            val nm=ctx.getSystemService(NotificationManager::class.java);nm.createNotificationChannel(NotificationChannel("field-visual-v074","현장 화면 알림",NotificationManager.IMPORTANCE_DEFAULT).apply{setSound(null,null);enableVibration(false)})
            val open=PendingIntent.getActivity(ctx,22,Intent(ctx,FieldActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(5702,Notification.Builder(ctx,"field-visual-v074").setSmallIcon(android.R.drawable.ic_dialog_alert).setContentTitle(if(priority==3)"학생안전망 긴급 확인" else "학생안전망 새 알림").setContentText("현장 화면에서 내용을 확인하세요").setContentIntent(open).setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build())
        }
    }
}
