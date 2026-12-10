package safety.delivery

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.*
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Explicitly cached roster and append-only local manual checks. Sensor/SOS state is never mutated. */
internal object TeacherOffline80 {
 private val io=Executors.newSingleThreadExecutor()
 private val ui=Handler(Looper.getMainLooper())
 private val busy=AtomicBoolean(false)
 private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(4,TimeUnit.SECONDS).build()
 @Volatile private var scopeKey=""
 @Volatile private var snapshot:JSONObject?=null
 @Volatile private var offline=false
 @Volatile private var denied=false
 @Volatile private var note=""
 @Volatile private var lastAttempt=0L
 @Volatile private var lastSync=0L
 @Volatile private var pending=0
 private var lastDurable=0L
 private var durableView=""
 private var drainCursor=""
 private fun viewKey(v:JSONObject)=hash(listOf("event_id","actor_id","session_id","source_id","place","round_id","members").joinToString("|"){v.opt(it).toString()})
 private fun authFiles(dir:File)=dir.listFiles()?.filter{it.name.startsWith("auth80-")&&it.name.endsWith(".enc")}?.sortedBy{it.name}?:emptyList()
 private fun persistedDeny(store:FieldStore,dir:File,key:String):Boolean {
  val latest=authFiles(dir).lastOrNull()?:return false
  return runCatching{val v=store.read(latest);check(v.getString("scope")==key);v.getBoolean("denied")}.getOrDefault(true)
 }
 private fun recordAuth(store:FieldStore,dir:File,key:String,deny:Boolean){
  if(persistedDeny(store,dir,key)==deny)return
  val sequence=(authFiles(dir).lastOrNull()?.name?.substringAfter("auth80-")?.substringBefore('-')?.toLongOrNull()?:0L)+1
  store.write(File(dir,"auth80-%012d-%s.enc".format(sequence,UUID.randomUUID())),JSONObject().put("scope",key).put("denied",deny))
 }
 private fun hash(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString(""){"%02x".format(it)}
 private fun identity(c:JSONObject)=hash(c.toString())
 private fun folder(store:FieldStore,key:String)=File(store.root,"teacher-offline80/$key").apply{check(isDirectory||mkdirs())}
 private fun scopeMatches(ctx:Context,key:String)=FieldStore(ctx).config()?.let{identity(it)==key}==true
 private fun timeText(value:Long)=if(value==0L)"미동기화" else DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(value))
 fun banner():String {
  if(scopeKey.isBlank())return ""
  if(denied)return "교사 권한 확인 필요 — 캐시 숨김 · 직접 확인"
  val manual="오프라인 수동 체크 — 서버 미반영 ${pending}건"
  return if(offline)"오프라인 — 마지막 동기화 ${timeText(lastSync)}\n서버 미연결 중 SOS 수신 불가 — 직접 확인\n$manual"
  else "오프라인 대비 명단 · 마지막 동기화 ${timeText(lastSync)}\n$manual"
 }
 fun observe(ctx:Context,force:Boolean=false){
  val now=android.os.SystemClock.elapsedRealtime()
  if(!force&&now-lastAttempt<10000)return
  if(!busy.compareAndSet(false,true))return
  lastAttempt=now;val app=ctx.applicationContext
  io.execute{try{refresh(app)}finally{busy.set(false)}}
 }
 private class Denied:Exception()
 private class Rejected:Exception()
 @Volatile private var localChecks:Map<Int,Boolean> = emptyMap()
 private fun call(c:JSONObject,wire:String?=null):Pair<Int,JSONObject> {
  val ch=c.getJSONObject("channels").getJSONObject("location")
  val url=c.getString("origin").trimEnd('/')+"/api/device/events/"+c.getString("event_id")+"/sources/"+ch.getString("source_id")+"/offline-checklist/"
  val b=Request.Builder().url(url).header("Authorization","Device "+ch.getString("token"))
  if(wire!=null)b.post(wire.toRequestBody("application/json".toMediaType()))
  return client.newCall(b.build()).execute().use{r->
   if(r.code in listOf(401,403,404))throw Denied()
   if(r.code==400)throw Rejected()
   check(r.code in listOf(200,201,409)){"server_unavailable"}
   val raw=r.body?.byteStream()?.readNBytes(262145)?:error("empty");check(raw.size<=262144)
   val d=JSONObject(String(raw,Charsets.UTF_8))
   if(r.code==409&&!d.optBoolean("duplicate"))throw Rejected()
   check(d.getString("event_id")==c.getString("event_id")&&d.getString("session_id")==c.getString("session_id")&&d.getString("source_id")==ch.getString("source_id")){"receipt_scope_mismatch"}
   r.code to d
  }
 }
 private fun refresh(ctx:Context){
  val store=FieldStore(ctx);val config=store.config()
  if(config==null){scopeKey="";snapshot=null;localChecks=emptyMap();lastSync=0;pending=0;return}
  val key=identity(config);val dir=folder(store,key)
  if(scopeKey!=key){snapshot=null;localChecks=emptyMap();lastSync=0;pending=0;offline=true;denied=persistedDeny(store,dir,key);note="";lastDurable=0;durableView="";drainCursor="";scopeKey=key}
  try{
   if(snapshot==null&&!denied){
    val saved=dir.listFiles()?.filter{it.name.startsWith("snapshot-")&&it.name.endsWith(".enc")}?.sortedByDescending{it.name}?:emptyList()
    for(file in saved){try{val data=store.read(file);if(data.getString("scope")==key){snapshot=data.getJSONObject("value");lastSync=data.getLong("synced_wall_ms");lastDurable=lastSync;durableView=viewKey(data.getJSONObject("value"));break}}catch(_:Exception){note="손상 사본 보존 · 서버 재조회"}}
   }
   val checks=mutableMapOf<Int,Boolean>()
   for(file in (dir.listFiles()?.filter{it.name.endsWith(".command.enc")}?.sortedBy{it.name}?:emptyList())){
    runCatching{val saved=store.read(file);check(saved.getString("scope")==key);val body=JSONObject(saved.getString("wire"));checks[body.getInt("member_id")]=body.getBoolean("checked")}
   }
   localChecks=checks.toMap()
   // Replay audit evidence before requesting a new live roster: a closed event may deny GET.
   drain(ctx,store,dir,config,key)
   val fresh=call(config).second
   check(fresh.getJSONArray("members").length()<=300&&fresh.getBoolean("manual_checks_are_audit_only"))
   if(!scopeMatches(ctx,key))return
   val now=System.currentTimeMillis();val record=JSONObject().put("scope",key).put("synced_wall_ms",now).put("value",fresh)
   val view=viewKey(fresh);val needsCopy=denied||durableView!=view||now-lastDurable !in 0L..1800000L
   val wrote=runCatching{if(needsCopy){StorageCapacity.get(ctx).manualRecord80(record.toString().toByteArray().size.toLong()+4096){store.write(File(dir,"snapshot-$now-${UUID.randomUUID()}.enc"),record)};lastDurable=now;durableView=view};recordAuth(store,dir,key,false)}.isSuccess
   snapshot=fresh;lastSync=now;offline=false;denied=false;note=if(wrote)"" else "서버 연결됨 · 최신 사본을 폰에 저장하지 못했습니다"
  }catch(_:Denied){if(scopeMatches(ctx,key)){denied=true;offline=false;snapshot=null;note=if(runCatching{recordAuth(store,dir,key,true)}.isSuccess)"권한 거절 · 기존 원장은 보존" else "권한 거절 · 기기에 거절 상태 저장 실패"}}
   catch(_:Exception){if(scopeMatches(ctx,key)){offline=true;note="동기화 미완료 · 로컬 원본 보존"}}
  pending=dir.listFiles()?.count{it.name.endsWith(".command.enc")&&!confirmed(store,it)}?:0
 }
 private fun receiptFiles(file:File)=file.parentFile!!.listFiles()?.filter{it.name.startsWith(file.name+".")&&it.name.endsWith(".receipt.enc")}?:emptyList()
 private fun confirmed(store:FieldStore,file:File):Boolean = runCatching {
  val saved=store.read(file);val wire=saved.getString("wire");val body=JSONObject(wire)
  receiptFiles(file).any{ack->runCatching{val r=store.read(ack);r.getString("request_id")==body.getString("request_id")&&r.getString("wire_sha256")==hash(wire)&&!r.getBoolean("attendance_mutated")}.getOrDefault(false)}
 }.getOrDefault(false)
 private fun drain(ctx:Context,store:FieldStore,dir:File,c:JSONObject,key:String){
  val rows=dir.listFiles()?.filter{it.name.endsWith(".command.enc")&&!confirmed(store,it)}?.sortedBy{it.name}?:return
  val cursor=rows.indexOfFirst{it.name>drainCursor}.let{if(it<0)0 else it}
  for(file in (rows.drop(cursor)+rows.take(cursor)).take(8)){
   drainCursor=file.name
   if(!scopeMatches(ctx,key))return
   val (wire,body)=try{
    val saved=store.read(file);check(saved.getString("scope")==key)
    val text=saved.getString("wire");val parsed=JSONObject(text)
    check(UUID.fromString(parsed.getString("request_id")).toString()==parsed.getString("request_id"))
    text to parsed
   }catch(_:Exception){note="손상되거나 범위가 다른 점검 원장 보존 · 다른 기록 전송 계속";continue}
   val (status,r)=try{call(c,wire)}catch(_:Rejected){note="거절된 점검 원장 보존 · 직접 대조 필요";continue}
   check(r.getString("request_id")==body.getString("request_id")&&r.getString("wire_sha256")==hash(wire)&&!r.getBoolean("attendance_mutated"))
   check(status==201||status==409&&r.optBoolean("duplicate"))
   if(!scopeMatches(ctx,key))return
   StorageCapacity.get(ctx).requireMaintenanceSpace(4096);store.write(File(file.path+"."+UUID.randomUUID().toString()+".receipt.enc"),r)
  }
 }
 private fun add(ctx:Context,member:JSONObject,checked:Boolean,expected:String,done:(String)->Unit){
  io.execute {
   val result=runCatching {
    check(scopeMatches(ctx,expected)&&scopeKey==expected&&!denied){"scope_changed"}
    val snap=snapshot?:error("missing_cache")
    check(Instant.parse(snap.getString("expires_at")).toEpochMilli()>System.currentTimeMillis()){ "cache_expired" }
    val store=FieldStore(ctx);val dir=folder(store,expected);val commands=dir.listFiles()?.filter{it.name.endsWith(".command.enc")}?:emptyList()
    check(commands.size<1000){"local_manual_limit"}
    val id=UUID.randomUUID().toString();val body=JSONObject().put("request_id",id).put("snapshot_token",snap.getString("snapshot_token"))
     .put("member_id",member.getInt("id")).put("checked",checked).put("client_sequence",commands.size+1).put("client_observed_at",Instant.now().toString())
    val wrapper=JSONObject().put("scope",expected).put("wire",body.toString())
    StorageCapacity.get(ctx).manualRecord80(wrapper.toString().toByteArray().size.toLong()+4096){store.write(File(dir,"%06d-%s.command.enc".format(commands.size+1,id)),wrapper)}
    pending++;localChecks=localChecks+ (member.getInt("id") to checked);"폰 원장에 저장했어요 · 서버 확인 전이며 직접 확인 기록만 남깁니다."
   }
   ui.post{done(result.getOrElse{"저장하지 못했어요. 기존 기록은 보존됩니다. 종이 명단으로 직접 확인하세요."});observe(ctx,true)}
  }
 }
 fun show(ctx:Context):AlertDialog{
  val key=scopeKey;val box=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;setPadding(20,16,20,16)}
  val info=TextView(ctx).apply{textSize=17f;text=banner()+"\n"+note};box.addView(info)
  val snap=if(scopeMatches(ctx,key))snapshot else null
  if(snap==null||denied){box.addView(TextView(ctx).apply{text="권한을 확인하며 연결된 동안 명단을 먼저 동기화하세요."})}
  else {
   box.addView(TextView(ctx).apply{text="읽기 전용 사본 · 오래된 정보일 수 있습니다.\n집합 장소: "+snap.optString("place")+"\n측정 기준: "+snap.optString("generated_at")+"\n수동 체크는 학생 응답·SOS 인지·집합 완료를 바꾸지 않습니다.";textSize=16f})
   val members=snap.getJSONArray("members")
   for(i in 0 until members.length()){
    val m=members.getJSONObject(i);val check=CheckBox(ctx).apply{tag="offline80-member-"+m.getInt("id");text=m.optString("group")+" "+m.getString("name")+" · 마지막 응답 "+(if(m.isNull("last_response_at")) "없음" else m.optString("last_response_at"));minHeight=64;isChecked=localChecks[m.getInt("id")]?:false}
    check.setOnClickListener{check.isEnabled=false;add(ctx,m,check.isChecked,key){message->info.text=banner()+"\n"+message;check.isChecked=localChecks[m.getInt("id")]?:false;check.isEnabled=scopeKey==key&&!denied}}
    box.addView(check)
   }
  }
  val dialog=AlertDialog.Builder(ctx).setTitle("오프라인 수동 점검").setView(ScrollView(ctx).apply{addView(box)}).setNegativeButton("닫기",null).create()
  var active=true
  val tick=object:Runnable{override fun run(){if(!active)return;if(scopeKey!=key||denied||!scopeMatches(ctx,key)){box.removeAllViews();box.addView(TextView(ctx).apply{text="행사·계정·권한 변경 — 사본을 숨겼습니다. 원장은 보존됩니다."})};ui.postDelayed(this,500)}}
  dialog.setOnDismissListener{active=false;ui.removeCallbacks(tick)};dialog.show();ui.postDelayed(tick,500);observe(ctx,true);return dialog
 }
}
