<script setup>
import {ref,watch,onUnmounted} from 'vue'
import {accountFetch} from './accountBoundary.js'
const props=defineProps({owner:Number,event:String,csrf:String,online:Boolean,active:Boolean})
const data=ref(null),hours=ref(1),teachers=ref(1),busy=ref(false),error=ref('')
let generation=0
const labels={FIELD_STORAGE_LIMIT_BYTES:'전체 음성·위치·상태',MEDIA_SOURCE_LIMIT_BYTES:'영상 출처별',EVENT_STORAGE_LIMIT_BYTES:'행사 전체',TOTAL_STORAGE_LIMIT_BYTES:'서버 전체',MEDIA_SOURCE_PACKETS:'영상 출처별 조각 수',MEDIA_TOTAL_PACKETS:'서버 영상 조각 수',PHONE_PROFILE:'폰 보존 한도',SERVER_DISK_HEADROOM:'서버 실제 여유 공간',SERVER_DISK_UNAVAILABLE:'서버 여유 공간 확인 불가'}
function amount(value,key){return value==null?'확인 필요':key.includes('PACKETS')?value.toLocaleString()+'개':(value/1048576).toFixed(0)+' MiB'}
async function load(save=false){
 if(!props.active||!props.online||!props.event||busy.value)return
 const g=++generation,id=props.event;busy.value=true;error.value='';data.value=null
 try{
  const r=await accountFetch(`/api/field/events/${id}/storage-plan/`,{method:save?'POST':'GET',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)},...(save?{body:JSON.stringify({request_id:crypto.randomUUID(),hours:hours.value,teachers:teachers.value})}:{})})
  if(g!==generation)return
  if(!r.ok)throw Error(r.status===409?'준비 단계가 바뀌었습니다. 다시 확인해 주세요.':'저장 계획 확인 실패 '+r.status)
  const d=await r.json();if(g!==generation)return
  data.value=d;hours.value=d.hours;teachers.value=d.teachers
 }catch(e){if(g===generation)error.value=e.message}finally{if(g===generation)busy.value=false}
}
watch(()=>[props.owner,props.event,props.active,props.online],()=>{generation++;busy.value=false;data.value=null;error.value='';hours.value=1;teachers.value=1;load()},{immediate:true})
onUnmounted(()=>{generation++})
</script>
<template><section class="inputs-panel" aria-label="저장 계획 후보"><h2>행사 저장 계획 · 시험 후보</h2>
<p>예상 사용량과 현재 한도를 비교합니다. 선택해도 서버나 폰 한도가 자동으로 커지지 않습니다.</p>
<p v-if="busy" role="status">서버 한도와 기존 사용량 확인 중…</p><p v-if="error" role="alert">{{error}}</p><p v-if="!online">연결 후 최신 한도를 다시 확인하세요.</p>
<fieldset :disabled="busy||!online||!data?.preparation_open"><legend>행사 준비</legend>
<label>예상 길이<select v-model.number="hours"><option :value="1">1시간 행사</option><option :value="4">현장체험 4시간</option></select></label>
<label>동시 수집 교사 수<input type="number" min="1" max="10" v-model.number="teachers"></label><button @click="load(true)">계획 기록·다시 계산</button></fieldset>
<button :disabled="busy||!online" @click="load()">최신 한도 확인</button>
<div v-if="data"><p>검사 시각 {{data.checked_at}} · 현재 폰 한도 {{data.selected_phone_mib}} MiB</p>
<p v-if="data.warnings.length" role="alert">시작 전 용량 확인 필요: 현재 설정으로 계획한 시간만큼 보존하지 못할 수 있습니다.</p>
<ul><li v-for="w in data.warnings" :key="w.code">{{labels[w.code]}}: 필요 {{amount(w.required,w.code)}} / 설정 {{amount(w.configured,w.code)}}</li></ul>
<p v-if="!data.warnings.length">현재 추정에서 한도 부족은 발견되지 않았습니다. 시작 시 재검사하며 수집 시간 보장은 아닙니다.</p>
<p>폰 권장 프로필 {{data.recommended_phone_mib?data.recommended_phone_mib+' MiB':'현재 프로필 범위로 부족'}} · 현재 프로필 시작 최소 여유 {{amount(data.phone_start_free_required_bytes,'bytes')}}</p>
<ul><li v-for="line in data.limitations" :key="line">{{line}}</li></ul></div></section></template>
