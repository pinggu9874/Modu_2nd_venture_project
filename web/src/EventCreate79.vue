<script setup>
import {ref,watch,onUnmounted} from 'vue'
import {boundedAccount79} from './boundedAccount79.js'
import {list79,stage79,send79} from './eventCreate79.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['created'])
const name=ref(''),profile=ref('default'),canCreate=ref(false),busy=ref(false),error=ref(''),pending=ref([]),success=ref(null)
let epoch=0,controller
async function refresh(){const g=epoch;const rows=await list79(props.owner);if(g===epoch)pending.value=rows.filter(r=>!r.confirmed)}
async function create(existing=null){
 if(!props.active||!props.online||busy.value||!canCreate.value)return
 const g=epoch,actor=props.owner;busy.value=true;error.value='';success.value=null;controller?.abort();controller=new AbortController();const signal=controller.signal
 try{
  const r=existing||await stage79(actor,{request_id:crypto.randomUUID(),name:name.value,profile:profile.value},signal)
  const result=await send79(r,props.csrf,{recover:!!existing,signal});if(g!==epoch)return
  success.value=result;name.value='';profile.value='default';emit('created',result.event)
 }catch(e){if(g===epoch)error.value='생성 결과를 확인하지 못했습니다. 원 요청은 보존됩니다. '+e.message}
 finally{if(g===epoch){busy.value=false;await refresh().catch(e=>error.value=e.message)}}
}
watch(()=>[props.owner,props.online,props.active],async()=>{
 const g=++epoch;controller?.abort();controller=new AbortController();busy.value=false;canCreate.value=false;pending.value=[];name.value='';profile.value='default';success.value=null;error.value=''
 if(!props.active||!props.owner)return
 try{await refresh();if(!props.online)return;const {response:r,data:d}=await boundedAccount79('/api/input/event-create/',{headers:{'X-Workflow-Actor':String(props.owner)},signal:controller.signal});if(g===epoch&&r.ok)canCreate.value=d.can_create===true}catch(e){if(g===epoch)error.value=e.message}
},{immediate:true})
onUnmounted(()=>{epoch++;controller?.abort()})
</script>
<template><section v-if="active" class="inputs-panel" aria-label="새 행사 준비">
<h2>새 행사 준비</h2><p v-if="!canCreate">새 행사 생성은 행사 개설 권한이 있는 운영자 계정에서 가능합니다.</p>
<p v-if="error" role="alert">{{error}}</p>
<form v-if="canCreate" @submit.prevent="create()"><fieldset :disabled="busy||!online||pending.length>0">
<label>행사 이름<input v-model="name" required maxlength="100" data-testid="create-event-name79"></label>
<label>저장 프로필 선택<select v-model="profile" data-testid="create-event-profile79">
<option value="default">기존 기본값 · 폰 256MiB</option><option value="1h-1t">1시간 · 교사 1명 · 폰별 1.5GiB</option><option value="1h-3t">1시간 · 교사 3명 · 폰별 1.5GiB</option><option value="4h-1t">4시간 · 교사 1명 · 폰별 3GiB</option><option value="4h-3t">4시간 · 교사 3명 · 폰별 3GiB</option></select></label>
<p>선택한 폰 한도 + 1GiB의 여유 공간이 시작 전에 필요합니다. 서버 한도는 자동 증가하지 않으므로 생성 후 용량 대조 경고를 확인하세요. 수집 시간 보장은 아닙니다.</p>
<button type="submit">새 행사 만들기</button></fieldset></form>
<div v-for="r in pending" :key="r.key"><p>미확인 행사 생성 요청을 보존하고 있습니다.</p><button :disabled="busy||!online||!canCreate" @click="create(r)">원 요청 대조·같은 요청 재시도</button></div>
<p v-if="success" role="status">생성 확인: {{success.event.name}} · 폰 {{success.phone_mib}}MiB. 행사 목록을 새로고침해 선택하세요.</p>
</section></template>
