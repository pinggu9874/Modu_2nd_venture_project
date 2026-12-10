package safety.delivery

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** UI only: collection admission, credential and preservation policies remain in the runtime. */
class DeliveryActivity:Activity() {
    private val io=Executors.newSingleThreadExecutor()
    private val busy=AtomicBoolean(false)
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var status:TextView
    private lateinit var connection:TextView
    private lateinit var retryConnection79:Button
    private lateinit var content:LinearLayout
    private lateinit var scroll:ScrollView
    private lateinit var navigation:LinearLayout
    private var prioritySummary:TextView?=null
    private var selected="홈"
    private var latest:DeliveryView?=null
    private var liveStatus=true
    private var detail="기록 상태를 확인하고 있습니다."
    private val ink=FieldUi.ink
    private val muted=Color.rgb(78,94,109)
    private val blue=FieldUi.action
    private val pageBackground=FieldUi.canvas
    private val ticker=object:Runnable { override fun run(){
        if(!isFinishing && !isDestroyed){updateConnection();handler.postDelayed(this,1000)}
    }}
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun shape(color:Int,radius:Int=20)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun label(text:String,size:Float=15f,bold:Boolean=false,color:Int=ink)=TextView(this).apply{
        this.text=text;textSize=size;setTextColor(color);setLineSpacing(dp(3).toFloat(),1f)
        if(bold)setTypeface(typeface,Typeface.BOLD)
    }
    private fun gap(parent:LinearLayout,n:Int=12){parent.addView(View(this),LinearLayout.LayoutParams(1,dp(n)))}
    private fun card(title:String,description:String?=null):LinearLayout {
        val box=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=shape(Color.WHITE);setPadding(dp(20),dp(20),dp(20),dp(20))}
        content.addView(box,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(16)})
        box.addView(label(title,20f,true))
        if(description!=null){gap(box,8);box.addView(label(description,14f,color=muted))}
        return box
    }
    private fun action(parent:LinearLayout,title:String,primary:Boolean=false,run:()->Unit){
        gap(parent,10)
        parent.addView(Button(this).apply{
            text=title;textSize=16f;isAllCaps=false;minHeight=dp(52);setPadding(dp(16),dp(10),dp(16),dp(10))
            setTextColor(if(primary)Color.WHITE else blue)
            backgroundTintList=ColorStateList.valueOf(if(primary)blue else Color.rgb(233,239,253))
            background=shape(if(primary)blue else Color.rgb(233,239,253),14)
            setOnClickListener{if(!busy.get())run() else Toast.makeText(this@DeliveryActivity,"확인이 끝나면 다시 눌러 주세요.",Toast.LENGTH_SHORT).show()}
        },LinearLayout.LayoutParams(-1,-2))
    }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState);AudioInbox.recover(applicationContext);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.statusBarColor=pageBackground;window.navigationBarColor=Color.WHITE
        selected=savedInstanceState?.getString("tab")?.takeIf{it in listOf("홈","기록","관리")} ?: "홈"
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(pageBackground);fitsSystemWindows=true}
        val header=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(22),dp(18),dp(22),dp(12))}
        header.addView(label("학생안전망",25f,true));gap(header,4)
        header.addView(Button(this).apply{text="앱 정보 · "+BuildInfo77.VERSION;setOnClickListener{android.app.AlertDialog.Builder(this@DeliveryActivity).setTitle("시험 앱 정보").setMessage(BuildInfo77.VERSION+"\n소스 SHA-256\n"+BuildInfo77.SOURCE_SHA256).setPositiveButton("닫기",null).show()}})
        if(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish")){
            header.addView(Button(this).apply{text="가상 재생 순서 비교";setOnClickListener{startActivity(Intent(this@DeliveryActivity,Class.forName("safety.delivery.SpeechOrder77Activity")))}})
        }
        connection=label("서버 상태 확인 중",14f,true,blue);header.addView(connection)
        retryConnection79=Button(this).apply{FieldUi.button(this);text="상태 다시 확인";setOnClickListener{
            val runtime=AndroidDeliveryHub.current()
            if(runtime==null||runtime.collectionCode79() in setOf("closed","inactive")){selected="관리";render()}
            else if(runtime.collectionCode79()=="field")startActivity(Intent(this@DeliveryActivity,FieldActivity::class.java))
            else runtime.retryControl79()
        }};header.addView(retryConnection79)
        status=label("기기 연결을 확인하고 있습니다.",13f,color=muted).apply{accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE}
        gap(header,6);header.addView(status);root.addView(header)
        scroll=ScrollView(this).apply{isFillViewport=true}
        content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(8),dp(16),dp(16))}
        scroll.addView(content);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        navigation=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;setPadding(dp(12),dp(6),dp(12),dp(8));setBackgroundColor(Color.WHITE)}
        root.addView(navigation);setContentView(root);render()
    }
    override fun onStart(){
        super.onStart()
        work {
            if(AndroidDeliveryHub.restore(this)) AndroidDeliveryHub.current()?.let { runtime ->
                if(runtime.resumeSavedVideoOnOpen()) SavedVideoTransfer.start(applicationContext,runtime)
            }
        }
    }
    override fun onResume(){super.onResume();handler.removeCallbacks(ticker);handler.post(ticker)}
    override fun onPause(){handler.removeCallbacks(ticker);super.onPause()}
    override fun onSaveInstanceState(out:Bundle){out.putString("tab",selected);super.onSaveInstanceState(out)}
    private fun updateConnection(){
        prioritySummary?.let { label ->
            val items=FieldRuntime.notices
            val lines=(0 until items.length()).mapNotNull { items.optJSONObject(it) }
                .sortedByDescending { it.optInt("priority") }
                .take(3).map { row -> (if(row.optInt("priority")==3) "! 긴급 · " else "• ") + row.optString("text") }
            val message=if(FieldRuntime.running && lines.isNotEmpty()) "마지막 수신 알림\n"+lines.joinToString("\n")
                else "담당 행사에서 미응답과 SOS를 확인하세요."
            if(label.text.toString()!=message)label.text=message
        }
        val runtime=AndroidDeliveryHub.current()
        connection.text=when{runtime==null->"기기 설정 필요";!runtime.canCollect()->runtime.collectionMessage();else->"서버 확인됨 · 안경 연결 준비 가능"}
        retryConnection79.text=runtime?.collectionAction79()?:"기기 설정 확인"
        retryConnection79.visibility=if(runtime?.canCollect()==true)View.GONE else View.VISIBLE
        connection.setTextColor(if(runtime?.canContact()==true)blue else Color.rgb(133,77,14))
        if(liveStatus && !busy.get())status.text=when{
            runtime==null->"관리 탭에서 기기 설정을 가져와 주세요."
            !runtime.canContact()->runtime.collectionMessage()
            !runtime.canCollect()->"기록 탭에서 저장 상태를 확인하고 새 수집을 허용해 주세요."
            else->"연결 준비가 됐어요. 안경 연결 화면을 열어 주세요."
        }
    }
    private fun render(){
        prioritySummary=null;content.removeAllViews();navigation.removeAllViews()
        for(tab in listOf("홈","기록","관리"))navigation.addView(Button(this).apply{
            text=tab;isAllCaps=false;textSize=15f;minHeight=dp(48);setTextColor(if(tab==selected)blue else muted)
            background=shape(if(tab==selected)Color.rgb(233,239,253) else Color.WHITE,16)
            contentDescription=tab+if(tab==selected)" 탭, 선택됨" else " 탭"
            setOnClickListener{selected=tab;render();scroll.scrollTo(0,0)}
        },LinearLayout.LayoutParams(0,-2,1f))
        when(selected){
            "홈"->{
                val priority=card("지금 확인해야 할 학생")
                prioritySummary=label("담당 행사에서 미응답과 SOS를 확인하세요.",16f).also { priority.addView(it) }
                action(priority,"현장 상황판 · 학생 SOS",true){startActivity(Intent(this,StudentPortalActivity::class.java))}
                val c=card("안경과 함께 시작하기","Meta AI에 연결된 안경을 이 앱과 연결해 주세요. 실제 안경 연결 상태는 다음 화면에서 확인합니다.")
                action(c,"안경 연결 화면 열기",true){openGlasses()}
                action(c,"서버 연결 다시 확인") {work{
                    val r=AndroidDeliveryHub.current() ?: error("missing")
                    val until=android.os.SystemClock.elapsedRealtime()+6500
                    while(!r.canContact() && android.os.SystemClock.elapsedRealtime()<until)Thread.sleep(100)
                    check(r.canContact());r.refreshStorage()
                }}
                val s=card("기록 전송",if(latest?.running==true)"현재 전송 중입니다." else "현재 전송은 일시정지 상태입니다.")
                action(s,"전송 시작 · 재개"){work{AndroidDeliveryHub.current()?.startSending() ?: error("missing")}}
                action(s,"전송 일시정지"){work{AndroidDeliveryHub.current()?.pause()}}
                action(s,"교사 위치·음성·알림 화면"){startActivity(Intent(this,FieldActivity::class.java))}
                val m=card("실제 영상 전송",AndroidDeliveryHub.current()?.mediaStatus() ?: "서버 연결 후 사용 가능")
                action(m,"HIGH 영상 전송 준비"){work{AndroidDeliveryHub.current()?.startMedia() ?: error("missing")}}
                action(m,"서버 영상 한도 확인"){work{AndroidDeliveryHub.current()?.refreshMediaCapacity() ?: error("missing")}}
                action(m,"영상 전송 일시정지"){work{AndroidDeliveryHub.current()?.pauseMedia()}}
                action(m,"미확인 영상만 재전송"){
                    AlertDialog.Builder(this).setTitle("재전송 원인 확인")
                        .setMessage("먼저 영상 전송을 일시정지하고 네트워크·기기 자격·서버 저장 한도를 확인해 주세요. 보존된 같은 영상만 재전송하며 새 촬영은 시작하지 않습니다. 서버가 정확히 확인한 조각만 수신 완료로 기록합니다.")
                        .setNegativeButton("취소",null).setPositiveButton("확인 후 재전송"){_,_->work{AndroidDeliveryHub.current()?.resumePendingMedia(true) ?: error("missing")}}.show()
                }
                action(m,"영상 전송 상태 보기"){AlertDialog.Builder(this).setTitle("실제 영상 전송").setMessage(AndroidDeliveryHub.current()?.mediaStatus()).setPositiveButton("닫기",null).show()}
                content.addView(label("수신 확인은 학생 안전 확인과 다릅니다.\n미확인 기록은 보존됩니다.",13f,color=muted))
            }
            "기록"->{
                val v=latest
                val summary=if(v==null)"기록 상태를 아직 확인하지 못했습니다." else "대기 ${v.pending}건  ·  확인 필요 ${v.blocked}건\n수신 확인 ${v.delivered}건"
                val c=card("보존 중인 기록",summary)
                action(c,"기록 상태 새로고침",true){work{AndroidDeliveryHub.current()?.refreshStorage()}}
                action(c,"교사 로그인 · 수신 대조"){chooseReconciliation()}
                action(c,"지난 행사 기록 보기"){startActivity(Intent(this,StoredHistoryActivity::class.java))}
                val s=card("저장 공간",v?.let{if(it.storage.complete)"앱 내부 ${"%.2f".format(it.storage.bytes.toDouble()/StorageCapacity.MIB)} MiB · 현재 프로필 ${StorageCapacity.get(this).profileMiB} MiB · 80% 경고" else "저장 공간을 확인하지 못했습니다."} ?: "확인 대기")
                action(s,"저장 공간 확인 · 새 수집 허용"){work{AndroidDeliveryHub.current()?.resumeCollection() ?: error("missing")}}
                action(s,"수신 확인된 오래된 본문 정리"){
                    AlertDialog.Builder(this).setTitle("수신 확인된 본문 정리").setMessage("수신이 확인되고 24시간이 지난 본문만 기존 정책에 따라 정리합니다. 미확인 기록은 보존합니다.")
                        .setPositiveButton("정리 실행"){_,_->work{AndroidDeliveryHub.current()?.maintenance() ?: error("missing")}}.setNegativeButton("취소",null).show()
                }
            }
            "관리"->{
                val c=card("기기 설정","설정을 바꾸기 전에 안경 화면을 닫아 주세요. 기존 행사 기록은 그대로 보존합니다.")
                action(c,"기기 설정 파일 가져오기") {startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{type="application/json";addCategory(Intent.CATEGORY_OPENABLE)},10)}
                action(c,"서버 주소 설정") {
                    val input=EditText(this).apply{setText(EndpointSettings.load(this@DeliveryActivity).base);inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI}
                    AlertDialog.Builder(this).setTitle("검증된 중앙서버 HTTPS 주소").setMessage("서버 주소를 변경하면 전송을 일시정지합니다. 기존 기록은 원래 행사에 보존됩니다. 외부 서버에는 HTTPS만 허용됩니다.").setView(input)
                        .setPositiveButton("저장 · 연결 확인"){_,_->val value=input.text.toString();work{AndroidDeliveryHub.changeEndpoint(this,value)}}.setNegativeButton("취소",null).show()
                }
                val r=card("문제 해결","복구가 필요한 경우에만 실행해 주세요.")
                action(r,"중단된 행사 전환 복구"){work{check(AndroidDeliveryHub.recoverTransition(this))}}
                action(r,"운영자 복구 화면"){startActivity(Intent(this,OperatorRecoveryActivity::class.java))}
                action(r,"원인 해결 후 차단 기록 재시도"){work{AndroidDeliveryHub.current()?.retryBlocked(true) ?: error("missing")}}
                action(r,"상세 상태 보기"){AlertDialog.Builder(this).setTitle("기기 · 기록 상세").setMessage(detail).setPositiveButton("닫기",null).show()}
                action(r,"이 기기 연결 해제"){
                    AlertDialog.Builder(this).setTitle("기기 연결을 해제할까요?").setMessage("연결 자격을 해제하고 수집·전송을 중단합니다. 기존 기록과 미확인 기록은 보존합니다.")
                        .setPositiveButton("연결 해제"){_,_->work{FieldRuntime.stop();stopService(Intent(this,FieldService::class.java));FieldStore(this).deactivate();AndroidDeliveryHub.logout(this)}}.setNegativeButton("취소",null).show()
                }
                content.addView(label("실기기 검증용 UI47 · 로컬 시험 연결",12f,color=muted))
            }
        }
        updateConnection()
    }
    private fun openGlasses(){
        if(!AndroidDeliveryHub.canCollect()){
            val message=AndroidDeliveryHub.collectionMessage()
            status.text="안경 화면을 열 수 없습니다. 연결·수집 상태를 확인해 주세요."
            AlertDialog.Builder(this).setTitle("연결 준비가 필요해요").setMessage(message+"\n\nUSB 연결을 확인한 뒤 ‘서버 연결 다시 확인’을 눌러 주세요. 수집이 일시정지라면 기록 탭에서 ‘새 수집 허용’을 선택하세요.").setPositiveButton("확인",null).show()
            return
        }
        try{startActivity(Intent().setClassName(this,"com.meta.wearable.dat.externalsampleapps.cameraaccess.MainActivity"))}
        catch(_:Exception){status.text="안경 화면을 열지 못했습니다. 기존 기록은 보존됩니다.";AlertDialog.Builder(this).setTitle("화면을 열지 못했어요").setMessage(status.text).setPositiveButton("확인",null).show()}
    }
    private fun work(action:()->Unit){
        if(!busy.compareAndSet(false,true))return
        liveStatus=false
        status.text="확인하고 있습니다…"
        io.execute {
            var v:DeliveryView?=null;var details="";var failed=false
            val message=try{
                action();val runtime=AndroidDeliveryHub.current();v=runtime?.view()
                details=if(runtime==null)"연결된 기기가 없습니다." else "행사 ${runtime.binding.eventId}\n출처 ${runtime.binding.sourceId}\n"+runtime.collectionMessage()+"\n"+
                    "본문 정리 ${v!!.compacted}건 · 본문 ${v!!.liveBodyBytes}바이트 · 과거 시각 미확인 ${v!!.legacy}건\n"+
                    "교사 대조 이력 ${runtime.reconciliationSummary().getLong("audits")}건 · 미완료 ${runtime.reconciliationSummary().getBoolean("pending")}"
                if(runtime==null)"기기 설정을 가져오면 연결을 준비할 수 있어요."
                else if(!runtime.canContact())"서버 상태를 확인하지 못했습니다. 기존 기록은 보존됩니다."
                else if(!runtime.canCollect())"수집이 일시정지 중입니다. 기록 탭에서 새 수집을 허용해 주세요."
                else "연결 준비가 됐어요. 안경 연결 화면을 열어 주세요."
            }catch(_:Exception){failed=true;"요청을 완료하지 못했습니다. 연결·행사·저장 상태를 확인해 주세요. 기존 기록은 보존됩니다."}
            runOnUiThread{
                busy.set(false)
                if(!isFinishing && !isDestroyed){
                    latest=v;detail=details.ifEmpty{message};status.text=message;liveStatus=!failed;render()
                    if(failed)Toast.makeText(this,message,Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun chooseReconciliation(){
        liveStatus=false
        status.text="미확인 큐 기록을 조회하고 있습니다…"
        io.execute {
            val runtime=AndroidDeliveryHub.current()
            val result=PendingRecordRead.read(runtime!=null,{runtime!=null && AndroidDeliveryHub.isCurrent(runtime)}){runtime!!.rowsForChecks()}
            runOnUiThread{
                if(isFinishing || isDestroyed)return@runOnUiThread
                if(result.state!=PendingReadState.READY){status.text=result.message;return@runOnUiThread}
                if(runtime==null || !AndroidDeliveryHub.isCurrent(runtime)){status.text=PendingRecordRead(PendingReadState.CHANGED).message;return@runOnUiThread}
                val rows=result.rows
                status.text=result.message
                if(rows.isEmpty())return@runOnUiThread
                android.app.AlertDialog.Builder(this).setTitle("대조할 미확인 기록 1건 선택")
                    .setItems(rows.map{"${it.requestId} · ${it.state}"}.toTypedArray()){_,i->teacherLogin(runtime,rows[i].requestId)}.setNegativeButton("취소",null).show()
            }
        }
    }
    private fun teacherLogin(runtime:AndroidDeliveryRuntime,id:java.util.UUID){
        if(!AndroidDeliveryHub.isCurrent(runtime)){status.text=PendingRecordRead(PendingReadState.CHANGED).message;return}
        val fields=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,16,32,16)}
        val username=EditText(this).apply{hint="행사 소유 교사 계정";isSaveEnabled=false;importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO}
        val password=EditText(this).apply{hint="비밀번호";inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;isSaveEnabled=false;importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO;imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING}
        fields.addView(TextView(this).apply{text="개발용 로컬 서버에서만 가능합니다. 선택 기록의 본문을 같은 서버에 대조하며, 정확한 수신만 반영합니다. 불명확한 기록은 유지하고 수집·송신은 재개하지 않습니다. 이전 대조가 중단됐다면 같은 기록을 선택해 주세요."})
        fields.addView(username);fields.addView(password)
        android.app.AlertDialog.Builder(this).setTitle("교사 권한으로 수신 확인").setView(fields)
            .setPositiveButton("로그인 · 선택 기록 대조"){_,_->
                val user=username.text.toString();val secret=password.text.toString().toCharArray();username.text.clear();password.text.clear()
                status.text="교사 권한과 서버 수신 기록을 대조하고 있습니다…"
                io.execute {
                    val message=try{
                        check(AndroidDeliveryHub.isCurrent(runtime)){"reconciliation_scope_changed"}
                        val r=AndroidDeliveryHub.reconcile(this,user,secret,id,expectedBinding=runtime.binding)
                        when(r.getString("status")){"confirmed"->"수신이 정확히 확인되어 반영했습니다. 원문은 기존 보존 정책을 따르며 수집·송신은 일시정지입니다.";"conflict"->"동일 요청의 본문이 서버와 다릅니다. 원문을 보존했으며 운영자 확인이 필요합니다.";else->"현재 조회로 수신을 확인하지 못했습니다. 미수신으로 확정하지 않고 기존 기록을 보존합니다."}+
                            if(r.getBoolean("logout_confirmed"))"" else " 교사 세션 종료 응답은 미확인입니다. 세션은 최대 5분 후 만료됩니다."
                    }catch(e:Exception){"대조를 완료하지 못했습니다. 기록과 대조 요청을 보존했습니다. 연결·교사 권한을 확인하고 같은 기록으로 다시 시도해 주세요."}finally{secret.fill('\u0000')}
                    runOnUiThread{if(!isFinishing)status.text=message}
                }
            }.setNegativeButton("취소"){_,_->password.text.clear();username.text.clear()}.setOnCancelListener{password.text.clear();username.text.clear()}.show()
    }
    @Deprecated("Activity result is intentionally bounded and not persisted")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=10 || resultCode!=RESULT_OK)return
        val uri=data?.data ?: return
        work {
            val bytes=contentResolver.openInputStream(uri)!!.use { input ->
                val buffer=ByteArray(8193);var size=0
                while(size<buffer.size){val n=input.read(buffer,size,buffer.size-size);if(n<0)break;size+=n}
                require(size<=8192);buffer.copyOf(size)
            }
            try{
                val selected=ImportedCredential.parse(bytes)
                val old=AndroidDeliveryHub.current()?.let{runCatching{it.view()}.getOrNull()}
                runOnUiThread{
                    if(isFinishing){bytes.fill(0);return@runOnUiThread}
                    android.app.AlertDialog.Builder(this).setTitle("이전 기록을 보존하고 행사 전환")
                        .setMessage("현재 출처의 큐 미확인 건수: ${old?.let{(it.pending+it.blocked).toString()} ?: "조회 필요"}. 저널·이전 출처 기록도 기존 위치에 보존합니다. 새 행사 ${selected.binding.eventId.toString().take(8)}는 수집·송신 일시정지 상태로 준비합니다. 글래스 화면을 닫은 뒤 진행해 주세요.")
                        .setPositiveButton("보존 확인 · 전환"){_,_->work{try{AndroidDeliveryHub.importCredential(this,bytes,preservationConfirmed=true)}finally{bytes.fill(0)}}}
                        .setNegativeButton("취소"){_,_->bytes.fill(0)}.setOnCancelListener{bytes.fill(0)}.show()
                }
            }catch(e:Exception){bytes.fill(0);throw e}
        }
    }
    override fun onDestroy(){handler.removeCallbacks(ticker);io.shutdown();super.onDestroy()}
}
