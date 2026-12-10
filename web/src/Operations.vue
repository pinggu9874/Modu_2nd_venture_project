<script setup>
import {accountFetch as fetch} from './accountBoundary.js'
import {computed,onMounted,onUnmounted,ref,watch} from 'vue'
import TeacherAttention from './TeacherAttention.vue'
import OperationsRecovery from './OperationsRecovery.vue'
import {durableFetch,preservationMessage} from './operationsOutbox.js'
import {unresolvedCases,unionCases} from './liveCases76.js'
import {readSosFeed,mergeRevisions,reconcileOpenCases,snapshotCursor} from './sosFeed76.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['sos-scope'])
function publishScope(){if(teacher.value&&feedStarted&&eventId.value)emit('sos-scope',{owner:props.owner,event_id:eventId.value,name:events.value.find(e=>e.id===eventId.value)?.name||'선택한 행사',role:'teacher',cursor:feedCursor})}
const events=ref([]),eventId=ref(''),snapshot=ref(null),cases=ref([]),loading=ref(false),error=ref(''),notice=ref(''),rows=ref(null),sending=ref(new Set())
const sosFeedback=ref(null),closedContact=ref(null)
const liveCases=ref([]),liveIncomplete=ref(false),feedProblem=ref(''),feedChecked=ref(null)
const shownCases=computed(()=>teacher.value&&!paged.value
  ? mergeRevisions(cases.value,liveCases.value).sort((a,b)=>Number(a.state==='resolved')-Number(b.state==='resolved') || String(b.received_at||'').localeCompare(String(a.received_at||'')) || String(b.id).localeCompare(String(a.id)))
  : teacher.value?unionCases(cases.value,liveCases.value):cases.value)
const sosOutcome=computed(()=>sosFeedback.value?.message===notice.value?sosFeedback.value.kind:'')
const sosMessage=ref(''),callMember=ref(''),callMessage=ref(''),sourceId=ref(''),linkMember=ref(''),linkReason=ref(''),linkVerified=ref(false)
const notes=ref({}),verified=ref({}),actionCodes=ref({}),details=ref({}),caseFilter=ref('all'),nextCursor=ref(null),paged=ref(false),hasMore=ref(false),eventsTruncated=ref(false),listCheckedAt=ref(null)
const teacher=computed(()=>snapshot.value?.role==='teacher'),student=computed(()=>snapshot.value?.role==='student'),sourceCandidates=computed(()=>(snapshot.value?.sources||[]).filter(s=>s.enabled&&!snapshot.value.links.some(l=>l.source_id===s.id)))
const sosOnly=computed(()=>events.value.some(e=>e.id===eventId.value&&e.role==='sos_only'))
const stateLabels={open:'교사 확인 대기',acknowledged:'교사가 확인함',acting:'교사가 조치 중',physically_confirmed:'교사 직접 확인됨',resolved:'직접 확인 후 해결 기록됨'}
const actionLabels={open_sos:'학생 SOS 접수',open_call:'교사 호출 등록',display_reported:'화면 표시 보고',respond:'학생 응답',acknowledge:'교사 인지',record_action:'교사 조치',confirm_physical:'직접 확인',resolve:'사건 해결',link_source:'학생·출처 연결',retire_source_link:'출처 연결 해제'}
const localMessages={storage_unavailable:'이 브라우저에 요청을 보관하지 못해 전송하지 않았습니다. 저장 공간을 확인하고 현장 교사에게 직접 알려 주세요.',storage_full:'보관함이 가득 차 요청을 전송하지 못했습니다. 기존 기록을 지우지 말고 서버 수신을 대조하거나 현장 교사에게 직접 알려 주세요.',case_pending:'같은 사건의 미확인 요청을 먼저 대조해 주세요. 별도 SOS는 보낼 수 있습니다.',corrupt_pending:'읽을 수 없는 보관 기록이 있어 전송을 중단했습니다. 기존 기록을 지우지 말고 담당자에게 문의하세요.',past_request:'과거 상태의 요청은 다시 보내지 않습니다. 최신 상태에서 필요한 새 조치를 선택하세요.',storage_busy:'다른 탭에서 요청을 보관 중입니다. 잠시 후 다시 눌러 주세요.'}
let generation=0,timer,feedTimer,readController,feedController,feedBusy=false,feedStarted=false,feedCursor='0'
const commandControllers=new Set()
function time(s){return s&&Number.isFinite(Date.parse(s))?new Date(s).toLocaleString('ko-KR'):'아직 없음'}
function invalidate(keepScope=false){if(!keepScope)emit('sos-scope',null);generation++;feedController?.abort();feedBusy=false;feedStarted=false;feedCursor='0';feedProblem.value='';feedChecked.value=null;readController?.abort();for(const c of commandControllers)c.abort();commandControllers.clear();sending.value=new Set();loading.value=false;liveCases.value=[];liveIncomplete.value=false}
function pending(lane){return rows.value===null||rows.value.some(x=>x.corrupt||(!x.past&&x.record.event===eventId.value&&x.record.lane===lane))}
function caseDisabled(c){return !props.active||!props.online||!snapshot.value||!!error.value||sending.value.has('case:'+c.id)||pending('case:'+c.id)}
function busyScope(scope){return sending.value.has(scope)}
async function api(url,signal){const r=await fetch(url,{credentials:'same-origin',cache:'no-store',headers:{'X-Workflow-Actor':String(props.owner)},signal});let d;try{d=await r.json()}catch{throw Error('bad_response')}if(!r.ok)throw Object.assign(Error('request'),{status:r.status,code:d?.code});return d}
async function pollSos(){
 if(!props.active||!props.online||!teacher.value||!eventId.value||feedBusy)return
 const g=generation,id=eventId.value,c=new AbortController(),t=setTimeout(()=>c.abort(),6500)
 feedController=c;feedBusy=true
 try{
  const result=await readSosFeed(after=>api(`/api/operations/events/${id}/sos-feed/?after=${after}`,c.signal),feedCursor,id,(incoming,next)=>{
   if(g!==generation||id!==eventId.value)return false
   // A late response cannot undo a newer revision from a snapshot or a teacher action.
   const combined=mergeRevisions(liveCases.value,incoming)
   liveCases.value=combined.filter(x=>x.state!=='resolved')
   feedCursor=next;publishScope();feedProblem.value='';feedChecked.value=new Date().toISOString()
  })
  if(g===generation&&!result.complete)feedProblem.value='새 SOS를 계속 불러오고 있습니다. 이미 받은 요청은 유지됩니다.'
 }catch(e){
  if(g!==generation)return
  if([401,403,404].includes(e.status)){
   invalidate();snapshot.value=null;cases.value=[]
   error.value='이 행사의 현재 참가 권한을 확인하지 못했습니다. 다시 로그인하거나 담당 교사에게 확인하세요.'
  }else feedProblem.value='새 SOS 연결을 확인하지 못했습니다. 마지막 기록을 유지하며 다시 확인합니다.'
 }finally{clearTimeout(t);if(g===generation)feedBusy=false}
}

async function refresh(){
 if(!props.active||!props.online||!eventId.value||loading.value)return
 if(sosOnly.value){snapshot.value=null;cases.value=[];return}
 const g=generation,id=eventId.value;readController?.abort();readController=new AbortController();const c=readController,t=setTimeout(()=>c.abort(),6500);loading.value=true
 try{const d=await api(`/api/operations/events/${id}/snapshot/`,c.signal);if(g!==generation||id!==eventId.value)return;if(d.event_id!==id||!['teacher','student'].includes(d.role)||!Array.isArray(d.cases)||!Array.isArray(d.links))throw Error('invalid_snapshot');snapshot.value=d;error.value='';if(!paged.value){cases.value=d.cases;caseFilter.value='all';hasMore.value=d.cases_has_more;nextCursor.value=null;listCheckedAt.value=new Date().toISOString()}
  if(d.role!=='teacher')emit('sos-scope',null)
  if(d.role==='teacher'){
   // Show the newest cards immediately, then fill beyond the snapshot's 50-row window.
   const current=d.cases.filter(x=>x.state!=='resolved')
   liveCases.value=mergeRevisions(current,liveCases.value).filter(x=>x.state!=='resolved')
   // Snapshot holds the event lock. Its revision is a committed high-water mark;
   // old open cases are backfilled separately while new SOS continue beyond it.
   if(!feedStarted){
    feedCursor=snapshotCursor(d);feedStarted=true;publishScope();void pollSos()
   }
   let backfill={rows:current,complete:true}
   if(d.cases_has_more)backfill=await unresolvedCases(before=>api(`/api/operations/events/${id}/cases/?state=open${before?'&before='+before:''}`,c.signal),current)
   if(g!==generation||id!==eventId.value)return
   liveIncomplete.value=!backfill.complete
   liveCases.value=reconcileOpenCases(d.cases,backfill,liveCases.value,snapshotCursor(d))
   if(!paged.value)cases.value=mergeRevisions(d.cases,liveCases.value)
   void pollSos()
  }
 }
 catch(e){if(g!==generation)return;if([401,403,404].includes(e.status)){emit('sos-scope',null);snapshot.value=null;cases.value=[];liveCases.value=[];error.value='이 행사의 현재 참가 권한을 확인하지 못했습니다. 다시 로그인하거나 담당 교사에게 확인하세요.'}else {liveIncomplete.value=true;error.value='최신 상태를 확인하지 못했습니다. 아래 내용은 마지막 기록입니다. 급하면 현장 교사에게 직접 알려 주세요.'}}
 finally{clearTimeout(t);if(g===generation)loading.value=false}
}
async function load(){
 if(!props.active||!props.online)return
 paged.value=false;details.value={}
 const g=generation
 try{const d=await api('/api/operations/events/',AbortSignal.timeout(6500));if(g!==generation)return;if(!Array.isArray(d.results))throw Error('invalid_events');events.value=[...d.results,...(d.sos_only_events||[])];eventsTruncated.value=Boolean(d.has_more||d.truncated);if(!events.value.some(e=>e.id===eventId.value)){invalidate();eventId.value=events.value[0]?.id||'';snapshot.value=null;paged.value=false;cases.value=[];liveCases.value=[]}await refresh()}
 catch(e){if(g!==generation)return;if([401,403].includes(e.status)){emit('sos-scope',null);snapshot.value=null;cases.value=[];liveCases.value=[];events.value=[]}error.value='참여 행사 목록을 확인하지 못했습니다. 계정과 연결을 확인하세요.'}
}
async function choose(){invalidate();snapshot.value=null;cases.value=[];paged.value=false;hasMore.value=false;nextCursor.value=null;details.value={};notes.value={};verified.value={};error.value='';notice.value='';sosMessage.value='';callMember.value='';callMessage.value='';sourceId.value='';linkMember.value='';linkReason.value='';linkVerified.value=false;await refresh()}
async function command(action,extra={},scope='new'){
 if(!props.active||(!snapshot.value&&!(sosOnly.value&&action==='open_sos'))||busyScope(scope))return
 if(action!=='open_sos'&&!props.online)return
 const g=generation,id=eventId.value,actor=props.owner,body=JSON.stringify({request_id:crypto.randomUUID(),action,...extra}),c=new AbortController(),t=setTimeout(()=>c.abort(),6500)
 if(action==='open_sos')closedContact.value=null
 commandControllers.add(c);sending.value=new Set([...sending.value,scope]);notice.value='';sosFeedback.value=null
 let sosKind='',teacherPhone=''
 try{
  // Offline SOS still uses the immutable outbox; fetch fails and leaves it preserved.
  const response=await durableFetch(actor,`/api/operations/events/${id}/commands/`,{method:'POST',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf},body,signal:c.signal})
  if(g!==generation||id!==eventId.value)return
  if(!response.ok){let d;try{d=await response.json()}catch{};throw Object.assign(Error('response'),{status:response.status,code:d?.code,phone:d?.teacher_phone})}
  notice.value=action==='open_sos'?'도움 요청이 접수되었어요. 선생님이 아직 확인하지 않았을 수 있어요.':'서버에 기록했습니다. 최신 상태를 확인합니다.'
  if(action==='open_sos'){sosMessage.value='';sosKind='received'}
  if(action==='link_source'){linkVerified.value=false;linkReason.value=''}
  if(extra.case_id){notes.value[extra.case_id]='';verified.value[extra.case_id]=false}
 }catch(e){
  if(g!==generation)return
  notice.value=e.local?(localMessages[e.code]||'요청을 보관하지 못했습니다. 기존 기록은 유지됩니다.'):preservationMessage(e.status)
  if(action==='open_sos'){
    const rejected=[400,401,403,404,409,422,429].includes(e.status)
    sosKind=rejected?'failed':'unknown'
    notice.value=(rejected?'전달 실패. ':'접수 확인이 안 됐어요. ')+'선생님께 직접 전화하거나 가까운 어른에게 알려 주세요. '+notice.value
  }
  if(e.code==='closed_removed'){notice.value='접수되지 않았어요. 선생님께 직접 전화하세요.';if(typeof e.phone==='string' && /^\+?[0-9]{7,15}$/.test(e.phone))teacherPhone=e.phone;closedContact.value={actor,event:id,phone:teacherPhone}}
  if(e.code==='revision_conflict')notice.value+=' 다른 조치로 상태가 바뀌었습니다. 보관함에서 서버 수신을 확인한 뒤 새 조치를 선택하세요.'
  if(e.code==='event_closed')notice.value+=' 행사가 종료되어 새 호출·연결은 할 수 없습니다.'
  if([401,403,404].includes(e.status)){emit('sos-scope',null);snapshot.value=null;cases.value=[];liveCases.value=[]}
 }
 finally{clearTimeout(t);commandControllers.delete(c);if(g===generation){if(sosKind && id===eventId.value)sosFeedback.value={kind:sosKind,message:notice.value,teacherPhone};const s=new Set(sending.value);s.delete(scope);sending.value=s;if(props.online){paged.value=false;await refresh()}}}
}
function prepareCall(memberId) {
  if (!snapshot.value?.members.some(m => m.id === memberId)) return
  callMember.value = String(memberId)
  callInput.value?.focus()
}
const callInput = ref(null)
function openCase(id) {
  document.getElementById('safety-case-'+id)?.focus()
}
function sos(){if((!student.value&&!sosOnly.value)||!props.active)return;command('open_sos',{message:sosMessage.value.trim()},'sos')}
const seenCards=new Set()
const vSosVisible={
 mounted(el,{value:c}){
  if(!c||!teacher.value||c.origin!=='student_sos')return
  const id=eventId.value,actor=props.owner,key=actor+':'+id+':'+c.id
  const observer=new IntersectionObserver(async entries=>{
   if(!entries.some(e=>e.isIntersecting)||!props.active||!props.online||document.hidden||props.owner!==actor||eventId.value!==id||seenCards.has(key))return
   seenCards.add(key)
   try{const r=await fetch(`/api/operations/events/${id}/cases/${c.id}/displayed/`,{method:'POST',credentials:'same-origin',headers:{'X-Workflow-Actor':String(actor),'X-CSRFToken':props.csrf}});if(!r.ok)throw Error();observer.disconnect()}catch{seenCards.delete(key)}
  });el.auditObserver=observer;observer.observe(el)
 },unmounted(el){el.auditObserver?.disconnect()}
}
function caseAction(c,action,extra={}){if(caseDisabled(c))return;command(action,{case_id:c.id,expected_revision:c.revision,...extra},'case:'+c.id)}
function teacherAction(c,action){const note=(notes.value[c.id]||'').trim();if(!note)return;if(['confirm_physical','resolve'].includes(action)&&verified.value[c.id]!==c.revision)return;caseAction(c,action,{note,...(action==='record_action'?{action_code:actionCodes.value[c.id]||'checking'}:{verified:true}),...(action==='resolve'?{resolution_code:'directly_checked'}:{})})}
function link(){if(!snapshot.value?.is_owner||snapshot.value.phase==='closed'||!linkVerified.value||!linkReason.value.trim()||!sourceId.value||!linkMember.value)return;command('link_source',{source_id:sourceId.value,member_id:Number(linkMember.value),verified:true,reason:linkReason.value.trim()},'source:'+sourceId.value)}
function retire(l){const reason=(notes.value[l.id]||'').trim();if(!snapshot.value?.is_owner||l.ended_at||!reason)return;command('retire_source_link',{link_id:l.id,expected_link_revision:l.revision,reason},'link:'+l.id)}
async function pageCases(more=false){
 if(!props.active||!props.online||!eventId.value||loading.value)return
 if(sosOnly.value){snapshot.value=null;cases.value=[];return}
 const g=generation,id=eventId.value,cursor=more?nextCursor.value:null;loading.value=true
 try{const d=await api(`/api/operations/events/${id}/cases/?state=${caseFilter.value}${cursor?'&before='+cursor:''}`,AbortSignal.timeout(6500));if(g!==generation||id!==eventId.value)return;cases.value=more?[...cases.value,...d.results.filter(c=>!cases.value.some(x=>x.id===c.id))]:d.results;paged.value=true;hasMore.value=d.has_more;nextCursor.value=d.next_cursor;listCheckedAt.value=new Date().toISOString();error.value=''}catch{if(g===generation)error.value='사건 목록을 확인하지 못했습니다. 연결과 행사 권한을 확인하세요.'}finally{if(g===generation)loading.value=false}
}
async function showHistory(c,more=false){
 if(details.value[c.id]&&!more){delete details.value[c.id];return}const g=generation,id=eventId.value,previous=details.value[c.id],cursor=more?previous?.next_cursor:null
 try{const d=await api(`/api/operations/events/${id}/cases/${c.id}/${cursor?'?before='+cursor:''}`,AbortSignal.timeout(6500));if(g!==generation||id!==eventId.value)return;if(d.case?.id!==c.id||!Array.isArray(d.actions))throw Error('invalid_history');details.value[c.id]={...d,actions:more?[...previous.actions,...d.actions.filter(a=>!previous.actions.some(x=>x.id===a.id))]:d.actions}}catch{if(g===generation)notice.value='사건 이력을 확인하지 못했습니다. 연결과 권한을 확인하세요.'}
}
function recovered(){if(props.active&&props.online){paged.value=false;refresh()}}
watch([eventId,()=>props.owner,()=>props.active],()=>{sosFeedback.value=null})
watch([sourceId,linkMember],()=>{linkVerified.value=false})
watch(()=>props.active,v=>{if(!v)publishScope();invalidate(!v);linkVerified.value=false;verified.value={};if(v)load()})
watch(()=>props.owner,()=>{closedContact.value=null;invalidate();snapshot.value=null;events.value=[];cases.value=[];eventId.value='';rows.value=null;details.value={};notes.value={};verified.value={};notice.value='';error.value='';sosMessage.value='';callMember.value='';callMessage.value='';sourceId.value='';linkMember.value='';linkReason.value='';linkVerified.value=false;paged.value=false;load()})
watch(()=>props.online,v=>{if(v&&props.active)load()})
onMounted(()=>{load();timer=setInterval(()=>{if(!document.hidden){if(sosOnly.value||!snapshot.value)load();else refresh()}},5000);feedTimer=setInterval(()=>{if(!document.hidden)void pollSos()},750)})
onUnmounted(()=>{invalidate();clearInterval(timer);clearInterval(feedTimer)})
</script>

<template>
 <section class="operations" aria-labelledby="operations-title">
  <div class="page-heading"><div><p v-if="!student&&!sosOnly" class="eyebrow">함께 확인하는 현장</p><h1 id="operations-title">{{student||sosOnly?'도움 요청과 선생님 연락':'SOS와 교사 확인'}}</h1><p v-if="!student&&!sosOnly" class="muted">학생의 요청, 교사의 인지, 실제 조치를 따로 확인합니다.</p></div><span class="badge">{{teacher?'교사 화면':student?'학생 화면':'참여 행사 확인'}}</span></div>
  <TeacherAttention v-if="teacher && active && !error" :key="owner+':'+eventId" :owner="owner" :event-id="eventId" :online="online" :cases="liveCases" :members="snapshot?.members" :event-name="snapshot?.name" :closed="snapshot?.phase==='closed'" @prepare-call="prepareCall" @open-case="openCase"/>
  <aside v-if="teacher && active" aria-label="실시간 SOS" data-testid="live-sos-feed" class="notice">
   <strong>새 SOS 확인</strong><p v-if="feedProblem" role="alert">{{feedProblem}}</p>
   <p v-else class="muted">{{feedChecked?'최근 확인 '+time(feedChecked):'서버의 새 요청을 확인하고 있습니다.'}}</p>
   <ul><li v-for="c in liveCases.filter(x=>x.origin==='student_sos' && !x.teacher_ack_at)" :key="c.id">{{c.display_name}} · 교사 인지 대기 <button class="text-button" @click="openCase(c.id)">요청 확인</button></li></ul>
  </aside>
  <div class="event-bar"><label>참여 행사<select data-testid="operations-event" v-model="eventId" @change="choose" :disabled="!active"><option v-if="!events.length" value="">참여 행사 없음</option><option v-for="e in events" :key="e.id" :value="e.id">{{e.name}} · {{e.role==='teacher'?'교사':e.role==='sos_only'?'SOS 전용':'학생'}}</option></select></label><button class="secondary" @click="load" :disabled="loading||!active||!online">최신 상태 확인</button></div>

  <p v-if="eventsTruncated"  class="notice">일부 행사만 표시됩니다. 찾는 행사가 없으면 담당자에게 확인하세요.</p>
  <p v-if="!online" class="connection-banner" role="alert">오프라인입니다. SOS를 이 브라우저에 보관할 수 있지만 서버 접수나 교사 인지를 확인할 수 없습니다. 급하면 현장 교사에게 직접 알려 주세요.</p>
  <p v-if="error" class="connection-banner" role="alert">{{error}}</p><p v-if="notice && !(sosOutcome&&(student||sosOnly))" class="notice" role="status" data-testid="operations-notice">{{notice}}</p>
  <aside v-if="closedContact?.actor===owner && !(sosOutcome && (student||sosOnly))" role="alert">
   접수되지 않았어요. 선생님께 직접 전화하세요. <a v-if="closedContact.phone" :href="'tel:'+closedContact.phone">담당 교사에게 전화</a><span v-else>휴대폰 연락처에서 담당 교사를 찾아 전화하세요.</span>
  </aside>
  <p v-if="online && !events.length && !loading && !closedContact" class="muted">참여할 행사가 보이지 않고 도움이 필요하면 휴대폰 연락처에서 담당 교사를 찾아 직접 전화하세요.</p>
  <section v-if="student||sosOnly" class="sos-card" aria-label="학생 SOS">
   <h2>도움이 필요해요</h2><p v-if="sosOnly">명단에서 해제된 상태입니다. 행사 종료 전까지 SOS를 보낼 수 있습니다.</p><p v-if="!sosOutcome">누르면 선생님께 도움을 요청해요.</p>
   <div v-if="sosOutcome && notice" :class="['student-result',sosOutcome]" role="status" data-testid="operations-notice">
    <strong><span aria-hidden="true">{{sosOutcome==='received'?'✓':sosOutcome==='failed'?'!':'?'}}</span> {{sosOutcome==='received'?'선생님께 전달됐어요':sosOutcome==='failed'?'전달 실패, 선생님께 직접 전화하세요':'접수 확인이 안 됐어요.'}}</strong>
    <p>{{sosOutcome==='received'?'도움 요청이 접수되었어요. 선생님이 아직 읽지 않았을 수 있어요.':notice.includes('접수되지 않았어요')?'접수되지 않았어요. 선생님께 직접 전화하세요. 휴대폰 연락처에서 담당 교사를 찾아 전화하세요.':'선생님께 직접 전화하거나 가까운 어른에게 알려 주세요.'}}</p>
    <a v-if="sosFeedback?.teacherPhone" :href="'tel:'+sosFeedback.teacherPhone">담당 교사에게 전화 · {{sosFeedback.teacherPhone}}</a>
    <details v-if="sosOutcome!=='received'"><summary>보낸 기록 확인</summary><p>{{notice}}</p></details>
   </div>
   <p v-if="snapshot?.phase==='closed'">종료된 행사입니다. 새 SOS는 종료 후 신고로 접수되며 행사가 다시 시작되지는 않습니다.</p>
   <button class="sos-button" data-testid="send-sos" @click="sos" :disabled="!active||busyScope('sos')">{{busyScope('sos')?'보내는 중…':'SOS 보내기'}}</button>
   <label>알릴 내용 <span class="muted">선택</span><textarea v-model="sosMessage" maxlength="500" rows="2" :disabled="!active||busyScope('sos')" placeholder="어디에 있는지, 어떤 도움이 필요한지 알려 주세요." /></label>

   <details><summary>SOS 이용 안내</summary><p>기기 연결이나 집합 진행 여부와 관계없이 보낼 수 있습니다. 전화는 연결되지 않아요. 다시 누르면 새 SOS를 보내요.</p></details>
  </section>
  <OperationsRecovery :owner="owner" :csrf="csrf" :online="online" :active="active" @rows="rows=$event" @settled="recovered"/>
  <template v-if="snapshot">
   <p class="notice">{{snapshot.phase==='closed'?'행사 종료 후 기록':snapshot.phase==='activity'?'활동 중':'행사 준비 중'}} · 미해결 사건 {{snapshot.unresolved_count}}건. 서버 접수만으로 교사가 확인했거나 학생이 안전하다고 판단하지 않습니다.</p>
   <a v-if="teacher && snapshot.phase==='closed'" :href="'/api/operations/events/'+eventId+'/report/'" target="_blank" rel="noopener">행사 보고서 열기</a>
   <section v-if="teacher&&snapshot.phase!=='closed'" class="operations-card">
    <h2>학생에게 확인 요청</h2><p>지정한 학생에게 이 화면에서 읽을 안내를 등록합니다. 실제 기기 전달·소리 재생을 확인하는 기능은 아직 연결되지 않았습니다.</p>
    <label>대상 학생<select v-model="callMember" data-testid="call-member"><option value="">학생 선택</option><option v-for="m in snapshot.members" :key="m.id" :value="String(m.id)">{{m.display_name}}</option></select></label>
    <label>안내 내용<textarea ref="callInput" v-model="callMessage" maxlength="500" rows="2" data-testid="call-message"/></label><button class="primary" data-testid="open-call" @click="command('open_call',{member_id:Number(callMember),message:callMessage.trim()},'call')" :disabled="!active||!online||!!error||busyScope('call')||!callMember||!callMessage.trim()">학생 확인 요청 등록</button>
   </section>
   <section class="case-section" aria-label="접수된 사건">
    <div class="case-heading"><h2>{{teacher?'학생 요청과 교사 처리':'내 요청과 교사 안내'}}</h2><label>조회 범위<select v-model="caseFilter" @change="pageCases(false)" :disabled="loading||!online||!active"><option value="open">미해결</option><option value="resolved">해결 기록</option><option value="all">전체</option></select></label><button class="secondary" @click="pageCases(false)" :disabled="loading||!online||!active">목록 조회</button></div>
    <p class="muted" data-testid="case-list-freshness">목록 조회 시각 {{time(listCheckedAt)}}. {{paged?'별도로 조회한 목록은 자동 갱신하지 않습니다. 목록 조회를 다시 누르거나 위 최신 상태 확인으로 돌아가세요.':'최근 사건을 미해결 우선으로 자동 확인합니다.'}}</p>
    <p v-if="teacher&&paged" role="status">조회한 이력과 별도로 새 미해결 요청도 아래에 표시합니다.</p>
    <p v-if="liveIncomplete" role="alert">미해결 요청 전체 확인이 끝나지 않았습니다. 최신 상태 확인 또는 전체 사건 목록에서 이어서 확인하세요.</p>
    <p v-if="!shownCases.length">표시할 사건이 없습니다. 기기 신호가 정상이라는 뜻은 아닙니다.</p>
    <article v-sos-visible="c" v-for="c in shownCases" :key="c.id" class="safety-case" tabindex="-1" :id="'safety-case-'+c.id" :data-case="c.id">
     <header><h3>{{c.display_name}} · {{c.origin==='student_sos'?'학생 SOS':'교사 확인 요청'}}</h3><span v-if="teacher&&c.opened_while_removed">명단 해제됨 · {{c.roster_removed_at?time(c.roster_removed_at):'해제 시각 기록 없음'}}</span><strong class="case-state">{{stateLabels[c.state]||'현재 상태 확인 필요'}}</strong></header>
     <p v-if="c.stage_at_open==='closed_late'" class="late-label">종료 후 신고 · 기존 행사 종료 기록은 유지됩니다.</p>
     <p class="case-message">{{c.message||'별도 설명 없이 도움을 요청했습니다.'}}</p>
     <dl class="case-facts">
       <div><dt>① 요청 접수</dt><dd>{{time(c.received_at)}}</dd></div>
       <div><dt>② 기기 전달</dt><dd>{{c.display_reported_at?'화면 표시 보고 · '+time(c.display_reported_at):'기기 표시 미확인'}}</dd></div>
       <div><dt>③ 학생 응답</dt><dd>{{c.student_response==='seen'?'확인했어요':c.student_response==='coming'?'가고 있어요':'아직 없음'}}{{c.response_after_event_end||c.response_after_case_resolution?' · 종료/해결 뒤 응답':''}}</dd></div>
       <div><dt>④ 교사 인지</dt><dd>{{time(c.teacher_ack_at)}}</dd></div>
       <div><dt>⑤ 교사 직접 확인</dt><dd>{{time(c.physical_confirmed_at)}}</dd></div>
       <div><dt>⑥ 사건 종료</dt><dd>{{time(c.resolved_at)}}</dd></div>
     </dl>
     <p v-if="pending('case:'+c.id)" class="notice">이 사건에 대한 수신 미확인 요청을 위 보관함에서 확인하세요.</p>
     <template v-if="teacher">
      <button v-if="c.state==='acknowledged'" class="primary" data-testid="quick-confirm" :disabled="caseDisabled(c)||!notes[c.id]?.trim()" @click="caseAction(c,'confirm_physical',{note:notes[c.id].trim(),verified:true,record_note:true})">현장에서 직접 확인했어요 · 조치 메모 저장</button>
      <button v-if="c.state==='physically_confirmed' && c.physical_confirmed_by===owner" class="primary" data-testid="quick-close" :disabled="caseDisabled(c)" @click="caseAction(c,'resolve',{note:'기록한 직접 확인에 따라 종료',verified:true,resolution_code:'directly_checked'})">종료</button>
      <button v-if="c.state==='open'" class="primary" :disabled="caseDisabled(c)" @click="caseAction(c,'acknowledge')">교사가 확인했어요</button>
      <template v-if="['acknowledged','acting','physically_confirmed'].includes(c.state)">
       <label>실제로 한 조치·확인 내용<textarea v-model="notes[c.id]" maxlength="1000" rows="2" :disabled="caseDisabled(c)"/></label>
       <template v-if="['acknowledged','acting'].includes(c.state)"><label>조치 종류<select v-model="actionCodes[c.id]" :disabled="caseDisabled(c)"><option value="checking">현장 확인 중</option><option value="contacting">연락·연결 중</option><option value="assisting">도움 제공 중</option></select></label><button class="secondary" @click="teacherAction(c,'record_action')" :disabled="caseDisabled(c)||!notes[c.id]?.trim()">조치 기록</button></template>
       <template v-if="['acting','physically_confirmed'].includes(c.state)"><label class="check"><input type="checkbox" :checked="verified[c.id]===c.revision" @change="verified[c.id]=$event.target.checked?c.revision:null" :disabled="caseDisabled(c)"> 학생을 현장에서 직접 확인했고 위 내용이 사실입니다</label><button v-if="c.state==='acting'" class="primary" @click="teacherAction(c,'confirm_physical')" :disabled="caseDisabled(c)||verified[c.id]!==c.revision||!notes[c.id]?.trim()">직접 확인 기록</button><button v-else class="primary" @click="teacherAction(c,'resolve')" :disabled="caseDisabled(c)||verified[c.id]!==c.revision||!notes[c.id]?.trim()">직접 확인 후 해결 기록</button></template>
      </template>
     </template>
     <div v-else-if="c.origin==='teacher_call'" class="case-actions"><button class="primary" @click="caseAction(c,'respond',{response:'seen'})" :disabled="caseDisabled(c)">확인했어요</button><button class="secondary" @click="caseAction(c,'respond',{response:'coming'})" :disabled="caseDisabled(c)">가고 있어요</button><p class="muted">응답만으로 교사의 직접 확인이나 해결이 완료되지는 않습니다. 도움이 필요하면 위 SOS를 눌러 주세요.</p></div>
     <p v-if="c.resolution_note">해결 기록: {{c.resolution_note}}</p>
     <button class="text-button" @click="showHistory(c)" :disabled="!online||!active">{{details[c.id]?'이력 접기':'처리 이력 보기'}}</button><ol v-if="details[c.id]" class="case-history"><li v-for="a in details[c.id].actions||[]" :key="a.id">{{actionLabels[a.action]||a.action}} · {{time(a.at)}}<p v-if="a.note">{{a.note}}</p><p v-if="a.response">학생 응답: {{a.response==='seen'?'확인했어요':a.response==='coming'?'가고 있어요':a.response}}</p><p v-if="a.after_event_end||a.after_case_resolution">종료/해결 뒤 기록</p></li></ol><button v-if="details[c.id]?.has_more" class="secondary" @click="showHistory(c,true)" :disabled="!online||!active">이전 처리 이력 더 보기</button>
    </article>
    <button v-if="hasMore" class="secondary" @click="pageCases(paged&&!!nextCursor)" :disabled="loading||!online||!active">{{paged?'이전 사건 더 보기':'전체 사건 목록 열기'}}</button>
   </section>
   <section class="operations-card" aria-label="학생과 입력 출처 연결">
    <h2>{{snapshot.is_owner?'학생·입력 출처 연결':'등록된 학생·출처 연결'}}</h2><p>담당자가 대조해 등록한 관계입니다. 연결 여부만으로 실물 인증·학생 안전·출석을 확인하지 않습니다. SOS는 이 연결과 관계없이 접수됩니다.</p><p v-if="snapshot.members_truncated||snapshot.sources_truncated||snapshot.links_truncated" class="notice">학생·출처·연결 목록 중 일부만 표시됩니다. 찾는 항목이 없으면 전체 등록 이력을 담당자에게 확인하세요.</p>
    <template v-if="snapshot.is_owner&&snapshot.phase!=='closed'">
     <label>새로 연결할 출처<select v-model="sourceId" data-testid="link-source"><option value="">출처 선택</option><option v-for="s in sourceCandidates" :key="s.id" :value="s.id">{{s.device_label}} · {{s.modality}}</option></select></label><label>학생<select v-model="linkMember" data-testid="link-member"><option value="">학생 선택</option><option v-for="m in snapshot.members" :key="m.id" :value="String(m.id)">{{m.display_name}}</option></select></label><label>대조한 내용·사유<input v-model="linkReason" maxlength="300" data-testid="link-reason"></label><label class="check"><input type="checkbox" v-model="linkVerified" data-testid="link-verified"> 학생과 출처를 직접 대조했습니다</label><button class="primary" @click="link" data-testid="link-submit" :disabled="!active||!online||!!error||!sourceId||!linkMember||!linkReason.trim()||!linkVerified||pending('source:'+sourceId)||busyScope('source:'+sourceId)">학생에게 출처 연결</button>
    </template>
    <p v-if="!snapshot.links.length">등록된 연결이 없습니다. 이름이나 기존 입력 기록으로 학생을 자동 추정하지 않습니다.</p>
    <article v-for="l in snapshot.links" :key="l.id" class="source-link"><h3>{{l.display_name}} · {{l.device_label}} · {{l.modality}}</h3><p>{{l.ended_at?'연결 해제 기록됨':l.active?'현재 연결 활성':'현재 참가·출처 상태 재확인 필요'}} · 등록 {{time(l.created_at)}}</p><p v-if="l.end_reason">해제 사유: {{l.end_reason}}</p><template v-if="snapshot.is_owner&&!l.ended_at"><label>연결 해제 사유<input v-model="notes[l.id]" maxlength="300"></label><button class="secondary" @click="retire(l)" :disabled="!active||!online||!!error||!notes[l.id]?.trim()||pending('link:'+l.id)||busyScope('link:'+l.id)">이 연결 해제 기록</button></template></article>
    <p class="muted">한 출처의 학생 귀속은 변경하지 않습니다. 다른 학생에게 넘기려면 새 출처를 등록해야 합니다. 해제해도 기존 자료를 지우거나 기기 전원을 끄지 않습니다.</p>
   </section>
  </template>
 </section>
</template>
<style scoped>
.operations{max-width:1100px}.operations label{display:block;margin:12px 0;font-weight:600}.operations textarea,.operations select,.operations input:not([type=checkbox]){display:block;width:100%;max-width:100%;margin-top:7px;padding:12px;border:1px solid #b8c8d1;border-radius:8px;background:#fff;font:inherit}.operations textarea{resize:vertical}.operations button{margin:5px 10px 5px 0}.sos-card{padding:24px;background:#fff1ed;border:2px solid #a63925;border-radius:18px;margin:20px 0}.sos-button{background:var(--danger,#a32d1d);color:white;border:0;border-radius:12px;padding:18px 28px;font:inherit;font-size:20px;font-weight:800;min-height:68px}.sos-button:disabled{opacity:.6}.operations-card,.safety-case{background:#fff;border:1px solid #cad6df;border-radius:16px;padding:22px;margin:18px 0;overflow-wrap:anywhere}.case-heading,.safety-case header{display:flex;gap:12px;justify-content:space-between;align-items:center;flex-wrap:wrap}.case-heading label{min-width:140px}.case-state{background:#edf3f6;padding:8px 12px;border-radius:10px}.case-message{white-space:pre-wrap}.case-facts{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.case-facts dt{color:#596c78;font-size:13px}.case-facts dd{margin:4px 0}.late-label{color:#824900;font-weight:700}.source-link{border-top:1px solid #ccd7df;padding:16px 0}.operations .check{display:flex;align-items:flex-start;gap:8px;font-weight:500}.case-history{padding-left:24px}.case-actions{margin:14px 0}@media(max-width:600px){.safety-case,.operations-card,.sos-card{padding:16px}.case-facts{grid-template-columns:1fr}.sos-button{width:100%}.event-bar>*{min-width:0}.case-heading{align-items:stretch}.operations button{max-width:100%}}
.student-result{padding:16px;border:2px solid;border-radius:12px;margin:12px 0;background:#f7f0da;color:#614000}.student-result.received{background:#e4f4ec;color:#164e39}.student-result.failed{background:#fff0f0;color:#7e2130}.student-result strong{font-size:20px}.student-result p{margin:6px 0;line-height:1.5}.sos-card summary{display:flex;align-items:center;cursor:pointer;text-decoration:underline}
</style>

<style scoped>.operations .sos-button,button.sos-button{display:block;width:100%;min-height:96px;font-size:clamp(28px,5vw,38px);font-weight:750}</style>
