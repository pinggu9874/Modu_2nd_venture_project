package safety.delivery

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic probe regression only, not exported and not available on physical hardware. */
class ProbeGeneration77Activity:Activity(){
    private var armed=false
    private lateinit var probeText:TextView
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)
        probeText=TextView(this).apply{text="합성 화면 관측 시험";textSize=22f};setContentView(probeText)
    }
    override fun onWindowFocusChanged(hasFocus:Boolean){
        super.onWindowFocusChanged(hasFocus)
        if(!hasFocus||armed)return
        armed=true
        Handler(Looper.getMainLooper()).postDelayed({
            if(isFinishing||isDestroyed)return@postDelayed
            val view=probeText
            fun bind(id:String,text:String){view.text=text;UiNoticeProbe77.bind(view,JSONArray().put(JSONObject().put("id",id)))}
            // Both bindings occur on the same UI turn before a draw: old text was never shown.
            bind(checkNotNull(intent.getStringExtra("old_id")),"표시되지 않아야 하는 이전 합성 알림")
            bind(checkNotNull(intent.getStringExtra("new_id")),"현재 합성 알림")
        },300)
    }
}
