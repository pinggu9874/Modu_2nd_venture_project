<script setup>
import {ref,watch,onUnmounted} from 'vue'
import {accountFetch} from './accountBoundary.js'
const props=defineProps({owner:Number,event:String,csrf:String,online:Boolean,active:Boolean})
const query=ref(''),busy=ref(false),result=ref(null),error=ref('');let generation=0,controller
function clear(){generation++;controller?.abort();busy.value=false;result.value=null;error.value=''}
watch(()=>[props.owner,props.event,props.active,props.online],()=>{clear();query.value=''})
onUnmounted(clear)
async function ask(){
 if(busy.value||!props.active||!props.online||!query.value.trim()||!props.owner||!props.event)return
 const g=++generation,event=props.event;controller?.abort();controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),6000)
 busy.value=true;result.value=null;error.value=''
 try{const response=await accountFetch('/api/field/events/'+event+'/query/',{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf,'X-Workflow-Actor':String(props.owner)},body:JSON.stringify({query:query.value.trim()}),signal:c.signal})
  if(!response.ok)throw Error('조회 실패 '+response.status)
  const d=await response.json();if(g!==generation)return
  if(d.event_id!==event||d.mutated!==false||!['answer','ambiguous','unsupported'].includes(d.status)||typeof d.answer!=='string'||!Array.isArray(d.evidence)||!d.evidence.every(x=>typeof x==='string'))throw Error('응답 확인 실패')
  result.value=d
 }catch(e){if(g===generation)error.value=e.name==='AbortError'?'조회 시간이 초과됐습니다. 다시 확인해 주세요.':e.message}
 finally{clearTimeout(t);if(g===generation)busy.value=false}
}
</script>
<template><section v-if="active" class="helper79"><h3>교사 질의 도우미 · 조회 전용</h3><p>미응답 학생, 미확인 사건, ‘학생 이름 마지막 위치’를 확인합니다. AI 추론이나 조치는 실행하지 않습니다.</p>
<form @submit.prevent="ask"><label>질문 <input v-model="query" maxlength="200" data-testid="helper-query79" placeholder="아직 응답하지 않은 학생 누구야?" :disabled="busy||!online"></label><button :disabled="busy||!online||!query.trim()">{{busy?'확인 중…':'근거 확인'}}</button></form>
<p v-if="!online">연결 후 최신 기록을 다시 확인하세요.</p><p v-if="error" role="alert">{{error}}</p>
<div v-if="result" aria-live="polite" data-testid="helper-answer79"><strong>{{result.answer}}</strong><p>조회 기준 {{result.generated_at}}</p><ul><li v-for="(item,i) in result.evidence" :key="i">{{item}}</li></ul><p>{{result.limitations}}</p></div></section></template>
<style scoped>.helper79{border:1px solid #cad8e3;border-radius:12px;padding:16px;margin:16px 0}.helper79 form{display:flex;gap:12px;flex-wrap:wrap}.helper79 label{flex:1;min-width:240px}.helper79 input{width:100%}.helper79 li{overflow-wrap:anywhere}</style>
