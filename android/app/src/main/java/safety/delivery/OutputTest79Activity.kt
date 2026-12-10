package safety.delivery

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import java.util.UUID

/** Explicit foreground action only: no capture, registration or volume changes. */
class OutputTest79Activity:Activity(){
    private val ui=Handler(Looper.getMainLooper())
    private var active=true
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)};FieldUi.scroll(this,content)
        val status=TextView(this).apply{FieldUi.text(this);text="안경 안내음 테스트\n소리 크기를 바꾸지 않습니다. 출력 기록은 실제 청취 확인이 아닙니다."};content.addView(status)
        val modes=Spinner(this).apply{adapter=ArrayAdapter(this@OutputTest79Activity,android.R.layout.simple_spinner_dropdown_item,listOf("미디어 경로","통신 경로 · 수집 중지 후","기존 알림 속성 비교"))};content.addView(modes)
        content.addView(Button(this).apply{text="안내음 출력 장치 선택";FieldUi.button(this);setOnClickListener{OutputSelection79.show(this@OutputTest79Activity,modes.selectedItemPosition)}})
        val test=Button(this).apply{text="안경 안내음 테스트";FieldUi.button(this,true)};content.addView(test)
        test.setOnClickListener{
            val mode=modes.selectedItemPosition
            if(mode==1&&(FieldRuntime.running||AudioInbox.hasRecentInput())){status.text="통신 경로 시험 전 세션과 수집을 종료하세요.";return@setOnClickListener}
            val devices=runCatching{OutputSelection79.devices(this,mode)}.getOrDefault(emptyList())
            val choice=OutputPolicy79.choose(devices,OutputSelection79.sdkConnected(),mode==1,OutputSelection79.selected(this,mode),OutputSelection79.explicitId(mode))
            if(choice.needsSelection){OutputSelection79.request(choice.reason);OutputSelection79.show(this,mode);status.text="안경 경로 미확인 · 장치 선택 후 다시 시험하세요.";return@setOnClickListener}
            val id="output79-test:"+UUID.randomUUID();test.isEnabled=false
            FieldOutput.enqueue(this,id,0,"학생 SOS, 1조 합성가",mode)
            val until=android.os.SystemClock.elapsedRealtime()+22000
            fun poll(){
                if(!active)return
                val result=runCatching{FieldOutput.state(this,id)}.getOrNull()
                if(result?.has("human_ack")==true){
                    status.text="출력 상태: "+result.optString("state")+"\n실제 출력 유형: "+result.optInt("actual_device_type",-1)+"\n이름 SHA-256: "+result.optString("actual_name_sha256","확인 불가")+"\n한국어 렌더 보고: "+result.optBoolean("tts_rendered")+"\n"+FieldOutput.status+"\n실제 들렸는지는 사람이 확인해야 합니다."
                    test.isEnabled=!result.optBoolean("restore_check_required")
                }else if(android.os.SystemClock.elapsedRealtime()>=until){status.text="출력 결과 확인 시간 초과 · 기록 확인 필요";test.isEnabled=true}
                else ui.postDelayed({poll()},150)
            }
            poll()
        }
        content.addView(Button(this).apply{text="닫기";FieldUi.button(this);setOnClickListener{finish()}})
    }
    override fun onDestroy(){active=false;ui.removeCallbacksAndMessages(null);FieldOutput.stop();super.onDestroy()}
}
