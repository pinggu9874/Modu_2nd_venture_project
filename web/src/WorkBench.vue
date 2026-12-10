<script setup>
import {ref, watch, onUnmounted} from 'vue'
import * as store from './workStore.js'
import {StudentCapture} from './studentCapture.js'

const props = defineProps({owner:Number, event:String, role:String, csrf:String, active:Boolean, online:Boolean, students:Array})
const items = ref([]), pending = ref([]), shares = ref([]), requests = ref([])
const error = ref(''), busy = ref(false), status = ref('수집 중지'), statistics = ref(null), history = ref([])
const evidenceRows=ref([]),audioStatus=ref('재생 중지')
let player,playerSource
const verified = ref({}), audio = ref(false), location = ref(true), consent = ref(false)
const form = ref({kind:'voice_command', note:'', member:'', command:'open_call', mode:'moving',
  query:'event_status', evidence:'', answer:'', candidates:''})
const kinds = {voice_command:'명령 확인', assistant_query:'사실 조회·질문', speaker:'화자 수동 확인',
  risk_candidate:'위험 후보 검토', activity_candidate:'활동 변경 제안'}
const states = {proposed:'검토 대기', unidentified:'미확인', candidate:'후보', confirmed:'사람 확인',
  executed:'실행 완료', answered:'답변 기록', waiting_for_ai:'AI 연결 대기', cancelled:'취소됨'}
const nativeAvailable = Boolean(window.StudentSafetyNative)
let timer, epoch = 0, capture
const reportCursor = ref(null)
const itemCursor=ref(),shareCursor=ref()
function mergeRows(current,rows){const ids=new Set(rows.map(r=>r.id));return [...rows,...current.filter(r=>!ids.has(r.id))]}
const api = (path, body) => store.request('/api/work/events/'+props.event+'/'+path, props.owner, props.csrf, body)
function download(name, data) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}))
  const a = document.createElement('a'); a.href=url; a.download=name; a.click()
  setTimeout(()=>URL.revokeObjectURL(url),1000)
}
async function refresh() {
  if (!props.active || !props.event) return
  const token=epoch
  if(nativeAvailable)status.value=window.StudentSafetyNative.status()
  try {
    if (props.role==='teacher') {
      const data=await api('snapshot/')
      if(token!==epoch)return
      for(const item of data.items)if(items.value.find(old=>old.id===item.id)?.revision!==item.revision)delete verified.value[item.id]
      items.value=mergeRows(items.value,data.items)
      if(itemCursor.value===undefined)itemCursor.value=data.next
      statistics.value=data.statistics
    } else {
      const data=await store.request('/api/field/events/'+props.event+'/student-requests/',props.owner,props.csrf)
      if(token!==epoch)return
      requests.value=data.requests
    }
    const shared=await api('shares/')
    if(token!==epoch)return
    shares.value=mergeRows(shares.value,shared.shares)
    if(shareCursor.value===undefined)shareCursor.value=shared.next
    pending.value=(await store.commands(props.owner,props.event)).filter(r=>!r.confirmed)
  } catch(e) { if(token===epoch)error.value=e.message }
}
async function send(action,data,channel='commands') {
  if(busy.value||!props.active)return
  busy.value=true
  const token=epoch
  try {
    const row=await store.queue(props.owner,props.event,channel,{request_id:crypto.randomUUID(),action,data})
    const result=await store.submit(row,props.csrf)
    if(token!==epoch)return
    error.value=''
    await refresh()
    return result.result
  } catch(e) { if(token===epoch)error.value='처리 확인 필요 · '+e.message }
  finally {busy.value=false}
}
function content() {
  const f=form.value
  const evidence=f.evidence.trim()?f.evidence.trim().split(/\s+/).map(v=>{
    const [type,id]=v.split(':'); return {type,id}
  }):[]
  const data={note:f.note,evidence}
  if(f.member)data.member_id=Number(f.member)
  if(f.kind==='voice_command') {
    const values=f.command==='open_call'?{member_id:Number(f.member),message:f.note}:
      f.command==='set_mode'?{mode:f.mode}:{text:f.note,priority:2,expires_at:new Date(Date.now()+300000).toISOString()}
    data.command={action:f.command,data:values}
  }
  if(f.kind==='assistant_query')data.query=f.query
  if(f.kind==='activity_candidate')data.mode=f.mode
  if(f.kind==='speaker')data.candidates=f.candidates.split(',').map(x=>x.trim()).filter(Boolean).map(Number)
  return data
}
async function create(){await send('create',{kind:form.value.kind,content:content()})}
async function change(item,action){
  const data={item_id:item.id,expected_revision:item.revision}
  if(['confirm','execute'].includes(action))data.verified=verified.value[item.id]===true
  if(action==='cancel')data.reason=form.value.note
  if(action==='revise')data.content=content()
  if(action==='answer')data.answer=form.value.answer
  await send(action,data)
  verified.value={}
}
async function recover(row,resend=false){
  busy.value=true
  try{
    const result=await store.submit(row,props.csrf,!resend)
    error.value=result.state==='not_recorded'?'서버 미기록 · 같은 요청 재전송을 선택할 수 있습니다.':'대조 완료'
    await refresh()
  }catch(e){error.value=e.message}finally{busy.value=false}
}
async function startShare(request) {
  if(!consent.value||(!audio.value&&!location.value))return
  const channels=[]
  if(audio.value)channels.push('audio')
  if(location.value)channels.push('location')
  const shared=await send('start_share',{target:request.id,channels,consent:true},'share-commands')
  if(shared)await startCapture(shared)
}
async function startCapture(shared) {
  capture?.stop('switch_share')
  if(nativeAvailable){
    window.StudentSafetyNative.startShare(JSON.stringify({event_id:props.event,share_id:shared.id,actor_id:props.owner,channels:shared.channels}))
    status.value='스마트폰 공유 승인창을 확인하세요'
    return
  }
  capture=new StudentCapture({actor:props.owner,event:props.event,csrf:props.csrf,onStatus:v=>{status.value=v}})
  try {await capture.start(shared)}catch(e){error.value=e.message}
}
async function stopShare(shared){
  capture?.stop()
  if(nativeAvailable)window.StudentSafetyNative.stopSharing()
  await send('stop_share',{share_id:shared.id,reason:'user_stop'},'share-commands')
}
async function replaySamples(){
  if(nativeAvailable){
    const selected=shares.value[0]
    if(!selected){error.value='대조할 공유 세션을 먼저 선택하세요';return}
    window.StudentSafetyNative.recoverShare(JSON.stringify({event_id:props.event,share_id:selected.id,actor_id:props.owner,channels:selected.channels}))
    return
  }
  try {await store.sendPending(props.owner,props.event,props.csrf,null,true);const left=await store.packetStatus(props.owner,props.event);status.value='대조 결과 · 미확인 '+left.pending.length+'건 · 개별 확인 필요 '+left.suspect+'건'}
  catch(e){error.value=e.message}
}
async function report(more=false){
  try{
    const params=more&&reportCursor.value?new URLSearchParams(reportCursor.value):new URLSearchParams({include_media:'false'})
    const result=await api('report/?'+params)
    history.value=more?[...history.value,...result.results]:result.results
    reportCursor.value=result.next?{...result.next,as_of:result.as_of,include_media:'false'}:null
  }catch(e){error.value=e.message}
}
async function exportReport(){
  busy.value=true
  const token=epoch,event=props.event
  try{
    const rows=[]
    let cursor={include_media:'true'}
    do{
      const result=await api('report/?'+new URLSearchParams(cursor))
      if(token!==epoch)throw Error('event_changed')
      rows.push(...result.results)
      cursor=result.next?{...result.next,as_of:result.as_of,include_media:'true'}:null
    }while(cursor)
    download('학생안전망_통합보고서.json',{event_id:event,generated_at:new Date().toISOString(),statistics:statistics.value,rows})
  }catch(e){error.value=e.message}finally{busy.value=false}
}
async function exportLocal(){
  const token=epoch,actor=props.owner,event=props.event
  try{
    const metadata=await store.exportPreserved(actor,event)
    if(token===epoch&&props.active&&actor===props.owner&&event===props.event)
      download('학생안전망_수신대조목록.json',metadata)
  }catch(e){if(token===epoch)error.value=e.message}
}
async function moreItems(){try{const d=await api('snapshot/?'+new URLSearchParams(itemCursor.value));items.value=mergeRows(d.items,items.value);itemCursor.value=d.next}catch(e){error.value=e.message}}
async function moreShares(){try{const d=await api('shares/?'+new URLSearchParams(shareCursor.value));shares.value=mergeRows(d.shares,shares.value);shareCursor.value=d.next}catch(e){error.value=e.message}}
async function alignEvidence(){
  try{evidenceRows.value=(await api('evidence/',{request_id:crypto.randomUUID(),refs:content().evidence})).evidence}
  catch(e){error.value=e.message}
}
function stopPlayback(){try{playerSource?.stop()}catch{}playerSource=null;player?.close().catch(()=>{});player=null;audioStatus.value='재생 중지'}
async function playShared(share){
  stopPlayback()
  const token=epoch
  player=new AudioContext()
  await player.resume()
  try{
    const list=await api('shares/'+share.id+'/sample-list/')
    const rows=list.samples.filter(r=>r.kind==='audio'&&r.disposition==='accepted').slice(0,20).reverse()
    if(!rows.length)throw Error('재생할 수신 확인 음성 없음')
    const chunks=[]
    for(const row of rows){
      const data=await api('samples/'+row.packet_id+'/read/',{request_id:crypto.randomUUID()})
      if(token!==epoch||!player)return
      chunks.push(data.payload)
    }
    const rate=chunks[0].sample_rate,channels=chunks[0].channels
    if(chunks.some(c=>c.sample_rate!==rate||c.channels!==channels))throw Error('음성 형식이 바뀐 구간입니다. 세션을 나누어 확인하세요.')
    const bytes=chunks.map(c=>Uint8Array.from(atob(c.pcm),v=>v.charCodeAt(0)))
    const frames=bytes.reduce((sum,b)=>sum+b.length/(2*channels),0)
    const buffer=player.createBuffer(channels,frames,rate)
    let offset=0
    for(const raw of bytes){const view=new DataView(raw.buffer);const count=raw.length/(2*channels)
      for(let channel=0;channel<channels;channel++)for(let i=0;i<count;i++)buffer.getChannelData(channel)[offset+i]=view.getInt16((i*channels+channel)*2,true)/32768
      offset+=count
    }
    playerSource=player.createBufferSource();playerSource.buffer=buffer;playerSource.connect(player.destination);playerSource.start()
    audioStatus.value='수신 원음 '+rows.length+'조각 재생 · 조각 사이의 수집 공백은 별도 이력에서 확인하세요'
  }catch(e){error.value=e.message;stopPlayback()}
}
watch(form,()=>{
  verified.value={}
  if(props.owner&&props.event)store.saveDraft(props.owner,props.event,form.value).catch(()=>{error.value='초안 저장 실패'})
},{deep:true})
watch(()=>[props.owner,props.event,props.active],async()=>{
  const token=++epoch
  stopPlayback()
  clearInterval(timer);capture?.stop('screen_or_account_changed')
  items.value=[];shares.value=[];history.value=[];verified.value={};consent.value=false;itemCursor.value=undefined;shareCursor.value=undefined
  if(!props.active||!props.event)return
  const draft=await store.loadDraft(props.owner,props.event)
  if(token!==epoch)return
  if(draft)form.value={...form.value,...draft}
  await refresh()
  timer=setInterval(refresh,5000)
},{immediate:true})
onUnmounted(()=>{epoch++;clearInterval(timer);capture?.stop('screen_closed');stopPlayback()})
</script>

<template>
<section class="inputs-panel workbench">
  <h2>{{role==='teacher'?'명령·근거·통합 보고서':'내 위치·음성 공유'}}</h2>
  <p v-if="error" role="alert">{{error}}</p>
  <template v-if="role==='teacher'">
    <fieldset :disabled="busy||!online">
      <legend>새 기록과 정정 내용</legend>
      <label>기록 종류<select v-model="form.kind"><option v-for="(label,key) in kinds" :key="key" :value="key">{{label}}</option></select></label>
      <label>학생<select v-model="form.member"><option value="">미지정</option><option v-for="m in students" :key="m.id" :value="m.id">{{m.display_name}}</option></select></label>
      <label>내용<textarea v-model="form.note" maxlength="2000"/></label>
      <label>근거 ID · field, observation, video, student<input v-model="form.evidence" placeholder="field:패킷UUID student:패킷UUID"></label>
      <label v-if="form.kind==='voice_command'">실행할 명령<select v-model="form.command"><option value="open_call">학생 호출</option><option value="set_mode">활동 모드 변경</option><option value="notice">5분 공지</option></select></label>
      <label v-if="form.kind==='activity_candidate'||form.command==='set_mode'">활동<select v-model="form.mode"><option value="preparation">준비</option><option value="moving">이동</option><option value="free">자유활동</option><option value="gathering">집합</option><option value="instruction">수업</option><option value="rest">휴식</option></select></label>
      <label v-if="form.kind==='speaker'">화자 후보 참가 ID<input v-model="form.candidates" placeholder="1,2"></label>
      <label v-if="form.kind==='assistant_query'">질문 방식<select v-model="form.query"><option value="event_status">행사·활동 현황</option><option value="unresolved_cases">미해결 SOS·호출</option><option value="gathering_status">집합 현황</option><option value="latest_positions">최근 위치</option><option value="natural_language">자유 질문 · AI 연결 대기</option></select></label>
      <label>교사의 직접 답변<textarea v-model="form.answer" maxlength="4000"/></label>
      <button @click="create">새 기록 보존</button>
      <button @click="alignEvidence">입력한 근거의 시간 대조</button>
    </fieldset>
    <article v-for="row in evidenceRows" :key="row.type+row.id"><p>{{row.type}} · {{row.id}}</p><p>측정 {{row.observed_at||'미확인'}} · 폰 기준 추정 {{row.estimated_phone_time||'없음'}} · 서버 수신 {{row.received_at}}</p><p v-if="row.time_uncertain">시각 오차·안경에서 폰까지의 전달 지연 확인 필요</p></article>
    <article v-for="item in items" :key="item.id" class="work-card">
      <h3>{{kinds[item.kind]}} · {{states[item.state]}} · v{{item.revision}}</h3>
      <p>{{item.data.note}}</p><p v-if="item.data.member_id">학생 참가 ID {{item.data.member_id}}</p>
      <details><summary>대상·명령·근거·결과 확인</summary><pre tabindex="0">{{JSON.stringify({data:item.data,result:item.result},null,2)}}</pre></details>
      <label><input type="checkbox" v-model="verified[item.id]" :disabled="busy">대상·내용·근거를 직접 확인했습니다.</label>
      <button @click="change(item,'confirm')" :disabled="busy||!verified[item.id]||!['proposed','candidate','unidentified'].includes(item.state)">확인 기록</button>
      <button v-if="['voice_command','activity_candidate'].includes(item.kind)" @click="change(item,'execute')" :disabled="busy||!verified[item.id]||item.state!=='confirmed'">확인된 명령 실행</button>
      <button @click="change(item,'revise')" :disabled="busy||['executed','cancelled'].includes(item.state)">위 내용으로 정정</button>
      <button v-if="item.kind==='assistant_query'" @click="change(item,'answer')" :disabled="busy||!form.answer">직접 답변 기록</button>
      <button @click="change(item,'cancel')" :disabled="busy||!form.note||['executed','cancelled'].includes(item.state)">위 내용을 사유로 취소</button>
    </article>
    <h3>학생 공유 세션</h3>
    <button v-if="itemCursor" @click="moreItems">이전 명령·검토 기록 더 보기</button>
    <article v-for="share in shares" :key="share.id"><p>학생 {{share.member_id}} · {{share.channels.join(' / ')}} · {{share.allowed?'공유 허용':share.reason}} · {{share.expires_at}}</p><button @click="stopShare(share)" :disabled="!share.allowed">공유 중지</button><button @click="playShared(share)">수신 원음 조회·재생</button></article>
    <p>{{audioStatus}}</p><button @click="stopPlayback">원음 재생 중지</button>
    <h3>통합 이력·통계</h3><pre tabindex="0">{{statistics}}</pre>
    <button @click="report(false)">이력 조회</button><button @click="report(true)" :disabled="!reportCursor">다음 이력</button>
    <button @click="exportReport" :disabled="busy">전체 통합 보고서 다운로드</button>
    <article v-for="row in history" :key="row.key"><strong>{{row.at}} · {{row.type}}</strong><pre tabindex="0">{{row}}</pre></article>
  </template>
  <template v-else>
    <p>공유할 채널을 선택하고 시작을 눌러 주세요. {{nativeAvailable?'스마트폰 고정 알림에서 공유 상태와 중지를 확인할 수 있습니다.':'웹에서는 화면을 유지해야 하며 화면을 떠나면 수집이 중지됩니다.'}}</p>
    <label><input type="checkbox" v-model="location">내 위치 공유</label>
    <label><input type="checkbox" v-model="audio">내 마이크 원음 공유</label>
    <label><input type="checkbox" v-model="consent">교사의 요청 이유와 만료 시각을 확인했고 선택한 채널 공유에 동의합니다.</label>
    <article v-for="r in requests" :key="r.id" :data-request-id="r.id"><p>{{r.reason}} · {{r.expires_at}}까지 · {{r.state}}</p><button @click="startShare(r)" :disabled="busy||!consent||!['requested','accepted'].includes(r.state)||shares.some(s=>s.request_id===r.id)">선택 채널 공유 시작</button></article>
    <p role="status">{{status}}</p>
    <article v-for="s in shares" :key="s.id" :data-share-id="s.id"><p>{{s.channels.join(' / ')}} · {{s.allowed?'공유 허용':s.reason}} · {{s.expires_at}}</p>
      <button @click="startCapture(s)" :disabled="!s.allowed||!consent">이 공유 수집 재개</button><button @click="stopShare(s)">즉시 중지</button></article>
    <button @click="replaySamples">보존된 미확인 조각 재전송·대조</button>
  </template>
  <h3>미확인 명령 {{pending.length}}건</h3>
  <button v-if="shareCursor" @click="moreShares">이전 공유 세션 더 보기</button>
  <article v-for="row in pending" :key="row.key"><span>{{row.command.action}} · {{row.command.request_id}}</span><button @click="recover(row)">수신 대조</button><button @click="recover(row,true)">같은 명령 재전송</button></article>
  <button @click="exportLocal">원문 제외 · 내 계정 수신 대조 목록 다운로드</button>
</section>
</template>
<style scoped>
.workbench label{display:block;margin:12px 0}.workbench input:not([type=checkbox]),.workbench textarea,.workbench select{width:100%;max-width:720px}
.workbench pre{white-space:pre-wrap;overflow-wrap:anywhere;font-size:12px;max-height:360px;overflow:auto}
.work-card{padding:16px;margin:16px 0;border:1px solid #ccd8e8;border-radius:12px}.workbench button{margin:4px}
</style>
