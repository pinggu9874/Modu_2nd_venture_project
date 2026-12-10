<script setup>
import {accountFetch as fetch} from './accountBoundary.js'
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import {list,stage,submit,preservationMessage,storageMessage} from './riskOutbox.js'
const props=defineProps({owner:Number,eventId:String,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['expired','locked'])
const rows=ref([]), detail=ref(null), loading=ref(false), failure=ref(''), saving=ref(false), message=ref('')
const note=ref(''), disposition=ref('reviewing'), baseRevision=ref(0), pending=ref([]), storageError=ref(false)
const offset=ref(0), next=ref(null), selected=ref(''), checked=ref(null)
let alive=true, sequence=0, generation=0, timer, controller
const labels={pending:'확인 대기',reviewing:'확인 중',action_recorded:'조치 내용 기록',dismissed:'후보 제외 기록',candidate:'위험 후보',insufficient:'판단 자료 부족',failed:'처리 실패',not_connected:'모델 미연결'}
const reasons={fixture_only:'시험용 결과',model_not_connected:'실제 AI 미연결',limited_context:'상황 정보 부족',input_unavailable:'사용할 입력 부족',media_not_verified:'미디어 원본 미검증',adapter_failed:'처리기 오류',stale:'오래된 관측',superseded:'더 최근 입력 있음',clock_skew:'기기 시각 확인 필요',source_disabled:'출처 사용 중지',input_missing:'입력 누락',input_error:'입력 오류',unknown_observation_time:'관측 시각 미확인',no_observation:'관측 없음'}
const locked=computed(()=>saving.value)
const pendingHere=computed(()=>pending.value.some(r=>r.corrupt||r.record.event===props.eventId&&r.record.result===selected.value))
const blocked=computed(()=>locked.value||!props.active||!!failure.value||storageError.value||pendingHere.value)
watch(locked,v=>emit('locked',v))
const format=v=>v?new Date(v).toLocaleString('ko-KR',{timeZone:'Asia/Seoul'}):'기록 없음'
async function api(url,options={}){
 const r=await fetch(url,{credentials:'same-origin',cache:'no-store',signal:AbortSignal.timeout(6000),...options,headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)}})
 if(!r.ok){const e=new Error('request');e.status=r.status;throw e}return r.json()
}
const endpoint=()=>`/api/risk/events/${props.eventId}/results/`
async function refresh(){
 if(!props.owner||!props.active||!props.eventId||loading.value||locked.value||!props.online)return
 const seq=++sequence;loading.value=true
 try{
  const list=await api(endpoint()+`?limit=20&offset=${offset.value}`)
  const d=selected.value?await api(endpoint()+selected.value+'/'):null
  if(!alive||seq!==sequence)return
  rows.value=list.results;next.value=list.next_offset;detail.value=d;checked.value=new Date().toISOString();failure.value=''
 }catch(e){if(!alive||seq!==sequence)return;if(e.status===403)emit('expired');else failure.value='결과를 다시 확인하지 못했습니다. 마지막 기록을 표시합니다.'}
 finally{if(alive&&seq===sequence)loading.value=false}
}
async function open(row){
 if(locked.value)return
 sequence++;loading.value=false;selected.value=row.id;detail.value=null;note.value='';message.value='';disposition.value='reviewing'
 await refresh();if(detail.value)baseRevision.value=detail.value.revision
}
async function move(value){if(locked.value)return;sequence++;loading.value=false;offset.value=value;selected.value='';detail.value=null;note.value='';message.value='';await refresh()}
async function save(){
 if(blocked.value||!props.owner||!detail.value||!note.value.trim())return
 const actor=props.owner,url=endpoint()+detail.value.id+'/reviews/',body=JSON.stringify({request_id:crypto.randomUUID(),expected_revision:baseRevision.value,state:disposition.value,note:note.value}),g=generation
 controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),7000)
 saving.value=true;message.value='';let stored=false
 try{
  const r=await stage(actor,url,body);stored=true
  if(!alive||g!==generation||c.signal.aborted)return
  note.value='';disposition.value='reviewing';await loadPending()
  if(!alive||g!==generation||c.signal.aborted)return
  if(!props.online){message.value='연결이 끊겨 메모를 이 브라우저에 보관했습니다. 메모 보관함에서 수신을 대조한 뒤 같은 요청을 보낼 수 있습니다.';return}
  const response=await submit(r,props.csrf,c.signal)
  if(!alive||g!==generation)return
  message.value=response.ok?'확인 내용을 저장하고 원래 메모의 수신을 확인했습니다.':preservationMessage(response.status)
  if(response.ok){const result=await response.json();baseRevision.value=result.review.revision;failure.value=''}
 }catch(e){
  if(!alive||g!==generation)return
  message.value=stored?preservationMessage(e.status):storageMessage(e.code)
 }finally{clearTimeout(t);if(alive&&g===generation){saving.value=false;await loadPending();await refresh()}}
}
async function loadPending(){const g=generation;try{const records=await list(props.owner);if(!alive||g!==generation)return;pending.value=records;storageError.value=false}catch{if(alive&&g===generation)storageError.value=true}}
async function onSettled(e){if(e.detail.actor!==props.owner||e.detail.event!==props.eventId)return;await loadPending();await refresh();if(detail.value&&!note.value)baseRevision.value=detail.value.revision}
function preventLoss(e){if(note.value||saving.value){e.preventDefault();e.returnValue=''}}
function suspend(){generation++;sequence++;controller?.abort();saving.value=false;loading.value=false;emit('locked',false)}
watch(()=>props.active,()=>{suspend();if(props.active){loadPending();refresh()}})
watch(()=>[props.owner,props.eventId],()=>{suspend();rows.value=[];detail.value=null;note.value='';message.value='';pending.value=[];selected.value='';offset.value=0;loadPending();refresh()})
watch(()=>props.online,v=>{if(v)refresh()})
onMounted(()=>{loadPending();refresh();timer=setInterval(()=>{if(!document.hidden)refresh()},5000);window.addEventListener('beforeunload',preventLoss);window.addEventListener('risk-change',loadPending);window.addEventListener('risk-settled',onSettled)})
onUnmounted(()=>{alive=false;suspend();clearInterval(timer);window.removeEventListener('beforeunload',preventLoss);window.removeEventListener('risk-change',loadPending);window.removeEventListener('risk-settled',onSettled)})
</script>

<template>
 <section id="risk-reviews" class="risk-panel" aria-labelledby="risk-title">
  <div class="panel-title"><div><p class="eyebrow">교사 확인</p><h2 id="risk-title">위험 후보와 교사 확인</h2><p class="muted">시험용 후보입니다. 현장 상황을 직접 확인하고 조치를 기록해 주세요. 실제 AI는 연결되지 않았습니다.</p></div><button class="secondary" @click="refresh" :disabled="loading||locked||!online">후보 새로고침</button></div>
  <div class="notice"><p><strong>후보 제외·조치 기록은 학생의 안전을 확정하지 않습니다.</strong> 원래 결과와 교사의 메모를 각각 보존합니다.</p></div>
  <p v-if="!online||failure" role="alert" class="error-text">{{ !online?'연결이 끊겼습니다. 마지막 서버 기록입니다. 작성한 메모는 이 브라우저에 먼저 보관할 수 있습니다.':failure }}</p>
  <p class="muted">목록 마지막 확인 · {{ format(checked) }}</p>
  <p v-if="loading&&!rows.length" role="status">후보를 불러오는 중입니다…</p>
  <div v-else-if="!rows.length&&!failure" class="empty"><h3>저장된 판단 결과가 없습니다</h3><p>위험이 없다는 뜻이 아닙니다. 실제 AI 모델은 아직 연결되지 않았습니다.</p></div>
  <div class="risk-grid">
   <div class="risk-list"><article v-for="row in rows" :key="row.id" :data-result-id="row.id" class="risk-row" :class="{selected:selected===row.id}"><div class="risk-tags"><span class="fixture-tag">{{ row.origin==='fixture'?'시험용 결과':'모델 미연결' }}</span><span class="badge attention">{{ labels[row.review_state] }}</span></div><h3>{{ row.title }}</h3><p>{{ labels[row.state] }} · {{ format(row.created_at) }}</p><button class="detail-button" :disabled="locked" @click="open(row)" :aria-pressed="selected===row.id">근거와 확인 이력</button></article></div>
   <div v-if="detail" class="risk-detail" data-testid="risk-detail">
    <p class="eyebrow">{{ detail.origin==='fixture'?'시험용 결과 · 실제 AI 판단 아님':'실제 AI 미연결' }}</p><h3>{{ detail.title }}</h3><p>{{ detail.explanation }}</p><p><strong>불확실성:</strong> {{ detail.uncertainties.map(x=>reasons[x]||x).join(' · ') }}</p>
    <div v-if="detail.processing" class="evidence-item" data-testid="adapter-run"><h4>입력 연결 실행</h4><p>{{ detail.processing.mode==='fixture'?'명시적으로 선택한 시험 시나리오':'모델 미연결 확인' }} · {{ format(detail.processing.selected_at) }}</p><p v-for="item in detail.processing.selected_inputs" :key="item.source_id">{{ item.device_label }}: {{ item.assessment.reasons.map(x=>reasons[x]||x).join(' · ')||'선택 당시 입력 조건 충족' }}</p><p v-if="!detail.processing.selected_inputs.length">선택된 입력 출처 없음</p></div>
    <h4>판단 근거</h4><p class="muted">생성 당시와 마지막 서버 조회 시점의 상태입니다. 실시간 안전 판정이 아닙니다.</p><p class="muted">근거 상태 조회 · {{ format(detail.evaluated_at) }}</p>
    <p v-if="!detail.evidence.length">연결된 근거 관측이 없습니다.</p>
    <div v-for="e in detail.evidence" :key="e.observation_id" class="evidence-item"><strong>{{ e.at_result.device_label }}</strong><p>관측 · {{ format(e.at_result.observed_at) }}</p><p>생성 당시: {{ e.at_result.assessment.reasons.map(x=>reasons[x]||x).join(' · ')||'입력 조건 충족 (안전 판정 아님)' }}</p><p>조회 당시: {{ e.current.reasons.map(x=>reasons[x]||x).join(' · ')||'입력 조건 충족 (안전 판정 아님)' }}</p><details><summary>근거 기록 ID</summary><code>{{ e.observation_id }}</code></details></div>
    <h4>교사 확인 이력 <span>{{ detail.revision }}건</span></h4><p v-if="!detail.reviews.length">아직 확인 기록이 없습니다.</p><ol class="review-history"><li v-for="r in detail.reviews" :key="r.id"><strong>{{ labels[r.state] }}</strong><small>{{ r.actor }} · {{ format(r.created_at) }}</small><p>{{ r.note }}</p></li></ol>
    <form @submit.prevent="save" class="review-form"><h4>확인 내용 남기기</h4><p class="muted">저장 버튼을 누르면 원래 메모를 이 브라우저에 먼저 보관합니다. 정확한 서버 수신 확인 전에는 자동 삭제하지 않습니다. 버튼을 누르지 않은 초안은 이동 전에 저장해 주세요.</p><label for="review-state">기록 종류</label><select id="review-state" v-model="disposition" :disabled="blocked"><option value="reviewing">{{ ['action_recorded','dismissed'].includes(detail.review_state)?'다시 확인하기':'확인 중 · 메모 추가' }}</option><option v-if="detail.review_state==='reviewing'" value="action_recorded">조치 내용 기록</option><option v-if="detail.review_state==='reviewing'" value="dismissed">후보 제외 사유 기록</option></select><label for="review-note">확인 내용 또는 사유</label><textarea id="review-note" v-model="note" required maxlength="2000" rows="4" :disabled="blocked" placeholder="직접 확인한 내용과 다음 조치를 적어 주세요. 불필요한 개인정보는 적지 않습니다."></textarea><p v-if="pendingHere" role="status">이 후보의 미확인 메모는 교사 메모 보관함에서 원문과 수신을 대조하세요.</p><p v-if="storageError" role="alert">브라우저 보관함을 읽지 못했습니다. 기존 자료를 지우지 말고 저장 공간을 확인하세요.</p><p class="muted">{{ note.length }}/2000 · 저장 후 원문 수정·삭제 불가, 새 메모로 보완</p><p v-if="message" role="status" class="review-message">{{ message }}</p><button class="primary" :disabled="blocked||!note.trim()">{{ saving?'보관·수신 확인 중…':online?'확인 내용 저장':'메모를 이 브라우저에 보관' }}</button></form>
   </div>
   <div v-else-if="rows.length" class="risk-placeholder"><p>후보를 선택하면 근거와 확인 이력을 볼 수 있습니다.</p></div>
  </div>
  <div class="risk-pagination" v-if="offset||next!==null"><button class="secondary" :disabled="offset===0||locked||loading" @click="move(Math.max(0,offset-20))">이전 후보</button><span>{{ Math.floor(offset/20)+1 }}쪽</span><button class="secondary" :disabled="next===null||locked||loading" @click="move(next)">다음 후보</button></div>
 </section>
</template>

<style scoped>
.risk-panel{margin-top:28px;background:#fff;border:1px solid #dbe4e6;border-radius:16px;padding:24px}.risk-grid{display:grid;grid-template-columns:minmax(200px,.8fr) minmax(0,1.4fr);gap:22px;margin-top:20px}.risk-row{padding:18px;border:1px solid #dbe4e6;border-radius:12px;margin-bottom:12px;overflow-wrap:anywhere}.risk-row.selected{border-color:#087e78;background:#f1faf8}.risk-row h3{margin:12px 0 8px}.risk-tags{display:flex;flex-wrap:wrap;gap:8px}.risk-detail{min-width:0;background:#f7fafb;border-radius:12px;padding:24px;overflow-wrap:anywhere}.risk-detail h4{margin:24px 0 12px}.risk-detail p{line-height:1.65;white-space:pre-wrap}.risk-detail code{font-size:12px}.evidence-item{border-left:3px solid #94b5b1;padding:12px 16px;background:white;margin:12px 0}.evidence-item p{font-size:13px;margin:5px 0}.review-history{padding-left:22px}.review-history li{padding:12px 0;border-bottom:1px solid #dbe4e6}.review-history small{display:block;margin-top:6px;color:#60727c}.review-form label{display:block;margin:14px 0 8px;font-weight:600}.review-form select,.review-form textarea{width:100%;font:inherit;padding:12px;border:1px solid #b7c9cc;border-radius:8px;box-sizing:border-box;background:white}.review-form textarea{resize:vertical;min-height:110px}.review-message{padding:12px;background:#e6f2f0;border-radius:8px}.risk-pagination{display:flex;align-items:center;justify-content:center;gap:16px;margin-top:20px}.risk-placeholder{padding:24px;color:#60727c}.risk-panel .panel-title{gap:16px;flex-wrap:wrap}.risk-panel button:disabled{opacity:.55;cursor:not-allowed}@media(max-width:850px){.risk-grid{grid-template-columns:1fr}.risk-panel{padding:16px}.risk-detail{padding:16px}.risk-panel .panel-title{padding:0}.risk-panel .notice{padding:12px}}
</style>
