package safety.delivery
import android.Manifest
import android.app.*
import android.os.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.util.concurrent.Executors

class FieldActivity:Activity(){
    private lateinit var status:TextView
    private lateinit var notices:TextView
    private lateinit var audio:CheckBox
    private val handler=Handler(Looper.getMainLooper())
    private val io=Executors.newSingleThreadExecutor()
    private var active=false
    private fun renderNotices(){
        val current=FieldRuntime.notices
        notices.text=(0 until current.length()).joinToString("\n\n"){current.getJSONObject(it).optString("text")}
            .ifBlank{"수신된 알림이 없습니다. 웹에서 최신 상태를 확인하세요."}
        UiNoticeProbe77.bind(notices,current)
    }
    private val noticeRefresh=Runnable{if(active && !isFinishing && !isDestroyed)renderNotices()}
    private val noticeObserver:()->Unit={
        // Coalesce bursts. The runnable reads current state, never an old event/account payload.
        handler.removeCallbacks(noticeRefresh)
        handler.post(noticeRefresh)
        Unit
    }
    private val tick=object:Runnable{override fun run(){if(active && !isFinishing && !isDestroyed){status.text=listOf(FieldRuntime.status,FieldRuntime.profileLabel(),FieldRuntime.transportLabel(),FieldOutput.status,AudioInbox.notice,VideoDiagnostics82.label(this@FieldActivity)).filter{it.isNotBlank()}.joinToString(" · ");renderNotices();handler.postDelayed(this,1000)}}}
    override fun onCreate(state:Bundle?){super.onCreate(state);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)};FieldUi.scroll(this,layout)
        fun label(s:String)=TextView(this).apply{text=s;FieldUi.text(this,17f);setPadding(0,16,0,16);layout.addView(this)}
        fun button(s:String,primary:Boolean=false,action:()->Unit){layout.addView(Button(this).apply{FieldUi.button(this,primary);text=s;setOnClickListener{try{action()}catch(_:Exception){status.text="설정·권한을 확인하세요. 기존 자료는 보존됩니다."}}})}
        label("지금 확인해야 할 학생").textSize=25f
        label("마지막으로 받은 현장 알림");notices=label("")
        button("교사·학생 운영 화면 열기",true){startActivity(Intent(this,StudentPortalActivity::class.java))}
        button("전체 SOS·호출 이력 조회 · 50건씩"){NoticePages78.show(this)}
        button("교사 질의 도우미 · 조회 전용"){QueryHelper79.show(this)}
        label("교사 현장 수집").textSize=22f;status=label(FieldRuntime.status)
        label("위치를 5초 간격으로 요청합니다. 실제 측정 간격과 안경 연결 상태는 현장에서 확인하세요.")
        audio=CheckBox(this).apply{FieldUi.text(this);minHeight=(48*resources.displayMetrics.density).toInt();text="안경 음성도 서버로 전송 (DAT 권한 필요)"};layout.addView(audio)
        val forecast=label("수집 전 저장 공간 확인 중")
        io.execute{
            val text=runCatching{
                val cap=StorageCapacity.get(this)
                val previous=getSharedPreferences("field-capacity-forecast",MODE_PRIVATE)
                val recent=System.currentTimeMillis()-previous.getLong("sampled_at",0) in 0..86400000L
                val rate=if(recent)previous.getFloat("bytes_per_second",0f).toDouble() else 0.0
                val snap=if(FieldRuntime.running)cap.snapshot() else cap.refreshIfDue()
                val hints=PhoneProfile.sizes.joinToString(" · "){mib->
                    val label=PhoneProfile.label(mib)
                    if(!snap.complete)"$label 측정 대기"
                    else if(!PhoneProfile.canStart(mib,snap.freeBytes))"$label 공간 부족"
                    else if(snap.bytes>=PhoneProfile.limit(mib))"$label 한도 도달"
                    else{
                        val minutes=PhoneProfile.minutesLeft(PhoneProfile.limit(mib),snap.bytes,rate)
                        if(minutes==null)"$label 사용 가능" else "$label 약 ${minutes}분"
                    }
                }
                (if(rate>0)"최근 24시간 내 이 폰의 저장 증가율 기준 · " else "이 폰의 최근 측정값 없음 · ")+hints
            }.getOrDefault("저장 공간을 확인하지 못했습니다")
            runOnUiThread{if(!isFinishing && !isDestroyed)forecast.text=text}
        }
        button("행사 준비 · 단말 저장 프로필"){
            val c=FieldStore(this).config()?:error("missing")
            startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(c.getString("origin").trimEnd('/')+"/api/field/events/"+c.getString("event_id")+"/storage-profile/")))
        }
        button("행사별 오프라인 허용 시간 설정"){
            val c=FieldStore(this).config()?:error("missing")
            startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(c.getString("origin").trimEnd('/')+"/api/field/events/"+c.getString("event_id")+"/offline-settings/")))
        }
        button("보존 오프라인 자료 서버 대조"){io.execute{val n=runCatching{FieldRuntime.drainOffline(this)};runOnUiThread{AlertDialog.Builder(this).setMessage(n.fold({"대조 ${it}건"},{"미확인 · 원본 보존"})).setPositiveButton("확인",null).show()}}}
        button("교사 세션 설정 가져오기"){
            check(!FieldRuntime.running)
            val input=EditText(this).apply{inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_MULTI_LINE;hint="origin, event_id, session_id, channels JSON"}
            AlertDialog.Builder(this).setTitle("채널별 기기 자격 설정").setMessage("현장 상황판에서 만든 세션과 위치·음성 출처의 자격을 입력합니다. 비밀값은 AndroidKeyStore로 암호화합니다. 기존 세션·미확인 자료는 보존됩니다.").setView(input).setNegativeButton("취소",null).setPositiveButton("저장"){_,_->try{FieldStore(this).importConfig(JSONObject(input.text.toString()));input.text.clear();status.text="설정 보존 완료 · 수집 중지 상태"}catch(_:Exception){input.text.clear();status.text="설정 형식 오류 또는 다른 세션 필요"}}.show()
        }
        button("위치·알림 시작"){
            if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION),57);return@button}
            if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),58);return@button}
            startForegroundService(Intent(this,FieldService::class.java).putExtra("glasses_audio",audio.isChecked))
        }
        button("수집·전송 중지"){stopService(Intent(this,FieldService::class.java))}
        button("원인 해결 후 미확인 전송 차단 해제"){
            check(!FieldRuntime.running);AlertDialog.Builder(this).setTitle("같은 요청 재전송 준비").setMessage("인증·저장 공간·서버 상태를 먼저 확인하세요. 원문은 삭제하지 않습니다. 이후 시작을 눌러 전송합니다.").setNegativeButton("취소",null).setPositiveButton("확인"){_,_->io.execute{try{FieldRuntime.resumePending(this)}catch(_:Exception){} }}.show()
        }
        button("안내음 출력 장치 선택"){OutputSelection79.show(this)}
        button("영상 화질·프레임 설정"){VideoDiagnostics82.choose(this)}
        button("안경 안내음 테스트"){startActivity(Intent(this,OutputTest79Activity::class.java))}
        button("고정 알림음 출력 시험"){FieldOutput.repeat(this,FieldRuntime.outputDeviceId)}
        button("고정 알림음 대기열 재생·반복"){FieldOutput.repeat(this,FieldRuntime.outputDeviceId)}
        button("알림음 즉시 중지"){FieldOutput.stop()}
        button("알림음 출력 상태 확인"){status.text=FieldOutput.status}
        
        button("보존 음성 전송"){check(!FieldRuntime.running);io.execute{try{FieldRuntime.drainAudio(this,32)}catch(_:Exception){AudioInbox.notice="음성 복구·전송 확인 필요 · 원본 보존"}}}
        fun operate(title:String,cleanup:Boolean){
            check(!FieldRuntime.running)
            val input=EditText(this).apply{hint=if(cleanup)"요청 ID, 교사 승인 ID" else "요청 ID"}
            AlertDialog.Builder(this).setTitle(title).setMessage(if(cleanup)"종료된 행사의 지정된 폰 본문 한 건을 삭제합니다. 조각 영수증은 유지됩니다." else "원문을 서버와 다시 대조합니다. 기존 손상 증거는 보관합니다.")
                .setView(input).setNegativeButton("취소",null).setPositiveButton(if(cleanup)"정리 실행" else "대조 실행"){_,_->
                    val ids=input.text.toString().split(",").map{it.trim()}
                    io.execute{val result=runCatching{if(cleanup)FieldRuntime.cleanup(this,ids.singleOrNull()?:ids.first(),ids[1]) else {FieldRuntime.recoverReceipt(this,ids.single());"서버 수신 대조 완료"}}
                    runOnUiThread{AlertDialog.Builder(this).setMessage(result.getOrElse{"대조 또는 정리 미완료 · 감사 이력을 확인하세요"}).setPositiveButton("확인",null).show()}}
                }.show()
        }
        button("확인 필요 기록 재대조"){operate("기기 기록 재대조",false)}
        button("교사 정리 승인 발급 · 서버 격리 확인"){
            val c=FieldStore(this).config()?:error("missing")
            startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(c.getString("origin").trimEnd('/')+"/api/field/events/"+c.getString("event_id")+"/operator-review/")))
        }
        button("교사 승인 본문 정리"){operate("교사 승인 본문 정리",true)}
        button("모든 조각이 정리 승인된 음성 세그먼트 정리"){
            check(!FieldRuntime.running)
            AlertDialog.Builder(this).setMessage("모든 조각의 수동 정리가 끝난 세그먼트 원본을 삭제합니다.").setNegativeButton("취소",null).setPositiveButton("정리 실행"){_,_->
                io.execute{val result=runCatching{AudioInbox.cleanupSegments(this)};runOnUiThread{AlertDialog.Builder(this).setMessage(result.fold({"세그먼트 ${it}개 정리"},{"정리 미완료 · 감사 이력 확인"})).setPositiveButton("확인",null).show()}}
            }.show()
        }
        button("홈으로"){finish()}
        label("홈 이동은 위치 서비스를 유지합니다. 수집 종료는 위 중지 버튼 또는 알림의 중지를 사용하세요. 앱 재시작 후 센서는 자동 재시작하지 않습니다.")
        
    }
    override fun onResume(){super.onResume();active=true;FieldRuntime.addNoticeObserver(noticeObserver);handler.removeCallbacks(tick);handler.post(tick)}
    override fun onPause(){active=false;FieldRuntime.removeNoticeObserver(noticeObserver);handler.removeCallbacks(noticeRefresh);handler.removeCallbacks(tick);super.onPause()}
}
