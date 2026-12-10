package safety.delivery

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Finish the SDK Activity so its ViewModel releases capture/session resources.
 * Home navigation never clears records, unregisters glasses, or resumes sending. */
@Composable
fun ReadyHomeButton(activity: Activity?) {
    var leaving by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=4.dp),horizontalArrangement=Arrangement.Start) {
        OutlinedButton(
            enabled=activity!=null && !leaving,
            onClick={
                if(activity!=null && !leaving){
                    leaving=true
                    activity.startActivity(Intent(activity,DeliveryActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    activity.finish()
                }
            },
            modifier=Modifier.testTag("safety-ready-home"),
            colors=ButtonDefaults.outlinedButtonColors(contentColor=Color.White,containerColor=Color(0xCC162536)),
            border=BorderStroke(1.dp,Color(0xFF9EB4CE)),
        ) {
            Icon(Icons.Default.Home,contentDescription=null)
            Spacer(Modifier.width(8.dp))
            Text(if(leaving) "돌아가는 중…" else "홈으로")
        }
    }
}
