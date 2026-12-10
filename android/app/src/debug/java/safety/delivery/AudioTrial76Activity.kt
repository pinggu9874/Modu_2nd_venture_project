package safety.delivery

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import java.util.UUID

/** Manual comparison only; never starts a microphone, camera, registration or automatic retry. */
class AudioTrial76Activity:Activity(){
    private val handler=Handler(Looper.getMainLooper())
    override fun onCreate(saved:Bundle?){
        super.onCreate(saved)
        check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)}
        val scroll=ScrollView(this).apply{addView(body)};FieldUi.present(this,scroll)
        val info=TextView(this).apply{text="안내음 비교 · 각 버튼 1회\n소리 크기는 바꾸지 않습니다. SCO는 영상·마이크에 영향을 줄 수 있으므로 먼저 세션을 종료하고 비교하세요.\nDAT 전용 스피커 API는 확인되지 않아 시험 항목으로 만들지 않았습니다.";FieldUi.text(this)};body.addView(info)
        val result=TextView(this).apply{FieldUi.text(this)};body.addView(result)
        val buttons=mutableListOf<Button>()
        for((mode,label) in listOf(0 to "1. 미디어 경로",1 to "2. 통신(SCO/BLE) 경로",2 to "3. v073 알림 속성 경로")){
            val b=Button(this).apply{text=label};buttons.add(b);body.addView(b)
            b.setOnClickListener{
                if(mode==1 && (FieldRuntime.running || AudioInbox.hasRecentInput())){
                    result.text="수집 또는 최근 안경 음성이 감지됐습니다. 세션과 수집을 종료한 뒤 통신 경로를 비교하세요."
                    return@setOnClickListener
                }
                buttons.forEach{it.isEnabled=false}
                val id="audio76-manual:"+UUID.randomUUID()
                result.text="재생 준비 중 · 실제 청취는 사람 확인 필요"
                FieldOutput.enqueue(this,id,FieldRuntime.outputDeviceId,"학생 SOS, 1조 합성가",mode)
                val until=android.os.SystemClock.elapsedRealtime()+22000
                fun poll(){
                    val state=FieldOutput.state(this,id)
                    if(!state.has("human_ack") && android.os.SystemClock.elapsedRealtime()>=until){
                        result.text="출력 결과 확인 시간 초과 · 추가 시험을 멈추고 기록을 확인하세요."
                        return
                    }
                    if(state.has("human_ack")){
                        result.text="${label}: ${state.optString("state")}\n한국어 출력 보고: ${state.optBoolean("tts_rendered")}\n실제 들림 여부는 점검 스크립트에 별도로 기록하세요."
                        if(state.optBoolean("restore_check_required"))result.append("\n오디오 경로 원복 확인 필요 · 다음 시험을 멈추세요.")
                        else buttons.filter{it.tag!="used"}.forEach{it.isEnabled=true}
                    }else handler.postDelayed({poll()},150)
                }
                b.tag="used";poll()
            }
        }
        body.addView(Button(this).apply{text="닫기";setOnClickListener{finish()}})
    }
    override fun onDestroy(){handler.removeCallbacksAndMessages(null);FieldOutput.stop();super.onDestroy()}
}
