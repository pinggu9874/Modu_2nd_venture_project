package safety.delivery

import android.app.Activity
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

class VideoContinuation {
    var enabled by mutableStateOf(false)
    private var requested=false
    private var observed=false
    private var generation=-1L
    private var attempts=0
    fun description()="enabled=$enabled requested=$requested seen=$observed attempts=$attempts"
    private var nextTry=0L
    fun userPreview(){requested=true;observed=false;attempts=0;nextTry=0;generation=FieldRuntime.captureGeneration.get()}
    fun stop(){requested=false;observed=false;attempts=0;nextTry=0}
    fun shouldRetry(now:Long,live:Boolean,ready:Boolean,currentGeneration:Long):Boolean{
        if(currentGeneration!=generation){stop();return false}
        if(!requested)return false
        if(live){observed=true;attempts=0;nextTry=now+2200;return false}
        if(!enabled || !observed || !ready || attempts>=6 || now<nextTry)return false
        attempts++;nextTry=now+5000;return true
    }
}

@Composable
fun VideoStatusPanel(activity:Activity?,intent:VideoContinuation,streaming:Boolean,hasSession:Boolean,active:Boolean,
                    busy:Boolean,hasStream:Boolean,device:Boolean,permissionDialog:Boolean,start:()->Unit,preview:()->Unit,stopPreview:()->Unit,
                    policyStop:()->Unit=stopPreview,pollHold:(Boolean)->Boolean={false}){
    val tick by rememberUpdatedState {
        val owner=AndroidDeliveryHub.current()
        val action=when{
            !device || busy || permissionDialog || owner?.videoArmed()!=true -> null
            !hasSession -> start
            active && !hasStream -> preview
            else -> null
        }
        Triple(streaming,action,owner?.videoLive()?:"폰 저장 대기\n서버 수신 대기")
    }
    var label by remember { mutableStateOf("") }
    var offlineLabel by remember { mutableStateOf("") }
    var transmission by remember { mutableStateOf("영상 전송: 꺼짐") }
    var admissionHint by remember { mutableStateOf("") }
    var admissionAction by remember { mutableStateOf("상태 다시 확인") }
    val stopCurrent by rememberUpdatedState(stopPreview)
    val stopForPolicy by rememberUpdatedState(policyStop)
    val pollPolicy by rememberUpdatedState(pollHold)
    LaunchedEffect(activity,intent){
        val cm=activity?.getSystemService(ConnectivityManager::class.java)
        var stopIssued=false
        while(true){
            val (isLive,restart,delivery)=tick()
            val owner=AndroidDeliveryHub.current()
            transmission="영상 전송: "+when{owner?.videoArmed()!=true->"꺼짐";owner.videoRecentlySaved()->"진행";else->"준비"}
            admissionHint=if(owner?.canCollect()==true)"" else AndroidDeliveryHub.collectionMessage()
            admissionAction=owner?.collectionAction79()?:"기기 설정 확인"
            offlineLabel=listOf(FieldRuntime.transportLabel(),FieldRuntime.profileLabel()).filter{it.isNotBlank()}.joinToString(" · ")
            val channelClosed=!FieldRuntime.allowed() && !FieldRuntime.offline("audio") && !FieldRuntime.offline("video")
            if(isLive && channelClosed && !stopIssued){
                stopIssued=true
                StopTrace81.note("app_preview_stop_policy",FieldRuntime.traceGate81())
                stopForPolicy()
            }
            if(!isLive || !channelClosed)stopIssued=false
            val now=SystemClock.elapsedRealtime()
            val current=cm?.activeNetwork
            val ready=current!=null && !channelClosed && FieldRuntime.allowed() && restart!=null && activity?.hasWindowFocus()==true
            if(!pollPolicy(activity?.hasWindowFocus()==true) && intent.shouldRetry(now,isLive,ready,FieldRuntime.captureGeneration.get()))restart?.invoke()
            label="프리뷰 "+StreamPerformanceProbe.renderStatus()+"\n"+delivery
            delay(500)
        }
    }
    Column(Modifier.fillMaxWidth().background(Color(0xCC14212C)).padding(horizontal=12.dp,vertical=3.dp)){
        if(FieldRuntime.running){
            Text(offlineLabel,color=Color.White)
            Button(onClick={StopTrace81.note("operator_stop_all");intent.stop();FieldRuntime.stop();stopCurrent();activity?.stopService(android.content.Intent(activity,FieldService::class.java));AndroidDeliveryHub.mediaEnd()}){Text("모든 채널 즉시 중지")}
        }
        Text(label,color=Color.White,style=MaterialTheme.typography.bodySmall)
        Text(transmission,color=Color.White)
        activity?.let{Text(VideoDiagnostics82.label(it),color=Color.White)}
        if(admissionHint.isNotBlank()){
            Text(admissionHint,color=Color.White)
            Button(onClick={
                val owner=AndroidDeliveryHub.current()
                if(owner==null||owner.collectionCode79() in setOf("closed","inactive","field"))activity?.startActivity(android.content.Intent(activity,FieldActivity::class.java))
                else owner.retryControl79()
            }){Text(admissionAction)}
        }
        Text("아래 시작 버튼을 누르면 현재 행사로 영상을 저장·전송합니다.",color=Color.White,style=MaterialTheme.typography.bodySmall)
        Button(onClick={
            val result=runCatching{val owner=checkNotNull(AndroidDeliveryHub.current());check(owner.canCollect());owner.startMedia()}
            if(result.isFailure)admissionHint=AndroidDeliveryHub.collectionMessage()
        },enabled=activity!=null && AndroidDeliveryHub.current()?.canCollect()==true && AndroidDeliveryHub.current()?.videoArmed()!=true){Text("영상 저장·전송 시작")}
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Checkbox(intent.enabled,{intent.enabled=it;if(!it)intent.stop()})
            Text("망 전환·재착용 후 이 화면에서 재연결",color=Color.White,style=MaterialTheme.typography.bodySmall)
        }
    }
}
