<script setup>
import {accountFetch as fetch} from './accountBoundary.js'
import {ref,computed,onMounted,onUnmounted,watch} from 'vue'
import QRCode from 'qrcode'
import jsQR from 'jsqr'
import {durableFetch,preservationMessage} from './workflowOutbox.js'
const props=defineProps({csrf:String,online:Boolean,active:Boolean,owner:Number,blocked:Boolean})
const emit=defineEmits(['open-gather'])
const qrPreparing=ref(false)
const events=ref([]),eventId=ref(''),rows=ref([]),mine=ref([]),eventRevision=ref(0),loaded=ref(false),busy=ref(false),pending=ref(null),error=ref(''),notice=ref(''),truncated=ref(false)
const username=ref(''),displayName=ref(''),ttl=ref(10),code=ref(''),agree=ref(false),confirmations=ref({}),reason=ref(''),qr=ref(null),qrImage=ref(''),reading=ref(false)
const eventEnded=ref(false)
const now=ref(0),checkedAt=ref('')
const scanned=ref(null)
async function previewScanned(token){
 const actor=props.owner
 scanned.value={token,loading:true}
 try{
  const r=await fetch('/api/enrollment/preview/',{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-Workflow-Actor':String(actor),'X-CSRFToken':props.csrf},body:JSON.stringify({token})})
  if(!r.ok)throw Error()
  const d=await r.json()
  if(scanned.value?.token===token && code.value===token && actor===props.owner)scanned.value={token,id:d.event_id,name:d.event_name}
 }catch{if(scanned.value?.token===token)scanned.value={token,error:true}}
}
function acceptJoinLink(){const join=new URLSearchParams(location.hash.slice(1)).get('join');if(join && /^SSJOIN1:[0-9a-f-]{36}:[A-Za-z0-9_-]{43}$/.test(join)){code.value=join;history.replaceState(null,'',location.pathname+location.search);previewScanned(join)}}
onMounted(()=>{acceptJoinLink();window.addEventListener('hashchange',acceptJoinLink)})
onUnmounted(()=>window.removeEventListener('hashchange',acceptJoinLink))

let generation=0,readerGeneration=0,refreshing=0,controller,poll,tick,serverAt=0,monoAt=0
const disabled=computed(()=>props.blocked||busy.value||!!pending.value||!props.active||!props.online||reading.value)
const labels={issued:'QR 발급됨',pending:'교사 대면 승인 대기',approved:'참가 승인됨',expired:'유효기간 만료',rejected:'참가 반려됨',revoked:'참가 철회됨'}
const messages={event_closed:'종료된 행사입니다. 신규 참가·승인·재발급은 할 수 없습니다.',storage_unavailable:'브라우저 보관함을 사용할 수 없어 전송하지 않았습니다.',storage_full:'보관함이 가득 차 전송하지 않았습니다.',pending_exists:'위 전송 보관함의 미확인 요청을 먼저 확인하세요.',revision_conflict:'다른 처리로 상태가 바뀌었습니다. 최신 내용을 확인하고 다시 시도해 주세요.',request_reused:'요청 번호가 이미 다른 내용에 사용되었습니다. 최신 상태를 확인해 주세요.',invite_expired:'참가 코드가 만료되었습니다. 교사에게 재발급을 요청하세요.',invite_used:'이미 사용된 참가 코드입니다. 아래 내 참가 기록을 확인해 주세요.',invite_unavailable:'반려되거나 철회된 참가 코드입니다. 교사에게 확인하세요.',invite_exists:'이 학생의 기존 참가 코드가 있습니다. 목록에서 재발급 또는 철회를 선택하세요.',already_member:'이미 행사에 등록된 계정입니다. 기존 명단을 확인하세요.',student_account_required:'등록 가능한 학생 계정을 정확히 입력해 주세요.',not_pending:'대면 승인 대기 상태가 아닙니다. 최신 기록을 확인하세요.',invite_limit:'행사별 참가 코드 한도 100건에 도달했습니다.',roster_size:'행사 참가 학생 한도 100명에 도달했습니다.'}
function isExpired(r){return r.status==='expired'||(['issued','pending'].includes(r.status)&&new Date(r.expires_at).getTime()<=now.value)}
function status(r){return isExpired(r)?labels.expired:labels[r.status]||r.status}
function time(s){return s?new Date(s).toLocaleString('ko-KR'):'아직 없음'}
function syncTime(s){serverAt=new Date(s).getTime();monoAt=performance.now();now.value=serverAt;checkedAt.value=s}
function clearQR(){qr.value=null;qrImage.value=''}
function invalidate(){qrPreparing.value=false;generation++;readerGeneration++;refreshing=0;controller?.abort();busy.value=false;reading.value=false}
async function api(url,options={}){const r=await (options.method==='POST'?(u,o)=>durableFetch(props.owner,u,o):fetch)(url,{credentials:'same-origin',cache:'no-store',...options,headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)}});let d;try{d=await r.json()}catch{d={}}if(!r.ok){const e=new Error('API');e.status=r.status;e.code=d.code;throw e}return d}
function applyRows(data){
 eventEnded.value=!!data.event_ended_at;if(eventEnded.value)clearQR();rows.value=data.results;eventRevision.value=data.event_revision;truncated.value=data.truncated;syncTime(data.server_time)
 for(const id of Object.keys(confirmations.value)){const r=rows.value.find(x=>x.id===id);if(!r||r.revision!==confirmations.value[id])delete confirmations.value[id]}
 if(qr.value){const row=rows.value.find(r=>r.id===qr.value.id);if(!row||row.status!=='issued'||isExpired(row))clearQR()}
}
async function refresh(quiet=false){
 if(!props.active||!props.online||busy.value||pending.value||(quiet&&refreshing))return
 const g=++generation,id=eventId.value
 // A polling GET must not disable a pressed button between pointerdown and click.
 // Commands advance generation, so an earlier quiet response cannot replace their state.
 if(quiet)refreshing=g;else busy.value=true
 try{
  const own=await api('/api/enrollment/mine/',{signal:AbortSignal.timeout(6000)});if(g!==generation)return;mine.value=own.results;syncTime(own.server_time)
  if(id){const data=await api(`/api/enrollment/events/${id}/invitations/`,{signal:AbortSignal.timeout(6000)});if(g!==generation||id!==eventId.value)return;applyRows(data)}
  loaded.value=true;error.value=''
 }catch(e){if(g!==generation)return;loaded.value=false;if([401,403,404].includes(e.status)){rows.value=[];clearQR();error.value='접근 권한을 확인하지 못했습니다. 다시 로그인하거나 담당자에게 확인하세요.'}else error.value='최신 참가 상태를 확인하지 못했습니다. 아래 내용은 마지막 기록입니다.'}
 finally{if(quiet){if(refreshing===g)refreshing=0}else if(g===generation)busy.value=false}
}
async function load(){
 if(!props.active||!props.online||busy.value||pending.value)return
 const g=++generation;busy.value=true
 try{const d=await api('/api/enrollment/events/',{signal:AbortSignal.timeout(6000)});if(g!==generation)return;events.value=d.results;if(!events.value.some(e=>e.id===eventId.value)){eventId.value=events.value[0]?.id||'';rows.value=[];clearQR()}}
 catch{if(g===generation){error.value='행사 목록을 불러오지 못했습니다. 연결과 로그인을 확인하세요.';loaded.value=false;return}}
 finally{if(g===generation)busy.value=false}
 if(g===generation)await refresh()
}
async function choose(){invalidate();rows.value=[];loaded.value=false;clearQR();confirmations.value={};notice.value='';error.value='';await refresh()}
async function command(url,body){if(disabled.value||!loaded.value)return;pending.value={url,body:{request_id:crypto.randomUUID(),...body}};await send()}
async function send(){
 if(!pending.value||busy.value||!props.online||!props.active)return
 const p=pending.value,g=++generation;controller?.abort();controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),6000);busy.value=true;error.value='';notice.value='';qrPreparing.value=p.url.endsWith('/invitations/')||p.body.action==='reissue';if(qrPreparing.value)clearQR()
 try{
  const d=await api(p.url,{method:'POST',body:JSON.stringify(p.body),signal:c.signal});if(g!==generation)return
  pending.value=null;code.value='';agree.value=false;confirmations.value={};notice.value='서버에 기록했습니다. 최신 참가 상태를 확인합니다.'
  if(d.token){const image=await QRCode.toDataURL(location.origin+"/#join="+encodeURIComponent(d.token),{width:320,margin:4,errorCorrectionLevel:'M'});if(g!==generation)return;qr.value={...d.invitation,token:d.token};qrImage.value=image}
 }catch(e){if(g!==generation)return;if(e.local){pending.value=null;notice.value=messages[e.code]||'브라우저 보관함을 확인하세요. 이번 전송은 시작하지 않았습니다.'}else if(!p.url.endsWith('/claim/')){if([401,403,404].includes(e.status))clearQR();error.value=preservationMessage(e.status)}else if([400,409,415].includes(e.status)){pending.value=null;notice.value=messages[e.code]||'입력 내용과 현재 상태를 확인하고 다시 시도해 주세요.'}else if([401,403,404].includes(e.status)){pending.value=null;clearQR();notice.value='본인 계정에 발급된 코드인지 확인하세요. 로그인 또는 코드가 유효하지 않습니다.'}else error.value='전송 결과를 확인하지 못했습니다. 내 참가 기록을 확인하고 같은 요청으로 재확인하세요.'}
 finally{clearTimeout(t);if(g===generation){qrPreparing.value=false;busy.value=false;if(!pending.value)await refresh()}}
}
function issue(){if(eventEnded.value)return;command(`/api/enrollment/events/${eventId.value}/invitations/`,{username:username.value.trim(),display_name:displayName.value.trim(),ttl_minutes:Number(ttl.value),expected_event_revision:eventRevision.value})}
function claim(){
 const token=code.value.trim(),qr=scanned.value
 if(qr?.token===token && !qr.id)return
 command(qr?.token===token?`/api/enrollment/events/${qr.id}/claim/`:'/api/enrollment/claim/',{token})
}
function decide(r,action){if(eventEnded.value&&action!=='revoke')return;if(action==='approve'&&confirmations.value[r.id]!==r.revision)return;command(`/api/enrollment/events/${eventId.value}/invitations/${r.id}/decision/`,{action,expected_revision:r.revision,...(action==='approve'?{physical_confirmed:true}:{reason:reason.value.trim()})})}
async function readImage(e){
 const file=e.target.files?.[0];e.target.value='';if(!file||disabled.value)return
 const g=++readerGeneration;reading.value=true;notice.value='';code.value='';agree.value=false;let bitmap
 try{
  if(file.size>5*1024*1024||!['image/png','image/jpeg','image/webp'].includes(file.type))throw new Error('size')
  bitmap=await createImageBitmap(file);if(g!==readerGeneration)return
  if(bitmap.width*bitmap.height>16000000)throw new Error('dimensions')
  const scale=Math.min(1,2048/Math.max(bitmap.width,bitmap.height)),canvas=document.createElement('canvas');canvas.width=Math.round(bitmap.width*scale);canvas.height=Math.round(bitmap.height*scale)
  const ctx=canvas.getContext('2d',{willReadFrequently:true});ctx.drawImage(bitmap,0,0,canvas.width,canvas.height);const pixels=ctx.getImageData(0,0,canvas.width,canvas.height),found=jsQR(pixels.data,canvas.width,canvas.height)
  let decoded=found?.data||''
  if(decoded.includes('://')){const u=new URL(decoded);if(u.origin!==location.origin||u.pathname!=='/'||u.search||u.username||u.password)throw Error('wrong origin');decoded=new URLSearchParams(u.hash.slice(1)).get('join')||''}
  if(!found||!/^SSJOIN1:[0-9a-f-]{36}:[A-Za-z0-9_-]{43}$/.test(decoded))throw new Error('not-join')
  if(g===readerGeneration){code.value=decoded;if(found.data.includes('://'))previewScanned(decoded);notice.value='QR을 읽었습니다. 본인 계정을 확인하고 참가 신청을 눌러 주세요.'}
 }catch{if(g===readerGeneration)notice.value='참가 QR을 읽지 못했습니다. 5MB 이하의 선명한 PNG·JPEG·WebP 이미지를 선택하거나 코드를 입력하세요.'}
 finally{bitmap?.close();if(g===readerGeneration)reading.value=false}
}
watch(()=>props.active,v=>{invalidate();if(!v){clearQR();code.value='';agree.value=false;confirmations.value={}}else if(!pending.value)load()})
watch(()=>props.online,v=>{if(v&&!pending.value)load()})
onMounted(()=>{if(props.active)load();poll=setInterval(()=>{if(!document.hidden)refresh(true)},4000);tick=setInterval(()=>{now.value=serverAt+Math.max(0,performance.now()-monoAt);if(qr.value&&isExpired(qr.value))clearQR()},1000)})
function recovered(e){const p=pending.value;const id=p?.request_id||p?.body?.request_id;if(id&&e.detail?.key!==`${props.owner}:${id}`)return;invalidate();pending.value=null;error.value='';notice.value='保管 요청 확인 후 최신 상태를 불러옵니다.'.replace('保管','보관');if(props.active)load()}
window.addEventListener('workflow-settled',recovered)
onUnmounted(()=>{window.removeEventListener('workflow-settled',recovered);invalidate();clearInterval(poll);clearInterval(tick);clearQR();pending.value=null;code.value=''})
</script>

<template>
 <section class="enrollment" aria-labelledby="join-title">
  <div class="page-heading"><div><p class="eyebrow">참가 신청</p><h1 id="join-title">참가 QR와 대면 승인</h1><p class="muted">학생이 신청하고, 교사가 얼굴과 이름을 직접 확인합니다.</p></div></div>
  <p class="notice">참가 승인과 집합 인원 확인은 별도입니다. QR에는 학생 이름을 담지 않으며, 지정된 학생 계정으로만 신청할 수 있습니다.</p>
  <p v-if="!online" class="connection-banner" role="alert">오프라인입니다. 연결 후 최신 상태를 확인해 주세요.</p>
  <p v-if="error" class="connection-banner" role="alert">{{error}}</p><p v-if="notice" class="notice" role="status">{{notice}}</p>
  <div v-if="pending" class="notice"><p>서버 결과 확인 대기 · 중복 요청을 만들지 않습니다. 교사 관리 요청은 위 보관함에서 복구할 수 있습니다. 학생 QR 신청 원문은 보관하지 않으므로 내 참가 기록을 먼저 확인하세요.</p><button class="secondary" @click="send" :disabled="busy||!online||!active">같은 요청 재확인</button></div>
  <button class="secondary" @click="load" :disabled="disabled">참가 새로고침</button><p class="muted">마지막 서버 확인: {{time(checkedAt)}}</p>
  <template v-if="events.length">
   <div class="event-bar"><label>참가 관리 행사<select data-testid="join-event" v-model="eventId" @change="choose" :disabled="disabled"><option v-for="e in events" :key="e.id" :value="e.id">{{e.name}}</option></select></label></div>
   <p v-if="eventEnded" class="notice">종료된 행사입니다. 참가 발급·승인·재발급은 마감되었고 보안을 위한 권한 철회만 가능합니다.</p><section v-if="!eventEnded" class="join-card"><h2>학생별 참가 QR 발급</h2><p>미리 생성한 학생 계정의 아이디를 입력하세요. 표시 이름만으로 계정을 만들거나 연결하지 않습니다.</p>
    <form @submit.prevent="issue"><div class="join-fields"><label>학생 계정 아이디<input data-testid="join-username" v-model="username" maxlength="150" required :disabled="disabled"></label><label>명단 표시 이름<input data-testid="join-name" v-model="displayName" maxlength="80" required :disabled="disabled"></label><label>유효기간(분)<input value="10" type="number" readonly></label></div><button class="primary" :disabled="disabled||!loaded||!username.trim()||!displayName.trim()">참가 QR 발급</button></form>
    <p v-if="qrPreparing" role="status" aria-live="polite" data-testid="qr-preparing">참가 QR을 준비하고 있어요. 잠시 기다려 주세요.</p><div v-if="!qrPreparing&&qr&&qrImage" class="qr-card"><h3>{{qr.display_name}} · 개인별 참가 QR</h3><img :src="qrImage" alt="학생 개인별 참가 QR" width="320" height="320" data-testid="join-qr"><p>만료: {{time(qr.expires_at)}}</p><label>직접 입력용 참가 코드<textarea :value="qr.token" readonly data-testid="issued-token"></textarea></label><p>해당 학생에게만 전달하세요. 화면을 떠나면 코드를 숨깁니다. 다시 필요하면 사유를 적고 재발급하세요.</p><button class="text-button" @click="clearQR">QR 숨기기</button></div>
   </section>
   <section class="join-card"><h2>대면 승인 대기와 참가 기록</h2><p>학생 화면의 이름과 대조 표시를 함께 확인하세요. 대조 표시는 인증 코드가 아닙니다.</p><label>반려·철회·재발급 사유<input v-model="reason" maxlength="300" :disabled="disabled"></label><p v-if="truncated">진행 중·승인된 코드를 우선하여 100건을 표시합니다. 더 오래된 기록은 담당자에게 확인하세요.</p>
    <p v-if="!rows.length">아직 발급한 참가 코드가 없습니다.</p>
    <article v-for="r in rows" :key="r.id" :data-invitation="r.id" class="join-row"><div><h3>{{r.display_name}} <small>· {{r.username}}</small></h3><strong>{{status(r)}}</strong><p>대조 표시 <b>{{r.verification_label}}</b> · 만료 {{time(r.expires_at)}}</p><p v-if="r.reason">처리 사유: {{r.reason}}</p></div>
     <template v-if="!eventEnded&&r.status==='pending'&&!isExpired(r)"><label class="check"><input type="checkbox" :checked="confirmations[r.id]===r.revision" @change="confirmations[r.id]=$event.target.checked?r.revision:0" :disabled="disabled||!loaded"> 학생을 대면하고 이름과 대조 표시를 확인했어요</label><button class="primary" @click="decide(r,'approve')" :disabled="eventEnded||disabled||!loaded||confirmations[r.id]!==r.revision">대면 승인</button></template>
     <div class="join-actions"><button v-if="!eventEnded&&r.status==='pending'" class="secondary" @click="decide(r,'reject')" :disabled="disabled||!loaded||!reason.trim()">참가 반려</button><button v-if="!eventEnded&&['issued','pending','expired'].includes(r.status)" class="secondary" @click="decide(r,'reissue')" :disabled="disabled||!loaded||!reason.trim()">QR 재발급 · 10분</button><button v-if="['issued','pending','approved','expired'].includes(r.status)" class="text-button" @click="decide(r,'revoke')" :disabled="disabled||!loaded||!reason.trim()">참가 철회</button></div>
    </article>
   </section>
  </template>
  <section class="join-card"><h2>내 참가 신청</h2><p>화면 위 로그인 계정이 본인 계정인지 확인하세요. 교사가 준 개인별 QR 이미지나 참가 코드를 사용합니다.</p>
   <label>참가 QR 이미지 선택<input type="file" accept="image/png,image/jpeg,image/webp" data-testid="qr-upload" @change="readImage" :disabled="disabled"></label><p v-if="reading" role="status">QR 이미지를 읽고 있습니다…</p>
   <form @submit.prevent="claim"><p v-if="scanned?.token===code" role="status">{{scanned.name?'참가할 행사 · '+scanned.name:scanned.loading?'행사를 확인하고 있어요.':'이 QR을 확인할 수 없어요. 발급한 선생님께 확인하세요.'}}</p><label>참가 코드<textarea v-model="code" maxlength="100" data-testid="claim-token" :disabled="disabled" required @input="agree=false"></textarea></label><label class="check"><input type="checkbox" v-model="agree" :disabled="disabled"> 본인 계정이며 교사에게 받은 코드가 맞아요</label><button class="primary" :disabled="disabled||!loaded||!agree||!code.trim()||(scanned?.token===code&&!scanned.id)">참가 신청</button></form>
   <p class="muted">이미지는 이 브라우저에서만 읽습니다. 사진 업로드나 카메라 권한 요청은 하지 않습니다.</p>
  </section>
  <section class="join-card"><h2>내 참가 기록</h2><p v-if="!mine.length">아직 신청한 참가 기록이 없습니다.</p><article v-for="r in mine" :key="r.id" :data-my-invitation="r.id" class="join-row"><h3>{{r.event_name}} · {{r.display_name}}</h3><strong>{{status(r)}}</strong><p>대조 표시 <b>{{r.verification_label}}</b></p><p v-if="!eventEnded&&r.status==='pending'&&!isExpired(r)">이 화면을 교사에게 보여주고 대면 승인을 기다려 주세요.</p><p v-if="isExpired(r)">교사에게 참가 QR 재발급을 요청해 주세요.</p><p v-if="r.reason">교사 처리 사유: {{r.reason}}</p><button v-if="r.status==='approved'&&r.membership_active" class="primary" @click="emit('open-gather')" :disabled="disabled||!loaded">집합 안내 확인</button><p v-if="r.status==='approved'&&!r.membership_active">현재 참가 권한을 확인해야 합니다. 교사에게 문의하세요.</p></article></section>
  <p class="muted">약 4초마다 서버 확인 · 기존 계정 기반 웹 시제품 · 기기 인증, 푸시, 센서 동의는 별도 단계입니다.</p>
 </section>
</template>
<style scoped>
.join-card{background:white;border:1px solid #dae3df;border-radius:18px;padding:24px;margin:20px 0}.join-card label,.enrollment .event-bar label{display:block;flex:1;min-width:0;margin:14px 0}.join-fields{display:grid;grid-template-columns:1fr 1fr 130px;gap:16px}.join-card input:not([type=checkbox]),.join-card textarea,.enrollment select{display:block;width:100%;margin-top:8px;min-height:44px;border:1px solid #baccc4;border-radius:8px;padding:10px;font:inherit;background:white}.join-card textarea{min-height:80px;overflow-wrap:anywhere}.join-card .check{display:flex;gap:10px;align-items:center}.check input{width:18px;min-width:18px;height:18px}.join-row{padding:20px 0;border-top:1px solid #e1e9e5;overflow-wrap:anywhere}.join-row h3{margin-top:0}.join-row small{font-weight:400;color:#53665c}.join-actions{display:flex;flex-wrap:wrap;gap:12px;margin-top:14px}.qr-card{padding:20px;background:#f3f8f5;border-radius:14px;margin-top:20px}.qr-card img{max-width:100%;height:auto;display:block}.enrollment .notice{display:block;line-height:1.7}.enrollment button:disabled{opacity:.5;cursor:not-allowed}.enrollment{min-width:0}.enrollment p{overflow-wrap:anywhere}@media(max-width:650px){.join-card{padding:16px}.join-fields{grid-template-columns:1fr;gap:0}.enrollment .page-heading{align-items:flex-start}.qr-card{padding:12px}}
</style>
