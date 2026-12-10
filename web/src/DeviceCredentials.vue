<script setup>
import { computed, onMounted, onUnmounted, ref, watch, nextTick } from 'vue'
import {accountFetch} from './accountBoundary.js'
import {list as listCommands,stage,submit,preservationMessage} from './credentialOutbox.js'
const props=defineProps({owner:Number,eventId:String,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['expired','locked'])
const sources=ref([]), sourceId=ref(''), rows=ref([]), loading=ref(false), saving=ref(false)
const failure=ref(''), message=ref(''), secret=ref(null), action=ref(''), target=ref(null)
const stored=ref([]),storageReady=ref(false),storageError=ref(false)
const pending=computed(()=>stored.value.find(r=>r.corrupt||r.record.event===props.eventId))
const label=ref(''), ttl=ref(60), reason=ref(''), confirmed=ref(false), now=ref(Date.now()), checked=ref(null)
const newLabel=ref(''), newKind=ref('development'), newModality=ref('video')
let alive=true, generation=0, pendingGeneration=0, secretGeneration=0, timer,controller
const source=computed(()=>sources.value.find(s=>s.id===sourceId.value))
const locked=computed(()=>saving.value||!!pending.value)
const disabled=computed(()=>locked.value||loading.value||!storageReady.value||storageError.value||!props.online||!props.active||!props.owner||!!failure.value)
const state=row=>row.revoked_at?'revoked':new Date(row.expires_at).getTime()<=now.value?'expired':row.state
const credentialActive=computed(()=>rows.value.some(r=>state(r)==='active'))
const stateText={active:'사용 가능',expired:'만료',revoked:'해지됨'}
const modalityText={location:'위치',audio:'음성',video:'영상'}
const format=v=>v?new Date(v).toLocaleString('ko-KR',{timeZone:'Asia/Seoul'}):'없음'
// Durable pending survives navigation; only an active write locks shell controls.
watch(saving,v=>emit('locked',v),{flush:'sync'})
const endpoint=()=>`/api/input/events/${props.eventId}/sources/`
async function api(url,options={}){
  const response=await accountFetch(url,{credentials:'same-origin',cache:'no-store',signal:AbortSignal.timeout(6000),...options,
    headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner),...options.headers}})
  if(!response.ok){const e=new Error('request');e.status=response.status;throw e}
  return response.json()
}
async function reloadPending(){
 const seq=++pendingGeneration,actor=props.owner,event=props.eventId
 try{const next=await listCommands(actor);if(!alive||seq!==pendingGeneration||actor!==props.owner||event!==props.eventId)return;stored.value=next;storageReady.value=true;storageError.value=false}
 catch{if(!alive||seq!==pendingGeneration||actor!==props.owner||event!==props.eventId)return;storageReady.value=false;storageError.value=true;clearSecret()}
}
function clearSecret(){
  secretGeneration++
  if(secret.value)message.value='비밀값을 화면에서 지웠습니다. 다시 표시할 수 없으므로 분실했다면 인증을 교체하세요.'
  secret.value=null
}
function cancel(){action.value='';target.value=null;confirmed.value=false;reason.value='';label.value='';ttl.value=60}
function selectSource(){generation++;loading.value=false;rows.value=[];clearSecret();cancel();message.value='';failure.value='';refresh()}
async function refresh(){
  if(saving.value||loading.value||!props.online||!props.active||!props.owner)return
  const seq=++generation;loading.value=true
  try{
    const list=await api(endpoint())
    if(!alive||seq!==generation)return
    sources.value=list.results
    if(!sources.value.some(s=>s.id===sourceId.value)){sourceId.value=sources.value[0]?.id||'';rows.value=[];clearSecret();cancel()}
    const result=sourceId.value?await api(endpoint()+sourceId.value+'/credentials/'):{results:[]}
    if(!alive||seq!==generation)return
    rows.value=result.results;failure.value='';checked.value=new Date().toISOString();now.value=Date.now()
    if(secret.value&&(!source.value?.enabled||!rows.value.some(r=>r.id===secret.value.id&&state(r)==='active')))clearSecret()
  }catch(e){if(!alive||seq!==generation)return;clearSecret();if(e.status===403){emit('expired');return}failure.value='현재 인증 상태를 확인하지 못했습니다. 아래는 마지막 기록이며 변경과 전달을 중지합니다.'}
  finally{if(alive&&seq===generation)loading.value=false}
}
function prepare(kind,row=null){
  if(disabled.value)return
  clearSecret();message.value='';cancel();action.value=kind;target.value=row
  label.value=row?.label||''
  if(kind==='create'){newLabel.value='';newKind.value='development';newModality.value='video'}
}
async function createSource(){
  if(disabled.value||!confirmed.value||!newLabel.value.trim()||sources.value.length>=100)return
  await persistAndSend('create',endpoint(),{request_id:crypto.randomUUID(),device_label:newLabel.value.trim(),kind:newKind.value,modality:newModality.value})
}
// Page lifecycle callbacks clear the only in-memory secret, including bfcache.
function hidden(){if(document.hidden)clearSecret()}
function pagehide(){clearSecret()}
async function execute(){
  if(disabled.value||!source.value||!confirmed.value)return
  const kind=action.value
  if(!['issue','rotate','revoke'].includes(kind))return
  if(kind!=='revoke'&&(!source.value.enabled||!label.value.trim()||!Number.isInteger(Number(ttl.value))||ttl.value<1||ttl.value>1440))return
  if(kind==='revoke'&&!reason.value.trim())return
  const base=endpoint()+sourceId.value+'/credentials/'
  const url=base+(kind==='issue'?'':target.value.id+(kind==='rotate'?'/rotate/':'/revoke/'))
  const body=kind==='revoke'?{request_id:crypto.randomUUID(),reason:reason.value.trim()}:{request_id:crypto.randomUUID(),label:label.value.trim(),ttl_minutes:Number(ttl.value)}
  await persistAndSend(kind,url,body)
}
async function persistAndSend(kind,url,body){
  if(saving.value||!props.online||!props.active)return
  saving.value=true;clearSecret();const seq=secretGeneration,actor=props.owner,event=props.eventId,sourceAtStart=sourceId.value,modality=source.value?.modality
  controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),7000)
  try{
    await nextTick()
    if(!alive||!props.active||actor!==props.owner||event!==props.eventId||sourceAtStart!==sourceId.value||c.signal.aborted)return
    // Keep the exact object returned by stage; a Vue proxy must not acquire a first-send permit.
    const request=await stage(actor,url,JSON.stringify(body))
    await nextTick()
    if(!alive||!props.active||actor!==props.owner||event!==props.eventId||sourceAtStart!==sourceId.value||c.signal.aborted)return
    const {response,result}=await submit(request,props.csrf,c.signal)
    if(!alive||actor!==props.owner||event!==props.eventId||c.signal.aborted)return
    if(!response.ok){message.value=preservationMessage(response.status);return}
    if(kind==='create'){
      sourceId.value=result.id;rows.value=[]
      message.value='입력 출처를 등록했습니다. 실제 기기 연결이나 수집 성공을 뜻하지 않습니다. 아래에서 전송 인증을 발급할 수 있습니다.'
    }else if(result.token&&!document.hidden&&props.active&&seq===secretGeneration&&request.source===sourceId.value){
      secret.value={token:result.token,id:result.credential.id,sourceId:request.source,modality,expiresAt:result.credential.expires_at}
      message.value='새 인증이 발급되었습니다. 아래 비밀값은 지금 한 번만 전달할 수 있습니다.'
    }else message.value=kind==='revoke'?'인증을 해지했습니다. 이 인증으로는 더 이상 입력을 보낼 수 없습니다.':'요청은 처리되었지만 비밀값을 다시 표시할 수 없습니다. 해당 인증을 교체하여 새 비밀값을 받으세요.'
    cancel()
  }catch(e){
    if(!alive||actor!==props.owner||event!==props.eventId)return
    message.value=e.local?'원래 자료를 보존하기 위해 새 명령 전송을 중지했습니다. 저장 공간·기존 미확인 명령을 확인하세요.':preservationMessage(e.status)
  }finally{clearTimeout(t);if(alive&&actor===props.owner&&event===props.eventId){saving.value=false;await reloadPending();await refresh()}}
}
function download(){
  if(!secret.value||disabled.value||new Date(secret.value.expiresAt).getTime()<=Date.now())return
  const data={version:1,local_test_only:true,event_id:props.eventId,source_id:secret.value.sourceId,modality:secret.value.modality,token:secret.value.token}
  const url=URL.createObjectURL(new Blob([JSON.stringify(data,null,2)+'\n'],{type:'application/json'}))
  const link=document.createElement('a');link.href=url;link.download=`device-${secret.value.sourceId}.json`;link.click()
  setTimeout(()=>URL.revokeObjectURL(url),1000)
}
onMounted(()=>{
  reloadPending();refresh();timer=setInterval(()=>{now.value=Date.now();if(secret.value&&new Date(secret.value.expiresAt).getTime()<=now.value)clearSecret();if(!document.hidden&&!action.value)refresh()},5000)
  document.addEventListener('visibilitychange',hidden);window.addEventListener('pagehide',pagehide)
  window.addEventListener('credential-change',reloadPending)
  window.addEventListener('credential-settled',refresh)
})
watch(()=>props.online,v=>{if(!v){controller?.abort();clearSecret()}else{reloadPending();refresh()}},{flush:'sync'})
watch(()=>props.active,()=>{generation++;loading.value=false;clearSecret();controller?.abort();saving.value=false;reloadPending();if(props.active)refresh()},{flush:'sync'})
watch(()=>[props.owner,props.eventId],()=>{generation++;controller?.abort();saving.value=false;loading.value=false;clearSecret();sources.value=[];sourceId.value='';rows.value=[];stored.value=[];storageReady.value=false;cancel();failure.value='';checked.value=null;reloadPending();refresh()},{flush:'sync'})
watch(sourceId,()=>clearSecret(),{flush:'sync'})
onUnmounted(()=>{alive=false;generation++;controller?.abort();clearInterval(timer);clearSecret();emit('locked',false);document.removeEventListener('visibilitychange',hidden);window.removeEventListener('pagehide',pagehide);window.removeEventListener('credential-change',reloadPending);window.removeEventListener('credential-settled',refresh)})
</script>

<template>
  <section id="device-credentials" class="device-panel" aria-labelledby="device-title">
    <div class="device-heading"><div><p class="eyebrow">DEVICE ACCESS</p><h2 id="device-title">기기 인증 관리</h2><p class="muted">등록된 입력 출처에 전송 전용 인증을 발급합니다.</p></div><button class="secondary" @click="refresh" :disabled="loading||locked||!online">인증 목록 새로고침</button></div>
    <p class="device-scope">개발용 소프트웨어 인증입니다. 실제 S21·글래스 연결이나 물리 기기 확인이 완료된 것은 아닙니다. 이 인증으로는 교사 조회·확인 메모를 사용할 수 없습니다.</p>
    <p v-if="!online||failure" class="device-connection" role="alert">{{ failure||'오프라인입니다. 마지막 기록만 표시하며 인증 변경과 전달을 중지합니다.' }}</p>
    <p v-if="storageError" class="device-connection" role="alert">기기 명령 보관함을 확인하지 못했습니다. 새 명령은 보내지 않습니다. 기존 브라우저 자료를 지우지 말고 저장 공간을 확인하세요.</p>
    <label for="device-source">인증할 입력 출처</label>
    <select id="device-source" v-model="sourceId" @change="selectSource" :disabled="disabled||!sources.length"><option v-if="!sources.length" value="">등록된 입력 출처 없음</option><option v-for="s in sources" :key="s.id" :value="s.id">{{ s.device_label }} · {{ modalityText[s.modality] }}{{ s.enabled?'':' · 사용 중지' }}</option></select>
    <p v-if="!sources.length&&!loading" class="muted">아래에서 이 행사에 사용할 입력 출처를 먼저 등록하세요.</p>
    <div v-if="!action&&!pending" class="device-actions"><button class="secondary" @click="prepare('create')" :disabled="disabled||sources.length>=100">새 입력 출처 등록</button><span class="muted">{{ sources.length }}/100개 · 같은 기기도 위치·음성·영상은 각각 등록합니다.</span></div>
    <form v-if="action==='create'" class="device-form" @submit.prevent="createSource">
      <h3>이 행사의 입력 출처 등록</h3>
      <label for="source-label">구분 이름 · 학생 이름 제외</label><input id="source-label" v-model="newLabel" required maxlength="80" :disabled="disabled" placeholder="예: 교사 S21 위치 또는 글래스 시험 영상">
      <label for="source-kind">출처 종류</label><select id="source-kind" v-model="newKind" :disabled="disabled"><option value="development">개발용 소프트웨어 · 모의 입력</option><option value="smartphone">스마트폰 · 연결 미확인</option><option value="meta_glasses">Meta 글래스 · 연결 미확인</option></select>
      <label for="source-modality">입력 종류</label><select id="source-modality" v-model="newModality" :disabled="disabled"><option value="location">위치</option><option value="audio">음성</option><option value="video">영상</option></select>
      <p>MockDeviceKit과 소프트웨어 시험은 개발용 출처를 사용하세요. 등록은 물리 기기 페어링이나 권한 허용이 아닙니다. 등록 후 종류를 바꾸는 기능은 아직 없습니다.</p>
      <label class="source-confirm"><input type="checkbox" v-model="confirmed" required :disabled="disabled"> 선택한 행사와 출처 종류를 확인했습니다.</label>
      <div class="device-actions"><button class="primary" :disabled="disabled||!confirmed||!newLabel.trim()||sources.length>=100">출처 등록 실행</button><button type="button" class="secondary" @click="cancel" :disabled="locked">취소</button></div>
    </form>
    <p v-if="source&&!source.enabled" class="error-text">출처가 사용 중지되어 새 발급·교체·송신이 차단됩니다. 기존 인증 해지는 가능합니다.</p>
    <p v-if="checked" class="device-checked">마지막 확인 · {{ format(checked) }} · 한국 시간</p>
    <p v-if="message" class="device-message" role="status">{{ message }}</p>
    <div v-if="pending" class="device-pending"><p>이 행사의 미확인 기기 명령을 보존하고 있습니다. 위 기기 명령 보관함에서 서버 수신을 확인하세요. 새로고침하거나 계정·행사를 바꿔도 원문은 유지됩니다.</p></div>
    <div v-if="secret&&active" class="device-secret">
      <h3>지금 한 번만 전달할 비밀값</h3><p>화면을 떠나거나 숨기면 지워집니다. 분실 시 기존 인증을 교체하세요.</p>
      <label for="device-token">전송 전용 비밀값</label><textarea id="device-token" :value="secret.token" readonly autocomplete="off" spellcheck="false" rows="3"></textarea>
      <p>설정 파일은 이 PC의 student-safety/artifacts/device 폴더로 옮겨 사용하세요. Drive·공유 폴더·채팅에 저장하지 마세요. 브라우저 다운로드 위치는 직접 확인해야 합니다.</p>
      <div class="device-actions"><button class="primary" @click="download" :disabled="disabled">로컬 송신 설정 받기</button><button class="secondary" @click="clearSecret">전달 완료 · 비밀값 지우기</button></div>
    </div>
    <div v-if="source&&!action&&!pending" class="device-actions"><button class="primary" @click="prepare('issue')" :disabled="disabled||credentialActive||!source.enabled">새 인증 발급 준비</button><span v-if="credentialActive" class="muted">사용 가능한 인증이 있습니다. 분실했다면 아래에서 교체하세요.</span></div>
    <form v-if="action&&action!=='create'" class="device-form" @submit.prevent="execute">
      <h3>{{ action==='issue'?'새 인증 발급':action==='rotate'?'기존 인증 교체':'인증 해지' }}</h3>
      <p v-if="action==='rotate'">교체하면 기존 비밀값은 즉시 무효가 됩니다. 대기열은 보관하고 새 인증으로 같은 입력을 다시 보내세요.</p>
      <p v-if="action==='revoke'">해지하면 해당 기기의 입력 전송이 중단됩니다. 저장된 관측과 교사 기록은 보존됩니다.</p>
      <template v-if="action!=='revoke'"><label for="credential-label">구분 이름</label><input id="credential-label" v-model="label" required maxlength="80" :disabled="disabled" placeholder="예: 위치 송신 시험"><label for="credential-ttl">유효 시간 · 분</label><input id="credential-ttl" v-model.number="ttl" type="number" min="1" max="1440" step="1" required :disabled="disabled"><p class="muted">기본60분 · 최대1440분. 만료 후에는 교체 또는 새 발급이 필요합니다.</p></template>
      <template v-else><label for="credential-reason">해지 사유</label><input id="credential-reason" v-model="reason" required maxlength="160" :disabled="disabled" placeholder="예: 시험 완료 또는 비밀값 분실"></template>
      <label class="device-confirm"><input type="checkbox" v-model="confirmed" required :disabled="disabled"> 선택한 출처와 변경 내용을 확인했습니다.</label>
      <div class="device-actions"><button class="primary" :disabled="disabled||!confirmed">인증 변경 실행</button><button type="button" class="secondary" @click="cancel" :disabled="locked">취소</button></div>
    </form>
    <ul class="credential-list"><li v-for="row in rows" :key="row.id" :data-credential-id="row.id"><div><h3>{{ row.label }}</h3><span class="badge" :class="state(row)==='active'?'available':'attention'">{{ stateText[state(row)] }}</span><p>발급 {{ format(row.created_at) }}<br>만료 {{ format(row.expires_at) }}</p><p v-if="row.revoked_at">해지 {{ format(row.revoked_at) }} · {{ row.revoke_reason==='credential_rotation'?'새 인증으로 교체':row.revoke_reason }}</p></div><div class="device-actions"><button v-if="state(row)!=='revoked'" class="secondary" @click="prepare('rotate',row)" :disabled="disabled||!!action||!source?.enabled||secret!==null">분실 · 인증 교체</button><button v-if="state(row)!=='revoked'" class="secondary" @click="prepare('revoke',row)" :disabled="disabled||!!action||secret!==null">인증 해지</button></div></li></ul>
    <p v-if="source&&!rows.length&&!loading" class="muted">발급된 인증이 없습니다. 인증 발급은 실제 기기 연결 확인과 다릅니다.</p>
  </section>
</template>

<style scoped>
.device-connection{background:#fff1de;border:1px solid #efcc99;border-radius:9px;padding:15px 18px;margin-top:18px;color:#81521d;font-size:13px;line-height:1.8}
.device-panel{margin-top:28px;padding:24px;border:1px solid #dce5e9;border-radius:11px;background:#fff;min-width:0}.device-heading{display:flex;justify-content:space-between;align-items:center;gap:18px;flex-wrap:wrap}.device-heading p{margin:6px 0}.device-scope{background:#edf4f5;padding:14px;border-radius:8px;margin:16px 0;font-size:12px;line-height:1.8}.device-panel label{display:block;font-size:12px;margin:14px 0 7px}.device-panel select,.device-panel input:not([type=checkbox]),.device-panel textarea{width:100%;max-width:100%;min-width:0;border:1px solid #cbdbe2;border-radius:7px;padding:10px;background:#fff;font:inherit;font-size:13px}.device-checked,.credential-list p{font-size:11px;color:#607687;margin:8px 0;line-height:1.8;overflow-wrap:anywhere}.device-message{margin:15px 0;padding:12px;background:#e8f3ef;color:#285a4d;border-radius:7px;font-size:13px;line-height:1.8}.device-actions{display:flex;flex-wrap:wrap;gap:10px;align-items:center;margin:12px 0}.device-actions span{font-size:12px}.device-form,.device-secret{padding:18px;background:#f5f8fa;border:1px solid #d5e2e8;border-radius:9px;margin:16px 0}.device-secret{background:#fff8e9;border-color:#ead2a3}.device-secret p,.device-form p,.device-pending p{font-size:12px;line-height:1.8;margin:8px 0}.device-secret textarea{overflow-wrap:anywhere;resize:vertical}.device-confirm{display:flex!important;align-items:center;gap:8px}.credential-list{list-style:none;padding:0;margin:16px 0}.credential-list li{display:flex;justify-content:space-between;gap:16px;padding:18px 0;border-top:1px solid #e1e9ed}.credential-list li>div{min-width:0}.credential-list h3{font-size:14px;margin-bottom:8px;overflow-wrap:anywhere}.device-panel button:disabled{opacity:.5;cursor:not-allowed}@media(max-width:620px){.device-panel{padding:16px}.credential-list li{flex-direction:column;gap:0}.device-form,.device-secret{padding:12px}.device-panel button{font-size:12px}.device-heading h2{font-size:18px}}
</style>
