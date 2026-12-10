<script setup>
import {accountFetch as fetch} from './accountBoundary.js'
import {ref,computed,onMounted,onUnmounted,watch} from 'vue'
import RosterPanel from './RosterPanel.vue'
import HistoryPanel from './HistoryPanel.vue'
const rosterLocked=ref(false),endVerified=ref(false),correctionMember=ref(''),correctionDisposition=ref('absent'),correctionReason=ref('')
const closureLabels={not_started:'행사를 먼저 시작하세요.',round_open:'열린 집합을 먼저 완료하세요.',unresolved_help:'미해결 도움 요청을 처리하세요.',unresolved_operations:'SOS·교사 확인 화면에서 미해결 사건을 먼저 직접 확인하고 처리하세요.',final_gather_required:'마지막 집합을 완료하세요.',recheck_required:'정정 후 새 집합에서 다시 확인하세요.',roster_mismatch:'명단 불일치를 해결하고 새 집합을 확인하세요.'}
const labels={expected:'참가 예정',late:'지각 · 도착 대기',absent:'결석',departed:'조기 귀가',removed:'이번 회차 제외'}
import {durableFetch,preservationMessage} from './workflowOutbox.js'
const props=defineProps({csrf:String,online:Boolean,active:Boolean,owner:Number,blocked:Boolean})
const events=ref([]),eventId=ref(''),state=ref(null),busy=ref(false),loadingEvents=ref(false),error=ref(''),notice=ref(''),pending=ref(null),truncated=ref(false)
const place=ref('정문 옆 집합 장소'),instruction=ref('정문 옆 집합 장소로 와주세요. 이동이 어렵거나 도움이 필요하면 알려주세요.'),reason=ref(''),prepared=ref(false)
const round=computed(()=>state.value?.round),teacher=computed(()=>state.value?.role==='teacher')
function attentionRank(target) {
 if (target.help_open) return 0
 if (['expected','late'].includes(target.disposition) && !target.confirmed_at) return target.acknowledged_at ? 2 : 1
 return 3
}
const teacherTargets=computed(()=>[...(round.value?.targets || [])].sort((a,b)=>attentionRank(a)-attentionRank(b)))
const disabled=computed(()=>props.blocked||busy.value||loadingEvents.value||rosterLocked.value||!!pending.value||!props.online||!props.active||!state.value)
let generation=0,controller,timer
watch(()=>round.value?.id,()=>{prepared.value=false})
watch(()=>state.value?.event_id,()=>{endVerified.value=false;correctionMember.value='';correctionReason.value=''})
const messages={event_closed:'이미 종료된 행사입니다. 운영 결과를 확인해 주세요.',event_not_closed:'행사 종료 후 정정할 수 있습니다.',...closureLabels,storage_unavailable:'브라우저 저장 공간을 사용할 수 없어 전송하지 않았습니다.',storage_full:'보관함 용량이 가득 차 전송하지 않았습니다.',pending_exists:'미확인 요청을 위 보관함에서 먼저 확인해 주세요.',roster_mismatch:'참가 권한이 바뀐 학생을 확인하고 명단을 정리해 주세요.',revision_conflict:'다른 응답으로 상태가 바뀌었습니다. 최신 기록을 확인한 뒤 다시 눌러 주세요.',request_reused:'요청 번호가 다른 내용에 사용되었습니다. 화면을 새로 열어 주세요.',round_closed:'이미 종료된 집합 회차입니다. 최신 안내를 확인해 주세요.',not_all_confirmed:'교사가 모든 학생을 직접 확인해야 집합을 완료할 수 있습니다.',unresolved_help:'미해결 도움 요청을 먼저 확인하고 처리해 주세요.',round_open:'진행 중인 집합이 있습니다.',roster_size:'활성 학생 명단이 1~100명이어야 합니다. 담당자에게 명단 등록을 요청하세요.',gather_first:'집합을 먼저 완료해 주세요.',already_started:'이미 체험학습을 시작했습니다.',already_acknowledged:'이미 안내를 확인했습니다.',already_confirmed:'이미 직접 확인된 학생입니다.',help_already_open:'이미 도움 요청을 보냈습니다.'}
function time(s){return s?new Date(s).toLocaleTimeString('ko-KR'):'아직 없음'}
async function api(url,options={}){const r=await (options.method==='POST'?(u,o)=>durableFetch(props.owner,u,o):fetch)(url,{credentials:'same-origin',cache:'no-store',...options,headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)}});let d;try{d=await r.json()}catch{d={}}if(!r.ok){const e=new Error('API');e.status=r.status;e.code=d.code;throw e}return d}
function invalidate(){generation++;controller?.abort();busy.value=false;loadingEvents.value=false}
async function refresh(){
 if(!eventId.value||!props.active||!props.online||busy.value||loadingEvents.value||rosterLocked.value)return
 const g=++generation,id=eventId.value;controller?.abort();controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),6000);busy.value=true
 try{const s=await api(`/api/gather/events/${id}/`,{signal:c.signal});if(g!==generation||id!==eventId.value)return;state.value=s;error.value=''}
 catch(e){if(g!==generation)return;if([401,403,404].includes(e.status)){state.value=null;pending.value=null;error.value='이 행사에 접근할 권한이 없습니다. 다시 로그인하거나 담당자에게 확인하세요.'}else error.value='최신 상태를 확인하지 못했습니다. 이전 기록을 현재 상태로 판단하지 마세요.'}
 finally{clearTimeout(t);if(g===generation)busy.value=false}
}
async function choose(){invalidate();state.value=null;pending.value=null;notice.value='';error.value='';await refresh()}
async function load(){
 if(!props.active||!props.online||busy.value||loadingEvents.value||rosterLocked.value||pending.value)return
 const g=++generation;loadingEvents.value=true
 try{const d=await api('/api/gather/events/',{signal:AbortSignal.timeout(6000)});if(g!==generation)return;events.value=d.results;truncated.value=d.truncated;if(!events.value.some(e=>e.id===eventId.value)){eventId.value=events.value[0]?.id||'';state.value=null}}
 catch(e){if(g===generation){if([401,403].includes(e.status)){state.value=null;events.value=[];pending.value=null}error.value='참여 행사 목록을 불러오지 못했습니다. 다시 로그인하거나 연결을 확인해 주세요.'}return}
 finally{if(g===generation)loadingEvents.value=false}
 if(g===generation)await refresh()
}
async function act(action,extra={}){
 if(disabled.value||error.value||(state.value.ended_at&&action!=='correct_event'))return
 pending.value={action,request_id:crypto.randomUUID(),expected_revision:state.value.revision,...extra}
 await send()
}
async function send(){
 if(!pending.value||busy.value||!props.online||!props.active)return
 const g=++generation,id=eventId.value,body=JSON.stringify(pending.value);controller?.abort();controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),6000);busy.value=true;error.value='';notice.value=''
 try{await api(`/api/gather/events/${id}/actions/`,{method:'POST',body,signal:c.signal});if(g!==generation||id!==eventId.value)return;pending.value=null;notice.value='서버에 기록했습니다. 최신 상태를 확인합니다.'}
 catch(e){if(g!==generation)return;if(e.local){pending.value=null;notice.value=messages[e.code]||'브라우저 보관함을 확인하세요. 이번 전송은 시작하지 않았습니다.'}else{if([401,403,404].includes(e.status))state.value=null;error.value=(e.code==='revision_conflict'?'집합 정보가 갱신되었습니다. 최신 기록과 이전 요청의 수신 여부를 확인해 주세요. ':'')+preservationMessage(e.status)}}
 finally{clearTimeout(t);if(g===generation){busy.value=false;if(!pending.value&&state.value)await refresh()}}
}
function roundAction(action,extra={}){act(action,{round_id:round.value.id,...extra})}
watch(()=>props.active,v=>{invalidate();if(v)load()})
watch(()=>props.online,v=>{if(v&&!pending.value)refresh()})
onMounted(()=>{load();timer=setInterval(()=>{if(!document.hidden&&!pending.value)refresh()},4000)})
function recovered(e){const p=pending.value;const id=p?.request_id||p?.body?.request_id;if(id&&e.detail?.key!==`${props.owner}:${id}`)return;invalidate();pending.value=null;error.value='';notice.value='保管 요청 확인 후 최신 상태를 불러옵니다.'.replace('保管','보관');if(props.active)load()}
window.addEventListener('workflow-settled',recovered)
onUnmounted(()=>{window.removeEventListener('workflow-settled',recovered);invalidate();clearInterval(timer)})
</script>

<template>
 <section class="gather" aria-labelledby="gather-title">
  <div class="page-heading"><div><p class="eyebrow" data-version="0.39">현장 집합</p><h1 id="gather-title">안내와 집합 확인</h1><p class="muted">안내를 읽은 것과 현장에 모인 것을 따로 확인합니다.</p></div><span class="badge available">{{teacher?'교사 화면':state?'학생 화면':'참여 행사 확인'}}</span></div>
  <p v-if="loadingEvents" role="status">집합 최신 정보를 확인하고 있습니다. 완료될 때까지 확인 버튼을 잠시 사용할 수 없습니다.</p>
  <div class="event-bar"><label>참여 행사<select data-testid="gather-event" v-model="eventId" @change="choose" :disabled="busy||loadingEvents||rosterLocked||!!pending||!active"><option v-if="!events.length" value="">참여 행사 없음</option><option v-for="e in events" :key="e.id" :value="e.id">{{e.name}} · {{e.role==='teacher'?'교사':'학생'}}</option></select></label><button class="secondary" @click="load" :disabled="busy||loadingEvents||rosterLocked||!!pending||!active">집합 새로고침</button></div>
  <p v-if="truncated">최근 참여 행사 100개를 표시합니다.</p>
  <p v-if="!online" class="connection-banner" role="alert">오프라인입니다. 아래 내용은 마지막 기록이며, 응답은 아직 전송할 수 없습니다.</p>
  <p v-if="error" class="connection-banner" role="alert">{{error}}</p><p v-if="notice" class="notice" role="status">{{notice}}</p>
  <div v-if="pending" class="notice"><p>서버 결과 확인 대기 · {{pending.action}}<br>응답이 늦어도 새 요청을 만들지 않습니다.</p><button class="secondary" @click="send" :disabled="busy||!online||!active">같은 요청 재확인</button></div>
  <template v-if="state">
   <section class="gather-card" data-testid="event-closure">
    <h2>{{state.ended_at?'행사 운영 결과':'행사 종료 확인'}}</h2>
    <p v-if="state.ended_at" role="status">행사 종료 · {{time(state.ended_at)}}. 일반 안내·참가·집합 변경은 마감되었습니다.</p>
    <p>이 기록은 Android 센서·마이크 수집 중단 확인이 아닙니다. 실제 기기 중단 검증은 집에서 진행합니다.</p>
    <template v-if="teacher">
     <template v-if="!state.ended_at">
      <p v-for="b in state.closure.blockers" :key="b">{{closureLabels[b]||b}}</p>
      <label><input type="checkbox" v-model="endVerified" :disabled="disabled"> 최종 인원과 도움 처리, 현장 종료를 직접 확인했습니다.</label>
      <button class="primary" data-testid="end-event" :disabled="disabled||!!error||!endVerified||!!state.closure.blockers.length" @click="act('end_event',{verified:true})">행사 종료 확정</button>
     </template>
     <template v-else>
      <p>종료 담당자 ID {{state.closure.original.ended_by}} · 집합 {{state.closure.original.rounds}}회 / 완료 {{state.closure.original.completed_rounds}}회 · 집합 중 도움 요청 {{state.closure.original.help_requests}}건 / 집합 도움 처리 {{state.closure.original.help_resolutions}}건 · 명단 정정 {{state.closure.original.roster_corrections}}건</p>
      <h3>종료 당시 원본</h3><ul><li v-for="m in state.closure.original.members" :key="m.member_id">{{m.display_name}} · {{labels[m.disposition]}} · {{m.active?'참가 권한 활성':'참가 권한 철회'}}</li></ul>
      <h3>정정 반영 결과</h3><ul data-testid="corrected-members"><li v-for="m in state.closure.corrected_members" :key="m.member_id">{{m.display_name}} · {{labels[m.disposition]}}</li></ul>
      <p>참가 예정·지각은 출석 원장의 상태입니다. 실제 직접 확인 인원은 아래 최종 집합 기록에서 별도로 확인하세요.</p>
      <label>정정할 학생<select v-model="correctionMember" :disabled="disabled"><option value="">학생 선택</option><option v-for="m in state.closure.original.members" :key="m.member_id" :value="m.member_id">{{m.display_name}}</option></select></label>
      <label>정정 상태<select v-model="correctionDisposition" :disabled="disabled"><option v-for="d in ['expected','late','absent','departed']" :value="d">{{labels[d]}}</option></select></label>
      <label>직접 확인한 정정 사유<input v-model="correctionReason" maxlength="300" :disabled="disabled"></label>
      <button class="secondary" data-testid="correct-event" :disabled="disabled||!!error||!correctionMember||!correctionReason.trim()" @click="act('correct_event',{member_id:Number(correctionMember),disposition:correctionDisposition,reason:correctionReason,verified:true})">사유와 함께 결과 정정 기록</button>
      <p>종료 원본·집합·참가 권한은 바뀌지 않습니다. 정정을 취소하려면 이전 상태로 다시 정정하고 사유를 남기세요.</p>
      <ul><li v-for="c in state.closure.corrections" :key="c.request_id">{{time(c.at)}} · 담당자 {{c.actor_id}} · {{labels[c.before.disposition]}} → {{labels[c.after]}} · {{c.reason}}</li></ul>
      <p v-if="state.closure.corrections_truncated">최근 100건 표시. 전체 기록은 집합 이력의 감사 기록에서 확인하세요.</p>
     </template>
    </template>
   </section>
   <div class="notice">{{state.ended_at?'행사 종료됨 · '+time(state.ended_at):state.activity_started_at?'체험학습 시작됨 · '+time(state.activity_started_at):'체험학습 시작 전'}} · 서버 상태 버전 {{state.revision}}<br>위치·접속·안내 확인만으로 집합을 완료하지 않습니다.</div>
   <div v-if="teacher&&state.roster_mismatch?.invalid_targets.length" class="connection-banner" role="alert" data-testid="roster-mismatch"><strong>참가 권한·재참가 상태와 집합 명단을 확인해야 합니다.</strong><p v-for="m in state.roster_mismatch.invalid_targets" :key="m.target_id">{{m.display_name}} · {{m.code==='participation_recheck_required'?'재참가 상태 재확인 필요':'참가 철회 또는 계정 상태 변경'}}</p><p>집합 완료·행사 시작을 보류합니다. 재참가 학생은 현재 상태를 다시 확인하세요. 귀가·결석 상태에서 다시 참여하면 아래 명단에 포함한 뒤 직접 확인하고, 계속 결석·귀가이면 사유를 기록하세요. 권한 철회 학생은 제외 사유를 남기세요. 완료된 회차는 보존되므로 새 회차에서 다시 확인하세요.</p></div>
   <p v-if="teacher&&state.roster_mismatch?.not_in_round.length" class="notice" data-testid="missing-roster-guidance">참가 승인 후 이번 회차에 아직 포함되지 않은 학생 {{state.roster_mismatch.not_in_round.map(m=>m.display_name).join(', ')}} · {{round?.status==='open'?'아래 명단 정정에서 직접 추가한 뒤 현장에서 확인하세요.':'완료된 회차는 보존합니다. 새 회차 집합을 만들어 신규 승인 학생을 포함한 인원을 직접 확인하고 집합을 완료해야 체험학습을 시작할 수 있습니다.'}}</p>
   <section v-if="teacher&&!state.ended_at&&(!round||round.status!=='open')" class="gather-card">
    <h2>{{round?'새 집합 안내':'첫 집합 안내'}}</h2><p>등록된 활성 학생 명단과 현재 참가 상태로 이번 회차를 만듭니다. 중도 합류는 대면 승인 후 명단 정정에서 추가하세요. 이전 도움 요청을 먼저 처리해야 새 회차를 만들 수 있습니다.</p>
    <label>집합 장소<input v-model="place" maxlength="120" :disabled="disabled"></label><label>학생에게 전달할 안내<textarea v-model="instruction" maxlength="500" :disabled="disabled"></textarea></label>
    <button class="primary" @click="act('create',{place,instruction})" :disabled="disabled||!!error||!place.trim()||!instruction.trim()||!!round?.targets.some(t=>t.help_open)">{{round?'새 회차 안내 보내기':'집합 안내 보내기'}}</button>
   </section>
   <section v-if="round" class="gather-card" data-testid="gather-round">
    <p class="eyebrow">{{round.number}}번째 집합 · {{({open:'진행 중',completed:'집합 완료',cancelled:'취소됨'})[round.status]}}</p><h2>{{round.place}}</h2><p class="gather-instruction">{{round.instruction}}</p>
    <template v-if="!teacher">
     <div v-for="t in round.targets" :key="t.id"><p>내 참가 상태: {{labels[t.disposition]}}</p><p>내 안내 확인: {{t.acknowledged_at?'확인함 · '+time(t.acknowledged_at):'미확인'}}</p><p>교사 직접 확인: {{t.attendance_review_required?'재참가 · 다시 확인 대기':t.confirmed_at?'확인됨':'대기 중'}}</p><p v-if="t.help_open" class="error-text">도움 요청 전달됨 · 교사 처리 대기</p>
      <div class="gather-actions"><button class="primary" @click="roundAction('ack')" :disabled="!!state.ended_at||disabled||!!error||round.status!=='open'||!!t.acknowledged_at">안내 확인했어요</button><button class="secondary" @click="roundAction('help')" :disabled="!!state.ended_at||disabled||!!error||round.status!=='open'||t.help_open">도움 요청</button></div>
     </div><p class="muted">교사가 직접 확인해야 집합 인원에 포함됩니다. 이 화면은 실시간 음성 연결이나 긴급 신고 기능이 아닙니다.</p>
    </template>
    <template v-else>
     <div class="gather-counts"><strong>직접 확인 {{round.counts.confirmed}} / {{round.counts.required}}명</strong><span>결석 {{round.counts.absent}}명 · 조기 귀가 {{round.counts.departed}}명 · 지각 {{round.counts.late}}명 · 회차 제외 {{round.counts.removed}}명</span><span>안내 미확인 {{round.targets.filter(t=>!t.acknowledged_at).length}}명</span><span>도움 요청 {{round.targets.filter(t=>t.help_open).length}}명</span></div>
     <p class="muted">도움 요청과 미응답 학생부터 표시합니다.</p><ul class="gather-roster"><li v-for="t in teacherTargets" :key="t.id" :data-target="t.id"><div><strong>{{t.display_name}}</strong> · {{labels[t.disposition]}}<p>{{t.acknowledged_at?'안내 확인':'안내 미확인'}} · {{t.attendance_review_required?'재참가 · 현재 상태 재확인 필요':t.confirmed_at?'직접 확인 '+time(t.confirmed_at):'현장 확인 대기'}}</p><span v-if="t.help_open" class="badge attention">도움 요청 미해결</span></div><div class="gather-actions"><button class="secondary" @click="roundAction(t.confirmed_at&&!t.attendance_review_required?'undo':'confirm',{target_id:t.id,...(t.confirmed_at&&!t.attendance_review_required?{reason}:{})})" :disabled="!!state.ended_at||disabled||!!error||round.status!=='open'||!['expected','late'].includes(t.disposition)||(!!t.confirmed_at&&!t.attendance_review_required&&!reason.trim())">{{t.confirmed_at&&!t.attendance_review_required?'확인 취소':'직접 확인'}}</button><button v-if="t.help_open" class="secondary" @click="roundAction('resolve_help',{target_id:t.id,reason})" :disabled="disabled||!!error||!['open','completed'].includes(round.status)||!reason.trim()">도움 처리 완료</button></div></li></ul>
     <label v-if="round.status==='open'||round.targets.some(t=>t.help_open)">도움 처리·확인 취소·회차 취소 사유<input v-model="reason" maxlength="300" placeholder="실제로 조치한 내용 또는 정정 사유" :disabled="disabled"></label>
     <div v-if="round.status==='open'" class="gather-actions"><button class="primary" data-testid="complete" @click="roundAction('complete')" :disabled="disabled||!!error||!round.can_complete">집합 완료</button><button class="text-button" @click="roundAction('cancel',{reason})" :disabled="disabled||!!error||!reason.trim()||round.targets.some(t=>t.help_open)">회차 취소</button></div><p v-if="round.status==='open'" class="muted">참가 예정·지각 학생을 모두 직접 확인하면 집합 완료할 수 있습니다. 전원이 제외된 명단은 완료할 수 없습니다. 도움 요청은 별도 처리하며, 미해결이면 체험학습을 시작할 수 없습니다.</p>
     <div v-if="round.status==='completed'&&!state.activity_started_at&&!state.ended_at"><label><input type="checkbox" v-model="prepared" style="width:auto;display:inline" :disabled="disabled"> 기기와 현장 운영 준비를 직접 확인했어요</label><button class="primary" @click="act('start',{preparation_confirmed:true})" :disabled="disabled||!!error||!prepared||round.review_required||!!state.roster_mismatch?.invalid_targets.length||!!state.roster_mismatch?.not_in_round.length||round.targets.some(t=>t.help_open)">체험학습 시작</button><p class="muted">기기 준비 자동 검증은 아직 연결되지 않았습니다. 미해결 도움 요청을 처리한 뒤 시작하세요.</p></div>
    </template>
   </section><HistoryPanel v-if="teacher" :event-id="state.event_id" :owner="owner" :csrf="csrf" :active="active"/><RosterPanel v-if="round&&!state.ended_at" :owner="owner" :state="state" :csrf="csrf" :online="online" :active="active" :blocked="blocked||busy||loadingEvents||!!pending||!!error" @lock="rosterLocked=$event" @refresh="refresh" @denied="state=null;error='권한이 없거나 세션이 만료되었습니다.'"/><div v-else-if="!teacher" class="gather-card"><h2>내 집합 안내를 기다리고 있어요</h2><p>교사가 이번 회차의 대상으로 지정한 안내만 표시됩니다.</p></div>
  </template><div v-else-if="!error" class="empty">담당자가 등록한 참여 행사가 있어야 안내를 확인할 수 있습니다.</div>
  <p class="muted">서버 저장 기반 웹 시제품 · 약 4초마다 확인 · 실제 푸시·진동·소리·Android 연결은 후속 검증입니다.</p>
 </section>
</template>

<style scoped>
.gather-card{background:white;border:1px solid #dae3df;border-radius:18px;padding:24px;margin:20px 0}.gather-card label{display:block;margin:16px 0}.gather-card input:not([type=checkbox]),.gather select{min-height:44px;border:1px solid #baccc4;border-radius:8px;padding:8px;font:inherit;background:white}.gather-card input,.gather-card textarea{display:block;width:100%;margin-top:8px}.gather-card textarea{min-height:100px;padding:12px;border:1px solid #baccc4;border-radius:10px;font:inherit}.gather-instruction{font-size:1.2rem;line-height:1.7;white-space:pre-wrap;overflow-wrap:anywhere}.gather-roster{padding:0;list-style:none}.gather-roster li{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:18px 0;border-bottom:1px solid #e7eeeb}.gather-roster p{margin:6px 0;color:#53665c}.gather-actions,.gather-counts{display:flex;gap:12px;flex-wrap:wrap;align-items:center}.gather-counts{padding:16px;background:#eff7f2;border-radius:12px}.gather button:disabled{opacity:.5;cursor:not-allowed}.gather .notice{display:block;line-height:1.7}.gather .event-bar label{flex:1;min-width:0}.gather select{max-width:100%;width:100%}@media(max-width:600px){.gather-card{padding:16px}.gather-roster li{align-items:flex-start;flex-direction:column}.gather .page-heading{align-items:flex-start}.gather .event-bar{align-items:stretch}}
</style>
