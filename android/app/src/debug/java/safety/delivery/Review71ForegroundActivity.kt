package safety.delivery

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Button

/** A visible foreground while synthetic review service permissions are checked. */
class Review71ForegroundActivity:Activity(){
    companion object{@Volatile var ready=false}
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(24,24,24,24)}
        layout.addView(TextView(this).apply{text="학생안전망 v071 합성 검토\n실물 안경·실제 녹음·정밀 위치 사용 없음";textSize=22f})
        layout.addView(Button(this).apply{text="시험 수집 즉시 중지";setOnClickListener{StudentShareService.requestStop(this@Review71ForegroundActivity,"user_stop")}})
        setContentView(layout)
    }
    override fun onWindowFocusChanged(focus:Boolean){super.onWindowFocusChanged(focus);ready=focus}
    override fun onPause(){ready=false;super.onPause()}
}

