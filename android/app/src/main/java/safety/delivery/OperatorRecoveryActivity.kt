package safety.delivery

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.util.concurrent.Executors

class OperatorRecoveryActivity:Activity() {
    private val io=Executors.newSingleThreadExecutor()
    private lateinit var status:TextView
    private lateinit var details:TextView
    private lateinit var consent:CheckBox
    private var plan:JSONObject?=null
    private var busy=false
    override fun onCreate(state:Bundle?){
        super.onCreate(state);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)}
        status=TextView(this).apply{FieldUi.text(this,22f);text="운영자 복구 · 기존 자료 보존"};layout.addView(status)
        layout.addView(TextView(this).apply{FieldUi.text(this);text="이 기기의 설정이나 기록 목록을 잃었을 때 사용하세요. 기존 기록과 대기 중인 전송 자료를 보존하고 관리 정보를 복구합니다. 검사 시작부터 수집·송신을 중지하며, 실패·앱 재시작 뒤에도 자동 재개하지 않습니다. 이 확인은 서버 교사 권한을 부여하지 않습니다."})
        consent=CheckBox(this).apply{FieldUi.text(this);minHeight=(48*resources.displayMetrics.density).toInt();text="이 기기의 운영자로서 원본 보존과 수집·송신 중지를 확인합니다."};layout.addView(consent)
        details=TextView(this).apply{FieldUi.text(this)};layout.addView(details)
        fun button(label:String,primary:Boolean=false,action:()->Unit){layout.addView(Button(this).apply{FieldUi.button(this,primary);text=label;setOnClickListener{if(!busy)action()}})}
        button("1. 보존 확인 · 검사 시작 또는 다시 검사",true){
            if(!consent.isChecked){status.text="원본 보존과 중지를 먼저 확인해 주세요.";return@button}
            work {
                val result=AndroidDeliveryHub.prepareOperatorRecovery(this,true);plan=result
                val scopes=result.getJSONArray("scopes")
                "검사 완료 · 출처 ${scopes.length()}개\n복구 세대 ${result.getString("generation")}\n계획 ${result.getString("plan")}\n"+
                    (0 until scopes.length()).joinToString("\n"){val s=scopes.getJSONObject(it);"${s.getString("scope")}\n전체 ${s.getInt("total")} · 미확인 ${s.getInt("unconfirmed")} · 미완료 대조 ${s.getBoolean("pending")}\n${journalSummary(s.getJSONObject("journal"))}"}
            }
        }
        button("읽기 전용 진단 · 대기 자료와 기록 확인"){
            if(!consent.isChecked){status.text="원본 보존과 중지를 먼저 확인해 주세요.";return@button}
            work {
                plan=null
                val result=AndroidDeliveryHub.diagnoseOperatorRecovery(this)
                val scopes=result.getJSONArray("scopes")
                "읽기 전용 진단 · 원본 파일과 미확인 기록을 보존했습니다. 빈 DB를 만들거나 저널을 재생하지 않았습니다.\n"+
                    (if(result.optBoolean("complete",true))"" else "일부 경로를 검사하지 못했습니다. 전체가 0건이라는 뜻이 아닙니다.\n")+
                    (0 until scopes.length()).joinToString("\n\n"){val s=scopes.getJSONObject(it)
                        "${s.getString("scope")}\n"+(if(s.getBoolean("queue_available"))"큐 조회 가능" else "큐 누락 또는 조회 불가 · 큐 기록 수 확인 불가")+
                            (if(s.isNull("error"))"" else "\n진단 ${s.optString("error")}")+"\n${journalSummary(s.getJSONObject("journal"),true)}"}
            }
        }
        button("2. 검사 결과 확인 · 보존 조회 복구"){
            val p=plan
            if(!consent.isChecked || p==null){status.text="이 화면에서 검사를 먼저 완료해 주세요.";return@button}
            AlertDialog.Builder(this).setTitle("새 관리 정보로 보존 조회 복구")
                .setMessage("검사한 ${p.getJSONArray("scopes").length()}개 출처를 모두 비활성·수집 금지로 등록합니다. 기존 파일과 미확인 기록은 그대로 둡니다. 서버 수신을 확인하거나 기기 토큰을 되살리는 작업은 아닙니다.")
                .setPositiveButton("확인 · 복구"){_,_->work {AndroidDeliveryHub.commitOperatorRecovery(this,p.getString("plan"),true);plan=null;"보존 조회 복구 완료. 과거 기록은 비활성 화면에서 확인할 수 있습니다. 수집·송신은 중지 상태입니다."}}
                .setNegativeButton("취소",null).show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        button("복구 상태 확인"){work {val s=RecoveryPaths.status(noBackupFilesDir);"복구 상태: ${s.getString("phase")} · 세대 ${s.optString("generation","없음")}\n미완료 상태이면 다시 검사한 뒤 명시적으로 복구해 주세요."}}
        button("비활성 보존 기록 열기"){startActivity(Intent(this,StoredHistoryActivity::class.java))}
        button("3. 새로 발급한 기기 설정 검증·연결"){
            if(!consent.isChecked){status.text="운영자 확인이 필요합니다.";return@button}
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{type="application/json";addCategory(Intent.CATEGORY_OPENABLE)},38)
        }
        layout.addView(TextView(this).apply{FieldUi.text(this);text="잃어버린 토큰은 복원하지 않습니다. 서버에서 새로 발급한 별도 출처 설정만 받으며 기존 기록을 새 출처로 옮기지 않습니다. 온라인으로 정확한 행사·출처와 열린 상태를 확인한 뒤 연결합니다. 성공해도 수집·송신은 일시정지입니다. 설정 파일 원본은 별도로 보호해 주세요.\n손상·누락·경로 불일치가 있으면 복구를 멈추고 원본을 보존합니다. 앱 삭제·데이터 초기화로 해결하지 마세요."})
        button("닫기 · 중지 상태 유지"){finish()}
        FieldUi.scroll(this,layout)
    }
    private fun journalSummary(j:JSONObject,details:Boolean=false):String {
        fun count(key:String)=if(j.isNull(key))"확인 불가" else j.getLong(key).toString()
        val header="저널 보존 ${count("journal_total")} · 큐 미반영 ${count("queue_not_applied")} · 식별 불일치 ${count("identity_conflict")} · 큐 반영 ${count("queue_applied")}\n"+
            "큐 반영은 서버 수신·학생 안전 확인과 다릅니다. 자동 반영·삭제하지 않습니다."+
            (if(j.getString("status")=="unreadable")"\n저널 읽기 불가 · 0건으로 판단하지 않음 (${j.optString("error")})" else "")+
            (if(j.isNull("pending_files") || j.getBoolean("pending_file"))"\n미완료 임시 저널 ${count("pending_files")}개 · ${count("pending_bytes")}바이트 보존 · 확정 기록과 별도. 자동 채택·전송·삭제 없음; 16개/4MiB 한도에서 새 저널 쓰기 차단" else "")
        if(!details)return header
        val rows=j.getJSONArray("rows")
        return header+(0 until rows.length()).joinToString("",prefix=""){val r=rows.getJSONObject(it)
            val label=when(r.getString("status")){"queue_applied"->"큐 반영";"queue_not_applied"->"큐 미반영";"identity_conflict"->"식별 불일치";else->"큐 대조 불가"}
            "\n저널 ${r.getInt("index")} · $label\n${r.getString("request_id")}\n${r.getString("digest")}"}
    }
    private fun work(action:()->String){
        busy=true;status.text="처리 중 · 수집·송신은 재개하지 않습니다…"
        io.execute {
            val text=try{action()}catch(_:Exception){"완료하지 못했습니다. 기존 파일·미확인 기록과 복구 시도는 보존됩니다. 원인 확인 후 다시 검사해 주세요. 중단된 복구는 앱 재시작으로 자동 완료되지 않습니다."}
            runOnUiThread{busy=false;if(!isFinishing && !isDestroyed){status.text="운영자 복구 결과";details.text=text}}
        }
    }
    @Deprecated("Bounded private configuration import")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data);if(requestCode!=38 || resultCode!=RESULT_OK)return
        val uri=data?.data ?: return
        work {
            check(RecoveryPaths.status(noBackupFilesDir).getString("phase")=="complete")
            val bytes=contentResolver.openInputStream(uri)!!.use{input->val b=ByteArray(8193);var n=0;while(n<b.size){val got=input.read(b,n,b.size-n);if(got<0)break;n+=got};check(n<=8192);b.copyOf(n)}
            try{
                val value=ImportedCredential.parse(bytes);val key=AndroidQueueStore.key(value.binding)
                runOnUiThread {
                    if(isFinishing || isDestroyed){bytes.fill(0);return@runOnUiThread}
                    AlertDialog.Builder(this).setTitle("새 출처 설정 검증")
                        .setMessage("$key\n서버에 이 설정의 유효성을 확인합니다. 기존 출처와 같거나 기존 저장 디렉터리가 있으면 거절합니다. 과거 기록은 보존하고 재연결만 준비합니다.")
                        .setPositiveButton("검증 · 연결"){_,_->work{try{AndroidDeliveryHub.importRecoveredCredential(this,bytes);"새 설정 연결 완료 · 수집·송신 일시정지. 과거 기록은 원래 출처에 보존됩니다."}finally{bytes.fill(0)}}}
                        .setNegativeButton("취소"){_,_->bytes.fill(0)}.setOnCancelListener{bytes.fill(0)}.show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                "새 출처 확인 창을 확인해 주세요."
            }catch(e:Exception){bytes.fill(0);throw e}
        }
    }
    override fun onDestroy(){io.shutdown();super.onDestroy()}
}
