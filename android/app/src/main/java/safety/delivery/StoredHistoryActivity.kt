package safety.delivery

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** Local history only. Selection does not switch the runtime, import tokens, or start a sender. */
class StoredHistoryActivity:Activity() {
    private val io=Executors.newSingleThreadExecutor()
    private lateinit var layout:LinearLayout
    private lateinit var banner:TextView
    private var scope:String?=null
    private var offset=0
    private var only=true
    private var busy=false
    private var dialog:AlertDialog?=null
    override fun onCreate(state:Bundle?){
        super.onCreate(state);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        scope=state?.getString("scope");offset=state?.getInt("offset") ?: 0;only=state?.getBoolean("only",true) ?: true
        renderShell();reload()
    }
    private fun text(value:String){layout.addView(TextView(this).apply{text=value;FieldUi.text(this);setPadding(0,12,0,12)})}
    private fun button(label:String,enabled:Boolean=true,action:()->Unit){layout.addView(Button(this).apply{FieldUi.button(this);text=label;isEnabled=enabled;setOnClickListener{if(!busy)action()}})}
    private fun renderShell(){
        layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)}
        banner=TextView(this).apply{FieldUi.text(this,22f)};layout.addView(banner)
        FieldUi.scroll(this,layout)
    }
    private fun reload(message:String=""){
        if(busy)return;busy=true;banner.text="보존 기록을 읽고 있습니다…"
        val key=scope;val page=offset;val filter=only
        io.execute {
            val result=runCatching{if(key==null)AndroidDeliveryHub.storedScopes(this,page) else AndroidDeliveryHub.storedRecords(this,key,page,filter)}
            runOnUiThread {
                busy=false;if(isFinishing || isDestroyed)return@runOnUiThread
                renderShell()
                result.fold(onSuccess={j->
                    banner.text=message.ifEmpty{if(key==null)"비활성 행사 · 보존 기록" else "비활성 행사 기록 · 읽기 전용 조회"}
                    if(key==null)showScopes(j) else showRecords(key,j)
                },onFailure={
                    banner.text="기록을 읽지 못했습니다. 파일·행사 설정을 변경하지 않았습니다. 현재 행사, 저장소 손상·누락 또는 중단된 전환 여부를 확인해 주세요."
                    button("다시 조회"){reload()};button("행사 목록으로"){scope=null;offset=0;reload()}
                })
            }
        }
    }
    private fun pages(total:Int,more:Boolean){
        text("${offset+1}번부터 · 대상 $total 건 · 한 번에 최대 50건")
        if(offset>0)button("이전 50건"){offset=maxOf(0,offset-50);reload()}
        if(more)button("다음 50건"){offset+=50;reload()}
    }
    private fun showScopes(j:JSONObject){
        text("이 기기에 보존된 행사·출처입니다. 비활성은 현재 선택되지 않았다는 뜻이며 서버 종료 여부와 다릅니다. 조회는 설정·수집·송신을 바꾸지 않습니다. 행사 이름은 저장돼 있지 않아 ID로 표시합니다.")
        if(j.getBoolean("pending_transition"))text("중단된 행사 전환이 있습니다. 조회만 가능하며 대조는 전환 복구 후 진행해 주세요.")
        val rows=j.getJSONArray("scopes")
        if(j.getInt("total")==0)text("등록된 보존 행사가 없습니다. 목록이 비어 있어도 파일을 삭제하거나 초기화하지 않습니다.")
        for(i in 0 until rows.length()){
            val r=rows.getJSONObject(i);val key=r.getString("scope");val b=StoredHistory.binding(key);val active=r.getBoolean("active")
            text("행사 ${b.eventId}\n출처 ${b.sourceId} · ${b.modality.wire}\n${if(active)"현재 선택됨" else "비활성"} · ${if(r.getBoolean("closed_local"))"로컬 종료 표식 있음" else "서버 종료 여부 미조회"}")
            if(r.optBoolean("recovery_hold",false))text("운영자 복구 보존 · 이 출처의 수집·송신 재개 금지")
            button(if(active)"현재 행사는 메인 화면에서 확인" else "이 행사 기록 조회",!active){scope=key;offset=0;only=true;reload()}
        }
        pages(j.getInt("total"),j.getBoolean("has_more"));button("목록 새로고침"){reload()};button("닫기"){finish()}
    }
    private fun showJournal(j:JSONObject){
        fun count(key:String)=if(j.isNull(key))"확인 불가" else j.getLong(key).toString()
        text("콜백 저널 · 확정 파일의 보존 기록 ${count("journal_total")}건\n큐에 반영되지 않음 ${count("queue_not_applied")} · 식별 불일치 ${count("identity_conflict")} · 큐에 반영됨 ${count("queue_applied")}")
        text("저널과 송신 큐의 식별자·무결성을 읽어서 비교합니다. 큐 반영은 서버 수신 확인이나 학생 안전 확인이 아닙니다. 조회로 자동 반영·재생·삭제하지 않습니다.")
        if(j.getString("status")=="unreadable")text("저널을 정확히 읽지 못했습니다. 0건으로 판단하지 않고 원본을 보존합니다. 운영자 진단이 필요합니다. (${j.optString("error")})")
        if(!j.getBoolean("queue_available"))text("큐를 읽을 수 없어 미반영·반영·불일치 수를 확정할 수 없습니다. 빈 큐를 새로 만들지 않았습니다.")
        if(j.isNull("pending_files") || j.getBoolean("pending_file"))text("미완료 임시 저널 ${count("pending_files")}개 · ${count("pending_bytes")}바이트 보존. 위 기록 건수는 확정 파일만 대상이며 임시 파일을 자동 채택·전송·삭제하지 않습니다. 최대 16개/4MiB 보존 한도에서는 새 저널 쓰기가 차단됩니다.")
        val rows=j.getJSONArray("rows")
        for(i in 0 until rows.length()){
            val r=rows.getJSONObject(i);val state=r.getString("status")
            if(only && state=="queue_applied")continue
            val label=when(state){"queue_applied"->"큐에 반영됨 · 서버 수신 여부 별도";"queue_not_applied"->"큐 미반영 · 저널 원본 보존";"identity_conflict"->"식별 불일치 · 운영자 확인 필요";else->"큐 대조 불가 · 저널 원본 보존"}
            text("저널 ${r.getInt("index")} · 기록 ${r.getString("request_id")}\n$label\n무결성 ${r.getString("digest")}")
        }
    }
    private fun showRecords(key:String,j:JSONObject){
        if(!j.getBoolean("queue_available")){
            text("행사/출처/유형\n$key\n큐 파일이 없어 큐 전체·미확인·대조 이력 수를 확인할 수 없습니다. 기존 저널과 파일을 보존하며 빈 DB를 생성하지 않았습니다.")
            showJournal(j.getJSONObject("journal"))
            text("이 상태에서는 교사 수신 대조를 실행하지 않습니다. 운영자 복구 화면의 읽기 전용 진단에서 원인을 확인해 주세요.")
            button("행사 목록으로"){scope=null;offset=0;reload()};button("기록 새로고침"){reload()};return
        }
        text("행사/출처/유형\n$key\n전체 ${j.getInt("total")} · 미확인 ${j.getInt("unconfirmed")} · 본문 정리 ${j.getInt("compacted")} · 대조 이력 ${j.getLong("audit_count")}")
        text("수신 확인은 학생 안전 확인이 아닙니다. 본문·비밀번호는 화면에 표시하지 않습니다. 대조는 선택 기록만 처리하며 자동 송신·행사 전환은 하지 않습니다.")
        button("행사 목록으로"){scope=null;offset=0;reload()}
        button(if(only)"수신 확인 기록도 보기" else "미확인 기록만 보기"){only=!only;offset=0;reload()}
        showJournal(j.getJSONObject("journal"))
        val pending=j.optJSONObject("pending_identity");val pendingId=pending?.getString("request_id")
        if(pending!=null){
            text("미완료 대조\n기록 $pendingId\n요청 ${pending.getString("query_id")}\n같은 요청으로 재시도합니다. 다른 기록은 먼저 대조할 수 없습니다.")
            button("미완료 기록 대조 계속"){login(key,UUID.fromString(pendingId!!))}
        }
        val rows=j.getJSONArray("rows")
        if(rows.length()==0)text("이 필터에 해당하는 기록이 없습니다.")
        for(i in 0 until rows.length()){
            val r=rows.getJSONObject(i);val id=r.getString("id");val confirmed=r.getString("state")=="DELIVERED"
            val label=when(r.getString("state")){"DELIVERED"->"수신 확인";"BLOCKED"->"확인 필요 · 송신 차단";else->"미확인 · 대기"}
            text("기록 $id\n$label${if(r.getBoolean("compacted"))" · 본문 정리됨" else ""}\n무결성 ${r.getString("digest")}"+if(confirmed)"\n영수증 ${r.getString("receipt")}" else "")
            if(!confirmed)button("선택 기록 교사 수신 대조",j.getInt("schema_version")==3 && (pendingId==null || pendingId==id)){login(key,UUID.fromString(id))}
        }
        if(j.getInt("schema_version")<3)text("이전 저장 형식입니다. 조회는 가능하며 별도 마이그레이션 검증 전까지 대조를 보류합니다.")
        pages(j.getInt("filtered_total"),j.getBoolean("has_more"))
        text("최근 대조 결과 · 최대 10건")
        val audits=j.getJSONArray("recent_audits")
        for(i in 0 until audits.length()){
            val a=audits.getJSONObject(i);val status=when(a.getString("status")){"confirmed"->"수신 확인";"conflict"->"본문 불일치 · 보존";else->"수신 확인 불가 · 보존"}
            text("${a.getString("request_id")}\n$status\n대조 ${a.getString("query_id")}")
        }
        button("기록 새로고침"){reload()}
    }
    private fun login(key:String,id:UUID){
        val fields=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(28,16,28,16)}
        fields.addView(TextView(this).apply{text="행사/출처/유형\n$key\n선택 기록 $id\n이 행사 소유 교사로 로그인합니다. 본문을 같은 로컬 서버에 대조합니다. 정확히 확인된 영수증만 반영하며 미확인·불일치·오류는 보존합니다. 현재 수집·송신은 일시정지됩니다."})
        val user=EditText(this).apply{hint="행사 소유 교사 계정";isSaveEnabled=false;importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO}
        val password=EditText(this).apply{hint="비밀번호";inputType=129;isSaveEnabled=false;importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO;imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING}
        fields.addView(user);fields.addView(password)
        val d=AlertDialog.Builder(this).setTitle("선택한 비활성 기록 대조").setView(ScrollView(this).apply{addView(fields)})
            .setPositiveButton("로그인 · 1건 대조"){_,_->
                val username=user.text.toString();val secret=password.text.toString().toCharArray();user.text.clear();password.text.clear()
                busy=true;banner.text="교사 권한으로 선택 기록을 대조 중입니다…"
                io.execute {
                    val message=try{
                        val r=AndroidDeliveryHub.reconcileStored(this,key,id,username,secret)
                        when(r.getString("status")){"confirmed"->"선택 기록의 수신을 정확히 확인했습니다.";"conflict"->"서버 본문과 불일치합니다. 원문을 보존했으며 운영자 확인이 필요합니다.";else->"수신 여부를 확인하지 못했습니다. 미수신으로 단정하지 않고 원문을 보존했습니다."}+
                            " 행사 선택은 그대로이며 수집·송신을 재개하지 않았습니다."+if(r.getBoolean("logout_confirmed"))"" else " 세션 종료 응답은 미확인입니다. 최대 5분 후 만료됩니다."
                    }catch(_:Exception){"대조를 완료하지 못했습니다. 기존 기록과 미완료 요청을 보존했습니다. 연결·교사 권한·행사 전환 상태를 확인한 뒤 같은 기록으로 재시도해 주세요."}
                    finally{secret.fill('\u0000')}
                    runOnUiThread{busy=false;if(!isFinishing && !isDestroyed)reload(message)}
                }
            }.setNegativeButton("취소",null).create()
        d.setOnDismissListener{user.text.clear();password.text.clear()};d.show();d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE);dialog=d
    }
    override fun onSaveInstanceState(out:Bundle){out.putString("scope",scope);out.putInt("offset",offset);out.putBoolean("only",only);super.onSaveInstanceState(out)}
    override fun onDestroy(){dialog?.dismiss();io.shutdown();super.onDestroy()}
}
