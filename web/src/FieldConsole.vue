<script setup>

import {ref,computed,watch,onUnmounted} from 'vue'

import {accountFetch} from './accountBoundary.js'

import * as box from './fieldOutbox.js'

import WorkBench from './WorkBench.vue'

import UncertainLocations from './UncertainLocations.vue'

import { locationMetadata, noticePositions, uncertainPosition, withFreshness } from './locationStatus.js'

import FieldMap from './FieldMap.vue'
import StoragePlan78 from './StoragePlan78.vue'
import QueryHelper79 from './QueryHelper79.vue'

import {freshness78} from './freshness78.js'

const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})

const events=ref([]),event=ref(''),data=ref(null),error=ref(''),busy=ref(false),pending=ref([]),last=ref(null)

const defaults=()=>({label:'교사 S21',sources:'',title:'',place:'',instructions:'',due:'',lat:'',lon:'',radius:'',groups:'',notice:'',note:'',member:'',topic:'activity_correction',evidence:''})

const form=ref(defaults())

const newId=()=>crypto.randomUUID()

function clothingImage(base64){

  if(!base64)return ''

  const bytes=Uint8Array.from(atob(base64),x=>x.charCodeAt(0))

  if(bytes.length!==48*48*3)return ''

  const canvas=document.createElement('canvas');canvas.width=canvas.height=48

  const ctx=canvas.getContext('2d'),image=ctx.createImageData(48,48)

  for(let i=0;i<48*48;i++){image.data[i*4]=bytes[i*3];image.data[i*4+1]=bytes[i*3+1];image.data[i*4+2]=bytes[i*3+2];image.data[i*4+3]=255}

  ctx.putImageData(image,0,0);return canvas.toDataURL('image/png')

}

const role=computed(()=>events.value.find(x=>x.id===event.value)?.role),requests=ref([]),studentPlan=ref({}),rgb=ref(''),photoChecked=ref(false),priorPhoto=ref(null),photoDescription=ref(''),fileKey=ref(0)

function clearPhoto(){rgb.value='';priorPhoto.value=null;photoChecked.value=false;photoDescription.value='';fileKey.value++}

watch(()=>form.value.member,clearPhoto)

async function photo(e){const file=e.target.files?.[0],id=event.value,m=form.value.member;clearPhoto();if(!file||!m)return;if(file.size>8*1024*1024){error.value='8 MiB 이하 사진을 선택하세요.';return}const bitmap=await createImageBitmap(file);try{if(id!==event.value||m!==form.value.member)return;const c=document.createElement('canvas');c.width=c.height=48;const ctx=c.getContext('2d');ctx.drawImage(bitmap,0,0,48,48);const bytes=ctx.getImageData(0,0,48,48).data;let out='';for(let i=0;i<bytes.length;i+=4)out+=String.fromCharCode(bytes[i],bytes[i+1],bytes[i+2]);rgb.value=btoa(out)}finally{bitmap.close()}}

async function lookupPhoto(){const id=event.value,m=form.value.member,g=epoch;if(!m)return;const r=await accountFetch(`/api/field/events/${id}/students/${m}/clothing/`,{method:'POST',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)},body:JSON.stringify({request_id:newId()})});if(!r.ok)throw Error('복장 조회 실패');const d=await r.json();if(g===epoch&&id===event.value&&m===form.value.member)priorPhoto.value=d}

async function savePhoto(){if(!photoChecked.value||!rgb.value||!form.value.member)return;const g=epoch,m=form.value.member,source=rgb.value;await lookupPhoto();if(epoch!==g||form.value.member!==m||rgb.value!==source||!photoChecked.value)return;await act('register_clothing',{member_id:Number(form.value.member),rgb48:rgb.value,description:photoDescription.value,face_excluded:true,previous_id:priorPhoto.value?.previous_id||null});clearPhoto()}



let epoch=0,timer

const clock=ref(performance.now()),receivedMono=ref(null)

const clockTimer=setInterval(()=>{clock.value=performance.now()},1000)

function clearInactiveForm(){pending.value=[];form.value=defaults()}

const modes={preparation:'준비',moving:'이동',free:'자유활동',gathering:'집합',instruction:'집체교육',rest:'휴식'}

const phoneLabels={wifi:'와이파이',cellular:'이동통신',ethernet:'유선망',offline:'연결 끊김',other:'기타 연결',connected:'연결됨',disconnected:'연결 끊김',granted:'허용',denied:'허용되지 않음',allowed:'수집 허용',offline_allowed:'오프라인 보관 허용'}

const phoneLabel=value=>phoneLabels[value]||'미확인'

const actionNames={set_mode:'활동 변경',notice:'알림 등록',ack_notice:'알림 인지 기록',start_session:'기기 연결 시작',end_session:'기기 연결 종료',publish_plan:'계획 게시',register_clothing:'복장 등록',respond_listen:'음성 요청 응답',listen_request:'음성 확인 요청'}

const locations=computed(()=>{

  const elapsed=Math.max(0,clock.value-(receivedMono.value??clock.value))

  return [...(data.value?.locations||[]),...(data.value?.student_locations||[])]

    .map(p=>freshness78(p,elapsed,!props.online||Boolean(error.value),30))

})

const deviceStatuses=computed(()=> (data.value?.device_status||[]).map(p=>freshness78(p,clock.value-(receivedMono.value??clock.value),!props.online||Boolean(error.value),60)))

const positionNotices=computed(()=>noticePositions(locations.value))

const uncertainPoints=computed(()=>data.value?.closed?[]:locations.value.filter(uncertainPosition))

const uncertainNotices=computed(()=>{

  const notices=new Map((data.value?.notices||[]).map(n=>[n.id,n]))

  const result=new Map()

  for(const p of uncertainPoints.value){

    const note=notices.get('rule:'+p.source_id+':location_stale')||notices.get('rule:'+p.source_id+':outside_candidate')

    if(note)result.set(p.source_id,note.id)

  }

  return result

})

const mainNotices=computed(()=>{

  const moved=new Set(uncertainNotices.value.values())

  return (data.value?.notices||[]).filter(n=>!moved.has(n.id))

})

async function get(url){const r=await accountFetch(url,{credentials:'same-origin',headers:{'X-Workflow-Actor':String(props.owner)}});if(!r.ok){const x=Error('조회 실패 '+r.status);x.status=r.status;throw x};return r.json()}

async function refresh(){if(!props.active||!event.value)return;const e=epoch,id=event.value;try{const student=role.value==='student';const d=await get(`/api/field/events/${id}/${student?'student-requests':'snapshot'}/`);if(e!==epoch||id!==event.value||!props.active)return;data.value=student?null:d;requests.value=student?d.requests:[];studentPlan.value=student?d.plan:{};last.value=new Date();receivedMono.value=performance.now();error.value='';pending.value=(await box.rows(props.owner)).filter(x=>x.event===id&&!x.confirmed)}catch(x){if(e===epoch){error.value=x.message;if([401,403,404,410].includes(x.status)){data.value=null;requests.value=[];studentPlan.value={};last.value=null;receivedMono.value=null;clearPhoto()}}}}

async function select(){const token=++epoch,id=event.value;data.value=null;requests.value=[];clearPhoto();pending.value=[];last.value=null;receivedMono.value=null;error.value='';form.value=defaults();if(!id)return;const saved=await box.readDraft(props.owner,id);if(token!==epoch||event.value!==id)return;form.value={...defaults(),...saved};await refresh()}

async function persist(){try{await box.draft(props.owner,event.value,form.value)}catch{error.value='작성 내용을 보관하지 못했습니다. 저장 공간을 확인하세요.'}}

async function act(action,value){if(busy.value||(!data.value&&role.value!=='student')||!props.active||!props.online)return;busy.value=true;const e=epoch;try{await persist();const r=await box.queue(props.owner,event.value,{request_id:crypto.randomUUID(),action,expected_revision:data.value?.revision||0,data:value});await box.submit(r,props.csrf);if(e===epoch)await refresh()}catch(x){if(e===epoch){error.value='처리 확인 필요: '+x.message;pending.value=(await box.rows(props.owner)).filter(x=>x.event===event.value&&!x.confirmed)}}finally{busy.value=false}}

async function recover(r,send=false){busy.value=true;try{const d=await box.submit(r,props.csrf,!send);error.value=d.state==='not_recorded'?'서버에 기록되지 않았습니다. 같은 요청 재전송을 선택할 수 있습니다.':'';await refresh()}catch(x){error.value=x.message}finally{busy.value=false}}

async function exportHistory(){busy.value=true;try{const all=[];let before='';do{const d=await get(`/api/field/events/${event.value}/history/${before?'?before='+before:''}`);all.push(...d.results);before=d.next_cursor}while(before);const blob=new Blob([JSON.stringify({event_id:event.value,exported_at:new Date().toISOString(),history:all},null,2)],{type:'application/json'});const u=URL.createObjectURL(blob),a=document.createElement('a');a.href=u;a.download='학생안전망_현장운영_이력.json';a.click();URL.revokeObjectURL(u)}catch(x){error.value=x.message}finally{busy.value=false}}

function publish(){let groups=[];try{groups=form.value.groups.trim().split(/\n/).filter(Boolean).map(line=>{const [name,ids]=line.split(':');return {name:name.trim(),members:ids.split(',').map(x=>Number(x.trim()))}})}catch{error.value='조 이름: 학생 ID, 학생 ID 형식으로 입력하세요.';return}act('publish_plan',{groups,title:form.value.title,place:form.value.place,instructions:form.value.instructions,due_at:form.value.due?new Date(form.value.due).toISOString():null,zone:form.value.lat!==''&&form.value.lon!==''?{lat:Number(form.value.lat),lon:Number(form.value.lon),radius_m:Number(form.value.radius)}:null})}

watch(()=>[props.active,props.owner],async()=>{epoch++;clearInterval(timer);data.value=null;requests.value=[];studentPlan.value={};last.value=null;receivedMono.value=null;clearPhoto();clearInactiveForm();if(!props.active)return;try{const e=epoch,d=await get('/api/operations/events/');if(e!==epoch)return;events.value=d.results;if(!event.value&&events.value.length)event.value=events.value[0].id;await select();timer=setInterval(refresh,5000)}catch(x){error.value=x.message}},{immediate:true})

onUnmounted(()=>{epoch++;clearInterval(timer);clearInterval(clockTimer)})

</script>

<template><section class="field-console"><div class="page-heading"><div><p class="eyebrow">현장 운영</p><h1>교사 현장 상황판</h1><p>위치·알림·수동 운영 · AI 판단 미연결</p></div><button @click="refresh" :disabled="busy">새로고침</button></div>

<label>행사 <select v-model="event" @change="select" :disabled="busy"><option v-for="e in events" :value="e.id" :key="e.id">{{e.name}}</option></select></label>

<p v-if="error||!online" role="alert" class="connection-banner">{{error||'오프라인입니다. 아래 정보는 마지막 조회 기록입니다.'}}</p><p>마지막 조회 {{last?.toLocaleTimeString()||'없음'}} · 위치 점은 실제 지도 배경이 없는 상대 위치도입니다.</p>

<section v-if="role==='student'" class="inputs-panel"><h2>내 행사 계획</h2><p>{{studentPlan.title||'게시된 계획 없음'}} · {{studentPlan.place}} · {{studentPlan.my_group||'조 미지정'}}</p><p>{{studentPlan.instructions}}</p><h2>나에게 온 현장 확인 요청</h2><p>아래 공유 화면에서 위치·음성을 선택하고 시작할 수 있습니다. 수락 버튼만으로 센서는 켜지지 않습니다.</p><article v-for="r in requests" :key="r.id"><strong>{{r.reason}}</strong><p>{{r.expires_at}}까지 · {{r.state}}</p><button v-if="r.state==='requested'" @click="act('respond_listen',{target:r.id,state:'accepted'})">수락</button><button v-if="r.state==='requested'" @click="act('respond_listen',{target:r.id,state:'declined'})">거절</button><button v-if="r.state==='accepted'" @click="act('respond_listen',{target:r.id,state:'stopped'})">중지</button></article><p v-if="!requests.length">활성 요청 없음</p><article v-for="r in pending" :key="r.key"><button @click="recover(r)">내 미확인 응답 대조</button><button @click="recover(r,true)">같은 응답 재전송</button></article></section>



<div v-if="data"><p class="notice" v-if="data.closed">종료된 행사입니다. 기존 기록은 보존되고 새 수집·운영 변경은 차단됩니다.</p>

<section class="inputs-panel"><h2>우선 확인</h2><p>현재 활동: {{modes[data.mode]}} · 최근 위치 {{locations.filter(x=>!x.stale).length}}개 · 확인 필요 {{locations.filter(x=>x.stale).length}}개</p><p v-if="!mainNotices.length && !uncertainPoints.length">현재 표시할 알림 없음 · 안전 확인을 의미하지 않습니다.</p><article v-for="n in mainNotices" :key="n.id" class="field-row"><strong>{{n.priority===3?'긴급 · ':''}}{{n.text}}</strong><span v-if="n.kind==='outside_candidate'" class="candidate-tag">△ 이탈 후보</span><small v-if="positionNotices.has(n.id)">{{locationMetadata(positionNotices.get(n.id))}}</small><button :disabled="busy||!online" @click="act('ack_notice',{notice_id:n.id,stage:'human_ack'})">알림 확인 기록</button><span v-if="n.case_id">SOS·교사 확인 메뉴에서 조치·직접 확인을 이어가세요.</span></article><UncertainLocations :points="uncertainPoints"><template #action="{point}">

<button v-if="uncertainNotices.has(point.source_id)" :disabled="busy||!online" @click="act('ack_notice',{notice_id:uncertainNotices.get(point.source_id),stage:'human_ack'})">알림 확인 기록</button>

</template></UncertainLocations></section>

</div>



<div v-if="data">
<QueryHelper79 :owner="owner" :event="event" :csrf="csrf" :active="active" :online="online" />
<StoragePlan78 :key="owner+':'+event" :owner="owner" :event="event" :csrf="csrf" :online="online" :active="active" />


<section class="inputs-panel"><h2>위치 현황</h2><p v-for="p in locations" :key="p.source_id" data-testid="location-freshness"><strong>{{p.label}} · {{p.freshness_label}}</strong> · {{p.age_label}}</p><FieldMap :locations="locations" :zone="data.plan?.zone" /></section>

<section class="inputs-panel"><h2>스마트폰 단말 상태</h2><p v-if="!data.device_status?.length">수신된 단말 상태가 없습니다.</p><article v-for="d in deviceStatuses" :key="d.source_id" class="field-row"><strong>{{d.label}}</strong><p><strong :class="d.stale?'connection-banner':''" data-testid="device-freshness">{{d.freshness_label}}</strong> · {{d.age_label}} · {{d.observed_at}}</p><p>폰 배터리 {{d.phone.battery_percent}}% · 망 {{phoneLabel(d.phone.network||d.phone.connection)}} · 수집 {{phoneLabel(d.phone.capture)}}</p><p>위치 권한 {{phoneLabel(d.phone.location_permission||d.phone.permission)}} · 폰 마이크 {{phoneLabel(d.phone.microphone_permission)}} · 알림 {{phoneLabel(d.phone.notification_permission)}}</p><p>보존 {{d.phone.storage_bytes==null?'미확인':(d.phone.storage_bytes/1048576).toFixed(1)+' MiB'}} · 여유 {{d.phone.free_bytes==null?'미확인':(d.phone.free_bytes/1073741824).toFixed(2)+' GiB'}}</p><p>폰 온도 {{d.phone_temperature_c == null ? '미확인' : d.phone_temperature_c+' °C'}} · 안경 배터리 {{d.glasses_battery_percent > 0 ? d.glasses_battery_percent+'%' : '미확인'}}</p><p v-if="d.phone.video_received">최근 수신 {{d.phone.video_received.width}}×{{d.phone.video_received.height}} · {{(d.phone.video_received.fps_x100/100).toFixed(1)}} fps · {{Math.round(d.phone.video_received.bitrate_bps/1000)}} kbps</p></article></section>

<fieldset :disabled="busy||!online||data.closed"><legend>수동 활동 모드 · {{modes[data.mode]}}</legend><button v-for="(label,m) in modes" :key="m" @click="act('set_mode',{mode:m})">{{label}}</button></fieldset>

<details><summary>계획 게시·위치 경계</summary><fieldset :disabled="busy||!online||data.closed" @input="persist"><label>제목<input v-model="form.title" maxlength="100"></label><label>장소<input v-model="form.place" maxlength="100"></label><label>안내<textarea v-model="form.instructions" maxlength="1000"/></label><label>조 편성 (한 줄에 조 이름: 참가 ID, 참가 ID)<textarea v-model="form.groups" /></label><small>{{data.students.map(m=>m.id+': '+m.display_name).join(' · ')}}</small><label>예정 시각<input v-model="form.due" type="datetime-local"></label><label>중심 위도<input v-model="form.lat" type="number" step="any"></label><label>중심 경도<input v-model="form.lon" type="number" step="any"></label><label>반경(m)<input v-model="form.radius" type="number" min="10"></label><button @click="publish">새 버전 게시</button></fieldset><pre>{{data.plan}}</pre></details>

<details><summary>교사 수집 세션 연결</summary><fieldset :disabled="busy||!online||data.closed" @input="persist"><p>입력 현황에서 등록한 출처 ID를 사용합니다. 학생에게 연결된 출처는 사용할 수 없습니다. 채널별 기기 자격은 별도로 발급합니다.</p><label>기기 이름<input v-model="form.label" maxlength="80"></label><label>위치·음성·영상 출처 ID (쉼표로 구분)<textarea v-model="form.sources"/></label><button @click="act('start_session',{session_id:newId(),label:form.label,sources:form.sources.split(',').map(x=>x.trim()).filter(Boolean)})">교사 세션 등록</button></fieldset><article v-for="s in data.sessions" :key="s.id"><strong>{{s.label}}</strong><p>세션 {{s.id}} · {{s.ended_at?'종료':'열림'}}</p><p v-for="c in s.channels" :key="c.source_id">{{c.modality}} · {{c.source_id}}</p><button v-if="!s.ended_at" @click="act('end_session',{session_id:s.id})" :disabled="busy||!online">수집 세션 종료</button></article></details>

<details><summary>교사 공지·후속 AI 연결용 수동 기록</summary><fieldset :disabled="busy||!online||data.closed" @input="persist"><label>공지<input v-model="form.notice" maxlength="500"></label><button @click="act('notice',{text:form.notice,priority:2,expires_at:new Date(Date.now()+600000).toISOString()})">10분 공지 전달</button><label>기록 종류<select v-model="form.topic"><option value="activity_correction">활동 정정</option><option value="clothing">복장 등록 메모</option><option value="speaker">화자 확인 메모</option><option value="risk_candidate">위험 후보 수동 기록</option><option value="assistant_request">AI 연결 대기 질문</option></select></label><label>학생 참가 ID (선택)<select v-model="form.member"><option value="">선택 없음</option><option v-for="m in data.students" :key="m.id" :value="m.id">{{m.display_name}}</option></select></label><label>근거 패킷 ID (선택)<input v-model="form.evidence"></label><label>내용<textarea v-model="form.note" maxlength="1000"/></label><button @click="act('annotation',{topic:form.topic,member_id:form.member?Number(form.member):null,note:form.note,evidence_id:form.evidence||null,confirmed:false})">수동 기록 보존</button><button @click="act('listen_request',{member_id:Number(form.member),reason:form.note,expires_at:new Date(Date.now()+300000).toISOString()})">학생 긴급 음성 연결 요청 기록</button><p>질문·음성 요청 기록만으로 AI 응답이나 학생 마이크가 실행되지는 않습니다.</p></fieldset></details>

<details><summary>당일 복장 수동 등록</summary><fieldset :disabled="busy||!online||data.closed"><label>대상 학생<select v-model="form.member"><option value="">선택</option><option v-for="m in data.students" :key="m.id" :value="m.id">{{m.display_name}}</option></select></label><label>얼굴을 제외하고 옷만 자른 사진<input :key="fileKey" type="file" accept="image/jpeg,image/png" @change="photo"></label><p>사진은 48×48 RGB 견본으로만 등록합니다. 자동 학생 식별은 하지 않습니다.</p><label>복장 설명<input v-model="photoDescription" maxlength="300"></label><label><input type="checkbox" v-model="photoChecked">대상과 얼굴 제외를 직접 확인했습니다.</label><button :disabled="!photoChecked||!rgb||!photoDescription" @click="savePhoto">새 버전 등록</button><button :disabled="!form.member" @click="lookupPhoto">현재 등록 조회</button><p v-if="priorPhoto">{{priorPhoto.registered?priorPhoto.description:'등록 없음'}}</p><figure v-if="priorPhoto?.registered"><img :src="clothingImage(priorPhoto.rgb48)" width="144" height="144" alt="학생에게 수동 연결한 복장 견본"><figcaption>{{priorPhoto.registered_day}} · {{priorPhoto.current_day?'오늘 등록':'이전 날짜의 참고 자료'}} · 얼굴 제외 여부는 등록자가 확인</figcaption></figure><img v-if="rgb" :src="clothingImage(rgb)" width="144" height="144" alt="새로 등록할 복장 견본"></fieldset></details>

<section class="inputs-panel"><h2>미확인 명령 {{pending.length}}건</h2><article v-for="r in pending" :key="r.key"><span>{{actionNames[r.command.action]||'현장 요청'}} · 요청 번호 {{r.command.request_id}}</span><button :disabled="busy||!online" @click="recover(r)">수신 대조</button><button :disabled="busy||!online" @click="recover(r,true)">같은 요청 재전송</button></article><p>오류가 나도 원문을 삭제하지 않습니다. 계정이 일치할 때만 대조합니다.</p></section>

<section class="inputs-panel"><h2>작업 이력</h2><button @click="exportHistory" :disabled="busy||!online">전체 이력 JSON 내보내기</button><p>저장된 입력 본문 {{data.stored_bytes==null?'용량 미확인':data.stored_bytes.toLocaleString()+'바이트'}} · 이력 최신 100건 표시</p><article v-for="h in data.history" :key="h.id"><time>{{h.created_at}}</time> · {{actionNames[h.command.action]||'현장 운영 기록'}} · 작업자 {{h.actor_id}}</article></section>

</div><WorkBench v-if="event" :key="owner+':'+event" :owner="owner" :event="event" :role="role" :csrf="csrf" :active="active" :online="online" :students="data?.students||[]" /></section></template>

<style scoped>.field-console label{display:block;margin:12px 0}.field-console input,.field-console textarea,.field-console select{display:block;max-width:100%;width:100%;padding:10px}.field-console button{margin:6px;padding:10px 14px;border:1px solid #bac9e0;border-radius:10px;background:#edf3ff;color:#193f82}.field-console fieldset,.field-console details{border:1px solid #d9e2ef;border-radius:14px;padding:18px;margin:16px 0;background:white}.field-row{display:flex;flex-wrap:wrap;gap:12px;align-items:center;padding:14px 0;border-bottom:1px solid #e2e8f0}.field-console pre{white-space:pre-wrap;overflow-wrap:anywhere}.field-console summary{cursor:pointer;font-weight:600}</style>

