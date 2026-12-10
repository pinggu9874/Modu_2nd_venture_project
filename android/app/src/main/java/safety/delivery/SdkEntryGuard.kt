package safety.delivery

import android.app.Activity
import android.content.Intent
import android.widget.Toast

/** Direct intents/process restoration must pass the same admission as the home button. */
object SdkEntryGuard {
    fun allow(activity:Activity):Boolean {
        if(AndroidDeliveryHub.canCollect())return true
        Toast.makeText(activity,"기록·행사 상태를 확인하고 새 수집을 허용한 뒤 연결 화면을 열어 주세요. 기존 기록은 보존됩니다.",Toast.LENGTH_LONG).show()
        activity.startActivity(Intent(activity,DeliveryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        activity.finish()
        return false
    }
}
