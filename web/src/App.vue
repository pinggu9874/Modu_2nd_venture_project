<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {accountFetch,advanceAccountEpoch} from './accountBoundary.js'
import './style.css'
import {buildInfo} from './buildInfo77.js'
import RiskReviews from './RiskReviews.vue'
import RiskRecovery from './RiskRecovery.vue'
import DeviceRecovery from './DeviceRecovery.vue'
import Gatherings from './Gatherings.vue'
import Enrollment from './Enrollment.vue'
import RecoveryPanel from './RecoveryPanel.vue'
import PreservationPanel from './PreservationPanel.vue'
import Operations from './Operations.vue'
import GlobalSosBanner from './GlobalSosBanner.vue'
import FieldConsole from './FieldConsole.vue'
import EventCreate79 from './EventCreate79.vue'
const owner=ref(null),workflowBlocked=ref(true),sosScope=ref(null)
function acceptSosScope(value){sosScope.value=value?.owner===owner.value&&value?.role==='teacher'?value:null}
function clearSosScope(value){if(value?.owner===owner.value&&value?.event_id===sosScope.value?.event_id)sosScope.value=null}
const view=ref(location.hash.startsWith('#join=')?'enrollment':'operations')
function showScannedEvent(){if(location.hash.startsWith('#join='))view.value='enrollment'}
onMounted(()=>window.addEventListener('hashchange',showScannedEvent,true))
onUnmounted(()=>window.removeEventListener('hashchange',showScannedEvent,true))

import DeviceCredentials from './DeviceCredentials.vue'
const deviceLocked=ref(false)
const reviewLocked=ref(false)
const user=ref(null), booting=ref(true), authBusy=ref(false), loginError=ref(''), username=ref(''), password=ref(''), csrf=ref('')
const events=ref([]), selected=ref(''), snapshot=ref(null), busy=ref(false), failure=ref(''), listFailure=ref(false), truncated=ref(false)
const lastChecked=ref(null), search=ref(''), filter=ref('all'), expanded=ref(null), clock=ref(performance.now()), fetchedAt=ref(0), online=ref(navigator.onLine)
let generation=0, authGeneration=0, controller, pollTimer, clockTimer, probing=false, alive=true
const sessionChannel=typeof BroadcastChannel!=='undefined'?new BroadcastChannel('student-safety-session-v044'):null
const reasonText={source_disabled:'사용 중지된 입력',no_observation:'아직 입력 없음',input_missing:'입력 누락',input_error:'입력 오류',unknown_observation_time:'관측 시각 미확인',clock_skew:'기기 시각 확인 필요',stale:'오래된 정보',media_not_verified:'음성·영상 원본 미확인'}
const guidance={source_disabled:'입력 출처가 사용 중지되어 있습니다. 등록 상태를 확인해 주세요.',no_observation:'받은 기록이 없습니다. 기기 연결과 전송 상태를 확인해 주세요.',input_missing:'기기가 입력 누락을 보고했습니다. 수집 상태를 확인해 주세요.',input_error:'기기가 수집 오류를 보고했습니다. 아래 오류 사유를 확인해 주세요.',unknown_observation_time:'언제 관측했는지 알 수 없어 최신 정보인지 확인할 수 없습니다.',clock_skew:'기기와 서버 시각이 맞지 않습니다. 자동 날짜·시간 설정을 확인해 주세요.',stale:'마지막 관측이 기준 시간을 넘었습니다. 새 입력이 들어오는지 확인해 주세요.',media_not_verified:'파일 정보만 저장되어 있습니다. 실제 원본 확인 기능은 아직 연결되지 않았습니다.'}
const errorText={permission_denied:'권한 거부',disconnected:'연결 끊김',sensor_unavailable:'센서 사용 불가',capture_failed:'수집 실패',unknown:'원인 미확인'}
const modalityText={location:'위치',audio:'음성',video:'영상'}, kindText={development:'개발용 입력',smartphone:'스마트폰',meta_glasses:'글래스'}
const selectedEvent=computed(()=>events.value.find(e=>e.id===selected.value))
const unconfirmed=computed(()=>!online.value||Boolean(failure.value))
const streams=computed(()=>(snapshot.value?.streams||[]).map(s=>{
  const reasons=[...s.assessment.reasons], age=s.assessment.age_seconds==null?null:s.assessment.age_seconds+Math.max(0,(clock.value-fetchedAt.value)/1000)
  if(age!=null&&age>s.assessment.freshness_seconds&&!reasons.includes('stale')&&!reasons.includes('clock_skew')) reasons.push('stale')
  return {...s,reasons,age,usable:s.assessment.input_state==='available'&&reasons.length===0&&!unconfirmed.value}
}))
const usableCount=computed(()=>streams.value.filter(s=>s.usable).length)
const filtered=computed(()=>streams.value.filter(s=>(!search.value||s.source.device_label.toLowerCase().includes(search.value.trim().toLowerCase()))&&(filter.value==='all'||(filter.value==='attention'?!s.usable:s.usable))))
function time(value){return value?new Intl.DateTimeFormat('ko-KR',{timeZone:'Asia/Seoul',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false}).format(new Date(value)):'기록 없음'}
function ageLabel(s){if(s.age==null)return '관측 시각 미확인';if(s.reasons.includes('clock_skew'))return '기기 시각 확인 필요';return s.age<60?`${Math.floor(s.age)}초 전 관측`:s.age<3600?`${Math.floor(s.age/60)}분 전 관측`:s.age<86400?`${Math.floor(s.age/3600)}시간 전 관측`:`${Math.floor(s.age/86400)}일 전 관측`}
function resetData(){sosScope.value=null;generation++;controller?.abort();busy.value=false;events.value=[];selected.value='';snapshot.value=null;lastChecked.value=null;expanded.value=null;failure.value='';listFailure.value=false;search.value='';filter.value='all'}
async function api(url,options={}){const actor=owner.value,g=authGeneration;const response=await accountFetch(url,{credentials:'same-origin',cache:'no-store',...options,headers:{'Content-Type':'application/json','X-CSRFToken':csrf.value,...(actor?{'X-Workflow-Actor':String(actor)}:{}),...options.headers}});if(!response.ok){const e=new Error('request');e.status=response.status;throw e}const data=await response.json();if(!alive||g!==authGeneration)throw new DOMException('Account changed','AbortError');return data}
function expireSession(){authGeneration++;advanceAccountEpoch();resetData();user.value=null;owner.value=null;csrf.value='';password.value='';authBusy.value=false;booting.value=false;deviceLocked.value=false;reviewLocked.value=false;workflowBlocked.value=true;loginError.value='현재 계정이나 접근 권한을 확인하지 못했습니다. 보관된 미확인 기록은 유지됩니다. 원래 계정으로 다시 로그인해 주세요.'}
function invalidated(event){if(owner.value&&event.detail?.actor===owner.value)expireSession()}
function sessionNotice(event){if(event.data?.type==='session-changed'&&(user.value||booting.value||authBusy.value))expireSession()}
async function verifySession(){
 if(!user.value||authBusy.value||probing||document.hidden||!online.value)return
 const actor=owner.value,g=authGeneration;probing=true
 try{const s=await api('/api/input/session/',{signal:AbortSignal.timeout(6000)});if(g!==authGeneration)return;if(!s.authenticated||s.user_id!==actor)expireSession();else csrf.value=s.csrf_token}catch(e){if(g===authGeneration&&[401,403].includes(e.status))expireSession()}finally{probing=false}
}
function visible(){if(!document.hidden)verifySession()}
async function loadStatus(){
  if(!user.value||!selected.value||busy.value)return
  const current=++generation,eventId=selected.value;controller?.abort();controller=new AbortController();const active=controller,timeout=setTimeout(()=>active.abort(),6000);busy.value=true
  try{const data=await api(`/api/input/events/${eventId}/status/`,{signal:active.signal});if(current!==generation||eventId!==selected.value)return;snapshot.value=data;fetchedAt.value=performance.now();clock.value=fetchedAt.value;lastChecked.value=data.evaluated_at;failure.value=''}
  catch(e){if(current!==generation)return;if(e.status===403){expireSession();return}if(e.status===404){snapshot.value=null;lastChecked.value=null;failure.value='이 행사를 조회할 수 없습니다. 행사 목록을 다시 불러와 주세요.'}else failure.value='서버 연결을 확인하지 못했습니다. 아래 정보는 마지막으로 받은 기록입니다.'}
  finally{clearTimeout(timeout);if(current===generation)busy.value=false}
}
async function chooseEvent(){generation++;controller?.abort();busy.value=false;snapshot.value=null;lastChecked.value=null;expanded.value=null;failure.value='';search.value='';filter.value='all';await loadStatus()}
async function loadEvents(){
  if(deviceLocked.value||reviewLocked.value)return
  const current=++generation;controller?.abort();busy.value=true;listFailure.value=false
  try{const data=await api('/api/input/events/',{signal:AbortSignal.timeout(6000)});if(current!==generation)return;events.value=data.results;truncated.value=data.truncated;if(!events.value.some(e=>e.id===selected.value)){selected.value=events.value[0]?.id||'';snapshot.value=null;lastChecked.value=null}failure.value=''}
  catch(e){if(current!==generation)return;if(e.status===403){expireSession();return}listFailure.value=true;failure.value='행사 목록을 불러오지 못했습니다. 연결을 확인하고 다시 시도해 주세요.'}
  finally{if(current===generation){busy.value=false;if(!listFailure.value)await loadStatus()}}
}
async function boot(){const g=++authGeneration;advanceAccountEpoch();booting.value=true;loginError.value='';try{const s=await api('/api/input/session/',{signal:AbortSignal.timeout(6000)});if(g!==authGeneration)return;csrf.value=s.csrf_token;if(s.authenticated){owner.value=s.user_id;user.value=s.username;await loadEvents()}}catch{if(g===authGeneration)loginError.value='서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.'}finally{if(g===authGeneration)booting.value=false}}
async function signIn(){const g=++authGeneration;advanceAccountEpoch();authBusy.value=true;loginError.value='';try{const s=await api('/api/input/session/',{signal:AbortSignal.timeout(6000)});if(g!==authGeneration)return;csrf.value=s.csrf_token;const result=await api('/api/input/session/login/',{method:'POST',body:JSON.stringify({username:username.value,password:password.value}),signal:AbortSignal.timeout(6000)});if(g!==authGeneration)return;csrf.value=result.csrf_token;owner.value=result.user_id;user.value=result.username;password.value='';resetData();sessionChannel?.postMessage({type:'session-changed'});await loadEvents()}catch(e){if(g===authGeneration)loginError.value=e.status===403?'아이디와 비밀번호를 확인해 주세요.':'로그인하지 못했습니다. 연결 상태를 확인하고 다시 시도해 주세요.'}finally{if(g===authGeneration)authBusy.value=false}}
async function signOut(){const g=++authGeneration;advanceAccountEpoch();authBusy.value=true;generation++;controller?.abort();busy.value=false;try{const r=await api('/api/input/session/logout/',{method:'POST',body:'{}',signal:AbortSignal.timeout(6000)});if(g!==authGeneration)return;csrf.value=r.csrf_token;resetData();user.value=null;owner.value=null;workflowBlocked.value=true;password.value='';loginError.value='';sessionChannel?.postMessage({type:'session-changed'})}catch{if(g===authGeneration)failure.value='로그아웃을 완료하지 못했습니다. 연결을 확인한 뒤 다시 눌러 주세요.'}finally{if(g===authGeneration)authBusy.value=false}}
function networkChanged(){online.value=navigator.onLine;if(online.value&&user.value&&!authBusy.value)loadEvents()}
onMounted(()=>{window.addEventListener('account-invalidated',invalidated);sessionChannel?.addEventListener('message',sessionNotice);boot();pollTimer=setInterval(()=>{if(online.value&&!document.hidden&&!authBusy.value){verifySession();listFailure.value?loadEvents():loadStatus()}},5000);clockTimer=setInterval(()=>{clock.value=performance.now()},1000);window.addEventListener('online',networkChanged);window.addEventListener('offline',networkChanged);window.addEventListener('focus',verifySession);window.addEventListener('pageshow',verifySession);document.addEventListener('visibilitychange',visible)})
onUnmounted(()=>{alive=false;authGeneration++;advanceAccountEpoch();generation++;controller?.abort();clearInterval(pollTimer);clearInterval(clockTimer);window.removeEventListener('account-invalidated',invalidated);sessionChannel?.close();window.removeEventListener('online',networkChanged);window.removeEventListener('offline',networkChanged);window.removeEventListener('focus',verifySession);window.removeEventListener('pageshow',verifySession);document.removeEventListener('visibilitychange',visible)})
</script>

<template>
  <a class="skip" href="#main">본문으로 이동</a>
  <div v-if="!user" class="login-shell">
    <div class="login-story"><div class="brand"><span class="brand-mark">S</span> 학생안전망 <small>행사 참여 공간</small></div><p class="eyebrow">현장 정보를, 더 명확하게</p><h1>입력의 상태부터<br>차근차근 확인하세요.</h1><p class="lead">어떤 기기에서, 언제 들어온 정보인지.<br>놓친 입력과 확인이 필요한 이유를 한곳에서 살펴봅니다.</p><div class="story-note"><span class="dot"></span> 현재 단계 · 입력 현황 확인<br><small>기기 전송과 교사 확인 기능을 검증 중입니다. AI 위험 판단은 연결되지 않았습니다.</small></div></div>
    <main id="main" class="login-card"><p class="eyebrow">학생과 교사의 행사 참여 공간</p><h2>학생안전망 로그인</h2><p class="muted">계정에 연결된 행사만 조회할 수 있습니다.</p><p v-if="booting" role="status">접속 상태를 확인하고 있습니다…</p><form v-else @submit.prevent="signIn"><label for="username">아이디</label><input id="username" v-model="username" autocomplete="username" required maxlength="150" :disabled="authBusy"><label for="password">비밀번호</label><input id="password" v-model="password" type="password" autocomplete="current-password" required maxlength="1024" :disabled="authBusy"><p v-if="loginError" class="error-text" role="alert">{{ loginError }}</p><button class="primary full" :disabled="authBusy">{{ authBusy?'로그인 중…':'로그인' }} <span aria-hidden="true">→</span></button></form><p class="login-help">계정이 없으면 행사 담당자에게 문의해 주세요.</p></main>
  </div>
  <div v-else class="workspace">
    <aside class="sidebar"><div class="brand"><span class="brand-mark">S</span> 학생안전망</div><p class="sidebar-caption">행사 참여 공간</p><nav aria-label="주 메뉴"><a href="#main" @click="view='field'" :aria-current="view==='field'?'page':undefined">교사 현장 상황판</a><a href="#main" @click="view='operations'" :aria-current="view==='operations'?'page':undefined">SOS·교사 확인</a><a href="#main" @click="view='enrollment'" :aria-current="view==='enrollment'?'page':undefined">▦ 참가 QR·승인</a><a href="#main" @click="view='gather'" :aria-current="view==='gather'?'page':undefined">◎ 안내·집합 확인</a><a v-if="events.length" href="#main" @click="view='inputs'" :aria-current="view==='inputs'?'page':undefined"><span aria-hidden="true">▦</span> 입력 현황</a><a href="#scope"><span aria-hidden="true">ⓘ</span> 현재 확인 범위</a></nav><div class="sidebar-foot"><span class="small-label">교사와 학생의 행사 공간</span><p>사람의 확인을 돕는<br>현장 정보의 시작</p></div></aside>
    <div class="workspace-body">
      <header class="topbar"><span class="breadcrumb">현장체험 <span>/</span> {{view==='field'?'교사 현장 상황판':view==='operations'?'SOS·교사 확인':view==='gather'?'안내·집합 확인':view==='enrollment'?'참가 QR·승인':'입력 현황'}}</span><div class="account"><details data-testid="build-info" style="max-width:320px;overflow-wrap:anywhere"><summary>앱 정보</summary><p>{{buildInfo.version}}</p><small>소스 SHA-256 · {{buildInfo.sourceSha256}}</small></details><span>{{ user }}</span><button class="text-button" @click="signOut" :disabled="authBusy||reviewLocked||deviceLocked">로그아웃</button></div></header>
      <GlobalSosBanner :owner="owner" :scope="sosScope" :online="online" :active="!authBusy&&view!=='operations'" @invalid="clearSosScope" @open="view='operations'"/>
      <nav class="mobile-navigation" aria-label="모바일 주 메뉴"><a href="#main" @click="view='field'" :aria-current="view==='field'?'page':undefined">현장 상황판</a><a href="#main" @click="view='operations'" :aria-current="view==='operations'?'page':undefined">SOS·교사 확인</a><a href="#main" @click="view='enrollment'" :aria-current="view==='enrollment'?'page':undefined">▦ 참가 QR·승인</a><a href="#main" @click="view='gather'" :aria-current="view==='gather'?'page':undefined">◎ 안내·집합 확인</a><a v-if="events.length" href="#main" @click="view='inputs'" :aria-current="view==='inputs'?'page':undefined">입력 현황</a></nav>
      <main id="main" class="dashboard">
<p v-if="workflowBlocked" class="notice">일반 업무의 미확인 기록을 보존하고 있습니다. SOS·교사 확인은 별도 보관함으로 계속 사용할 수 있습니다.</p>
<FieldConsole :owner="owner" :key="owner+'-field'" :csrf="csrf" :online="online" :active="!authBusy&&view==='field'" v-show="view==='field'"/>
<EventCreate79 :owner="owner" :csrf="csrf" :online="online" :active="!authBusy&&view==='field'" @created="loadEvents"/>
<Operations @sos-scope="acceptSosScope" :owner="owner" :key="owner+'-operations'" :csrf="csrf" :online="online" :active="!authBusy&&view==='operations'" v-show="view==='operations'"/>
<RiskRecovery :key="owner+'-risk-recovery'" :owner="owner" :csrf="csrf" :online="online" :active="!authBusy" />
<DeviceRecovery :key="owner+'-device-recovery'" :owner="owner" :csrf="csrf" :online="online" :active="!authBusy" />
<PreservationPanel :key="owner+'-preservation'" :owner="owner" :active="!authBusy" />
<RecoveryPanel :key="owner" :owner="owner" :csrf="csrf" :online="online" :active="!authBusy" @blocked="workflowBlocked=$event"/>
<Enrollment :owner="owner" :blocked="workflowBlocked" v-show="view==='enrollment'" :key="user+'-enrollment'" :csrf="csrf" :online="online" :active="!authBusy&&view==='enrollment'" @open-gather="view='gather'" />
<Gatherings :owner="owner" :blocked="workflowBlocked" v-show="view==='gather'" :key="user" :csrf="csrf" :online="online" :active="!authBusy&&view==='gather'" />
<div v-show="view==='inputs'">
        <div class="page-heading"><div><p class="eyebrow">기기 상태</p><h1>입력 현황</h1><p class="muted">행사에 연결된 입력의 시각과 상태를 확인하세요.</p></div><div class="live-label" :class="{uncertain:unconfirmed}"><span class="dot"></span>{{ unconfirmed?'연결 재확인 필요':busy?'확인 중':'5초마다 자동 확인' }}</div></div>
        <section class="event-bar" aria-label="행사 선택"><div class="event-control"><label for="event">확인할 행사</label><select id="event" v-model="selected" @change="chooseEvent" :disabled="!events.length||authBusy||reviewLocked||deviceLocked"><option v-if="!events.length" value="">조회할 행사 없음</option><option v-for="event in events" :key="event.id" :value="event.id">{{ event.name }}</option></select></div><div class="checked"><span>마지막 서버 확인 · 한국 시간</span><strong>{{ time(lastChecked) }}</strong></div><button class="secondary" @click="loadEvents" :disabled="busy||authBusy||reviewLocked||deviceLocked">{{ busy?'확인 중…':'새로고침' }}</button></section>
        <div v-if="!online||failure" class="connection-banner" role="alert"><strong>{{ !online?'인터넷 연결이 끊겼습니다.':'현재 정보를 확인할 수 없습니다.' }}</strong><p>{{ failure||'아래 정보는 마지막으로 받은 기록입니다. 현재 상태는 재확인이 필요합니다.' }}</p></div>
        <p v-if="truncated" class="muted">최근 행사 100개만 표시합니다. 이전 행사 조회는 후속 기능으로 준비합니다.</p>
        <div class="notice"><span class="notice-icon" aria-hidden="true">i</span><p><strong>입력 상태와 학생의 안전 상태는 다릅니다.</strong> 입력이 있어도 안전·출석을 확인한 것은 아닙니다. AI 위험 판단은 아직 연결되지 않았습니다.</p></div>
        <section v-if="snapshot" class="stats" aria-label="입력 요약"><div class="stat"><span>등록된 입력</span><strong data-testid="total-count">{{ streams.length }}<small>개</small></strong><p>행사에 연결된 출처</p></div><div class="stat"><span>입력 조건 충족</span><strong data-testid="usable-count">{{ usableCount }}<small>개</small></strong><p>{{ unconfirmed?'연결 복구 후 재확인 필요':'형식·관측 시각 기준' }}</p></div><div class="stat attention"><span>확인 필요</span><strong data-testid="attention-count">{{ streams.length-usableCount }}<small>개</small></strong><p>{{ unconfirmed?'현재 상태 확인 불가':'누락·오류·시간 등 확인' }}</p></div><div class="stat ai"><span>AI 위험 판단</span><strong>미연결</strong><p>안전 여부는 판단하지 않음</p></div></section>
        <section class="inputs-panel" aria-labelledby="input-list-title">
          <div class="panel-title"><div><h2 id="input-list-title">기기별 입력 <span v-if="snapshot">{{ streams.length }}</span></h2><p class="muted">{{ selectedEvent?.name||'행사를 선택해 주세요.' }}</p></div><span v-if="streams.some(s=>s.source.kind==='development')" class="fixture-tag">개발용 입력 포함</span></div>
          <div v-if="snapshot&&streams.length" class="toolbar"><div class="filters" role="group" aria-label="상태 필터"><button v-for="item in [['all','전체'],['attention','확인 필요'],['usable','조건 충족']]" :key="item[0]" :aria-pressed="filter===item[0]" @click="filter=item[0]">{{ item[1] }}</button></div><label class="search"><span class="sr-only">기기 이름 검색</span><input v-model="search" type="search" placeholder="기기 이름 검색"></label></div>
          <div v-if="!events.length&&!busy&&!listFailure" class="empty"><span class="empty-symbol" aria-hidden="true">◇</span><h3>아직 연결된 행사가 없습니다</h3><p>계정에 행사가 등록되면 이곳에서 입력 상태를 확인할 수 있습니다.</p></div>
          <div v-else-if="!snapshot" class="empty"><h3>{{ busy?'입력 상태를 불러오는 중입니다':'입력 상태를 표시할 수 없습니다' }}</h3><p>{{ busy?'서버에 저장된 최신 기록을 확인하고 있습니다.':'행사를 선택하거나 새로고침을 눌러 주세요.' }}</p></div>
          <div v-else-if="!streams.length" class="empty"><span class="empty-symbol" aria-hidden="true">◇</span><h3>등록된 입력 출처가 없습니다</h3><p>기기를 연결한 상태로 간주하지 않습니다. 입력 출처 등록이 먼저 필요합니다.</p></div>
          <div v-else-if="!filtered.length" class="empty"><h3>조건에 맞는 입력이 없습니다</h3><p>검색어나 상태 필터를 변경해 주세요.</p></div>
          <div v-else class="stream-list"><article v-for="s in filtered" :key="s.source.id" class="stream" :data-source-id="s.source.id"><div class="stream-main"><div class="source-icon" aria-hidden="true">{{ s.source.modality==='location'?'◎':s.source.modality==='audio'?'≈':'▷' }}</div><div class="source-name"><h3>{{ s.source.device_label }}</h3><p>{{ kindText[s.source.kind]||'출처 미확인' }} <span>·</span> {{ modalityText[s.source.modality]||s.source.modality }}</p></div><div class="observation-time"><strong>{{ s.latest_observation_id?ageLabel(s):'수신 기록 없음' }}</strong><span>{{ s.observed_at?time(s.observed_at):'관측 시각 미확인' }}</span></div><div class="stream-status"><span class="badge" :class="s.usable?'available':'attention'">{{ unconfirmed?'현재 상태 미확인':s.usable?'입력 조건 충족':'확인 필요' }}</span><span class="reason-summary">{{ s.usable?'안전 판정 아님':s.reasons.map(r=>reasonText[r]||'알 수 없는 상태').join(' · ')||'연결 재확인 필요' }}</span></div><button class="detail-button" :aria-expanded="expanded===s.source.id" :aria-controls="'detail-'+s.source.id" @click="expanded=expanded===s.source.id?null:s.source.id">{{ expanded===s.source.id?'접기':'상세 보기' }} <span aria-hidden="true">{{ expanded===s.source.id?'−':'+' }}</span></button></div><div v-if="expanded===s.source.id" :id="'detail-'+s.source.id" class="details"><div><h4>확인할 내용</h4><p v-if="unconfirmed">연결이 복구될 때까지 아래 기록을 현재 상태로 사용하지 마세요.</p><ul v-if="s.reasons.length"><li v-for="reason in s.reasons" :key="reason">{{ guidance[reason]||'알 수 없는 입력 상태입니다. 기록을 확인해 주세요.' }}</li></ul><p v-else>입력 형식과 관측 시각 조건을 통과했습니다. 실제 위치의 정확성이나 학생의 안전을 확인한 것은 아닙니다.</p><p v-if="s.error_code"><strong>기기 보고 사유:</strong> {{ errorText[s.error_code]||'원인 미확인' }}</p></div><dl><div><dt>연결된 행사</dt><dd>{{ selectedEvent?.name }}</dd></div><div><dt>마지막 관측</dt><dd>{{ time(s.observed_at) }}</dd></div><div><dt>서버 수신</dt><dd>{{ time(s.received_at) }}</dd></div><div><dt>출처 확인 수준</dt><dd>등록 정보 기준 · 실기기 인증 전</dd></div><div><dt>시간 기준</dt><dd>{{ s.assessment.freshness_seconds }}초 · 개발용 기본값</dd></div></dl></div></article></div>
        </section>
        <RiskReviews v-if="selected" :key="owner+'-'+selected" :owner="owner" :active="!authBusy&&view==='inputs'" :event-id="selected" :csrf="csrf" :online="online" @expired="expireSession" @locked="reviewLocked=$event" />
        <DeviceCredentials v-if="selected" :key="owner+'-'+selected" :owner="owner" :active="!authBusy&&view==='inputs'" :event-id="selected" :csrf="csrf" :online="online" @expired="expireSession" @locked="deviceLocked=$event" />
        <footer id="scope" class="scope"><h2>현재 확인할 수 있는 범위</h2><p>시험 장치의 입력 시각·수신 확인·교사 조치 기록을 확인합니다. 영상·음성의 AI 의미 판단은 연결되지 않았습니다. 화면 연결만으로 학생의 출석이나 안전을 확정하지 않습니다.</p><span>학생안전망 · {{buildInfo.version}}</span></footer>
      </div></main>
    </div>
  </div>
</template>
