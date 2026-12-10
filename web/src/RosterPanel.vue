<script setup>
import {ref,computed,watch,onUnmounted} from 'vue'
import {durableFetch,preservationMessage} from './workflowOutbox.js'
const props=defineProps({owner:Number,state:Object,csrf:String,online:Boolean,active:Boolean,blocked:Boolean})
const emit=defineEmits(['lock','refresh','denied'])
const targetId=ref(''),memberId=ref(''),disposition=ref('absent'),reason=ref(''),verified=ref(false),future=ref(false),busy=ref(false),pending=ref(null),message=ref('')
const labels={expected:'참가 예정',late:'지각 · 도착 대기',absent:'결석',departed:'조기 귀가',removed:'이번 회차 제외'}
const round=computed(()=>props.state.round),teacher=computed(()=>props.state.role==='teacher')
const eligible=computed(()=>(props.state.eligible_members||[]).filter(m=>!round.value?.targets.some(t=>t.member_id===m.id&&t.disposition!=='removed'&&!(m.attendance_review_required&&['absent','departed'].includes(t.disposition)))))
// A direct check attests to one actor, student, revision, and proposed change.
// Synchronous invalidation also closes change + click in the same event loop.
const verificationContext=computed(()=>JSON.stringify([props.owner,props.state.event_id,round.value?.id,round.value?.status,props.state.revision,props.state.role,props.active,targetId.value,memberId.value,disposition.value,future.value,reason.value]))
const verifiedContext=ref(null)
watch(verified,value=>{verifiedContext.value=value?verificationContext.value:null},{flush:'sync'})
watch(verificationContext,()=>{verified.value=false;verifiedContext.value=null},{flush:'sync'})
watch(targetId,value=>{if(value)memberId.value=''},{flush:'sync'})
watch(memberId,value=>{if(value)targetId.value=''},{flush:'sync'})
const disabled=computed(()=>busy.value||!!pending.value||props.blocked||!props.online||!props.active||!teacher.value||!reason.value.trim()||!verified.value||verifiedContext.value!==verificationContext.value)
let generation=0,controller
const errors={revision_conflict:'다른 기록이 먼저 변경되었습니다. 최신 명단을 확인하고 다시 선택하세요.',request_reused:'요청 번호 충돌입니다. 화면을 다시 열어 주세요.',unresolved_help:'도움 요청이 남아 있어 제외할 수 없습니다. 먼저 학생에게 연락해 처리하세요.',subsequent_change:'후속 기록이 있어 되돌릴 수 없습니다. 새 정정으로 기록하세요.',round_closed:'이미 집합이 종료되었습니다. 완료 후 정정으로 기록하세요.',already_recorded:'이미 같은 상태입니다.',already_reversed:'이미 되돌린 기록입니다.',use_closed_correction:'완료 당시 기록은 되돌리지 않습니다. 완료 후 정정을 사용하세요.',historical_future_forbidden:'새 집합이 있어 과거 정정으로 현재 명단을 변경할 수 없습니다.',already_in_round:'이미 이번 회차에 포함되어 있습니다.',roster_size:'한 회차는 최대 100명입니다.'}
function reset(){generation++;controller?.abort();busy.value=false;pending.value=null;emit('lock',false);targetId.value='';memberId.value='';reason.value='';verified.value=false;future.value=false;message.value=''}
watch(()=>`${props.owner}/${props.state.event_id}/${round.value?.id}/${props.active}`,reset,{flush:'sync'})
function canUndo(h){return !!targetId.value&&String(h.target_id)===String(targetId.value)&&h.round_id===round.value?.id&&!h.reversed&&!h.reverses}
async function act(action,extra={}){
 if(disabled.value)return
 if(action==='undo_change'&&!props.state.roster_changes.results.some(h=>h.id===extra.change_id&&canUndo(h)))return
 if(action==='include_member'&&(!memberId.value||Number(memberId.value)!==extra.member_id))return
 if(['set_attendance','correct_closed','exclude_inactive'].includes(action)&&(!targetId.value||targetId.value!==extra.target_id))return
 pending.value={action,request_id:crypto.randomUUID(),expected_revision:props.state.revision,round_id:round.value.id,reason:reason.value,verified:true,...extra}
 emit('lock',true);await send()
}
async function send(){
 if(!pending.value||busy.value||!props.online||!props.active)return
 const g=++generation,event=props.state.event_id,body=JSON.stringify(pending.value);busy.value=true;message.value='저장 결과 확인 중';controller=new AbortController();const c=controller,timer=setTimeout(()=>c.abort(),6000)
 try{
  const r=await durableFetch(props.owner,`/api/gather/events/${event}/roster/actions/`,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf},body,signal:c.signal})
  let d={};try{d=await r.json()}catch{}
  if(g!==generation)return
  if(!r.ok){message.value=preservationMessage(r.status)}else{pending.value=null;verified.value=false;message.value='정정 이력을 서버에 저장했습니다. 현장 확인은 별도로 진행하세요.'}
 }catch(e){if(g===generation&&e.local){pending.value=null;message.value='브라우저 보관함을 확인해 주세요. 이번 전송은 시작하지 않았습니다.'}else if(g===generation)message.value=preservationMessage(e.status)}
 finally{clearTimeout(timer);if(g===generation){busy.value=false;if(!pending.value){emit('lock',false);emit('refresh')}}}
}
function recovered(e){if(e.detail?.owner!==props.owner||pending.value&&e.detail?.key!==`${props.owner}:${pending.value.request_id}`)return;reset();emit('refresh')}
window.addEventListener('workflow-settled',recovered)
onUnmounted(()=>{window.removeEventListener('workflow-settled',recovered);reset()})
</script>

<template>
 <section v-if="round" class="roster-panel" data-testid="roster-panel">
  <h2>참가 상태와 명단 정정</h2>
  <p>결석하거나 먼저 귀가한 학생은 집합 인원에서 제외합니다. 늦게 온 학생은 도착한 뒤 직접 확인해 주세요.</p>
  <p v-if="round.review_required" role="alert" class="notice">완료 후 정정이 있습니다. 위 명단은 완료 당시 기록이며 정정 내용은 아래 이력에서 확인하세요. {{teacher?(state.activity_started_at?'이미 시작한 행사입니다. 다음 새 집합에서 다시 확인하세요.':'새 집합에서 다시 확인한 뒤 체험학습을 시작하세요.'):'교사의 새 집합 안내를 기다려 주세요.'}}</p>
  <details v-if="teacher&&round.completion_snapshot"><summary>완료 당시 명단 보기</summary><p v-if="round.completion_snapshot.origin">이전 버전 기록을 이전 시점에 보존한 자료입니다. 완료 순간의 원본 스냅샷은 아닙니다.</p><ul><li v-for="t in round.completion_snapshot.targets" :key="t.id">{{t.display_name}} · {{labels[t.disposition]}} · {{t.confirmed_at?'직접 확인됨':'현장 확인 없음'}}</li></ul></details>
  <template v-if="teacher&&['open','completed'].includes(round.status)">
   <label>정정할 학생<select data-testid="roster-target" v-model="targetId" :disabled="busy||!!pending"><option value="">학생 선택</option><option v-for="t in round.targets" :value="t.id" :key="t.id">{{t.display_name}} · {{labels[t.disposition]}}</option></select></label>
   <label>참가 상태<select data-testid="roster-status" v-model="disposition" :disabled="busy||!!pending"><option v-for="d in ['expected','late','absent','departed']" :key="d" :value="d">{{labels[d]}}</option></select></label>
   <label>정정 사유<input data-testid="roster-reason" v-model="reason" maxlength="300" :disabled="busy||!!pending" placeholder="확인한 사실과 변경 사유를 기록하세요"></label>
   <label class="check"><input data-testid="roster-verified" type="checkbox" v-model="verified" :disabled="busy||!!pending"> 교사가 선택한 학생과 변경 내용을 직접 확인했어요</label>
   <p>학생·참가 상태·사유가 바뀌거나 최신 명단이 갱신되면 직접 확인 체크를 다시 해야 합니다.</p>
   <label v-if="round.status==='completed'" class="check"><input type="checkbox" v-model="future" :disabled="busy||!!pending" data-testid="roster-future"> 다음 집합 명단의 참가 상태에도 반영</label>
   <button class="primary" data-testid="roster-save" :disabled="disabled||!targetId" @click="act(round.status==='open'?'set_attendance':'correct_closed',{target_id:targetId,disposition,...(round.status==='completed'?{apply_future:future}:{})})">{{round.status==='open'?'참가 상태 저장':'완료 후 정정 추가'}}</button>
   <button v-if="round.status==='open'&&state.roster_mismatch?.invalid_targets.some(m=>m.target_id===targetId)" class="secondary" data-testid="exclude-inactive" :disabled="disabled||!targetId" @click="act('exclude_inactive',{target_id:targetId})">참가 권한 변경 학생을 이번 회차에서 제외</button>
   <div v-if="round.status==='open'" class="include"><label>중도 합류 · 대면 승인된 학생<select data-testid="roster-member" v-model="memberId" :disabled="busy||!!pending"><option value="">학생 선택</option><option v-for="m in eligible" :key="m.id" :value="m.id">{{m.display_name}}</option></select></label><button class="secondary" data-testid="roster-include" :disabled="disabled||!memberId" @click="act('include_member',{member_id:Number(memberId)})">이번 집합에 추가</button><p>참가 QR의 교사 대면 승인 후 추가할 수 있습니다. 추가만으로 현장 확인되지는 않습니다.</p></div>
  </template>
  <p v-if="message" role="status">{{message}}</p><button v-if="pending" class="secondary" data-testid="roster-retry" :disabled="busy||!online||!active" @click="send">정정 같은 요청 재확인</button>
  <h3>정정 이력</h3><p v-if="!state.roster_changes.results.length">아직 정정 기록이 없습니다.</p>
  <ol><li v-for="h in state.roster_changes.results" :key="h.id"><strong>{{h.display_name}}</strong> · {{labels[h.before_disposition]||'회차에 없음'}} → {{labels[h.after_disposition]}}<br>{{h.reason}} · {{new Date(h.created_at).toLocaleString('ko-KR')}} <span v-if="h.reversed">(되돌림 기록 있음)</span><span v-if="h.reverses">(이전 정정 되돌림)</span><button v-if="teacher&&h.round_id===round.id&&!h.reversed&&!h.reverses" class="text-button" :data-undo="h.id" :disabled="disabled||!canUndo(h)" @click="act('undo_change',{change_id:h.id})">이 정정 되돌리기</button></li></ol>
  <p v-if="state.roster_changes.truncated">최근 100개 이력만 표시합니다.</p><p v-if="teacher">되돌릴 학생을 위에서 선택하고 사유와 사실 확인을 다시 입력하세요. 후속 기록이 있으면 새 정정으로 남기세요. 직접 확인 기록은 자동으로 복원하지 않습니다.</p>
 </section>
</template>
<style scoped>
.roster-panel{padding:24px;border:1px solid #c9dcd4;border-radius:18px;background:#f6faf8;margin:24px 0;overflow-wrap:anywhere}.roster-panel label{display:block;margin:14px 0}.roster-panel select,.roster-panel input:not([type=checkbox]){display:block;width:100%;max-width:100%;padding:10px;border:1px solid #9fb9ac;border-radius:8px;font:inherit;background:white}.check input{width:auto}.roster-panel li{margin:14px 0;line-height:1.7}.roster-panel button:disabled{opacity:.5}.include{margin-top:24px;border-top:1px solid #c9dcd4}.roster-panel p{line-height:1.7}@media(max-width:600px){.roster-panel{padding:16px}}
</style>
