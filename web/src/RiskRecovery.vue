<script setup>
import {ref,onMounted,onUnmounted,watch} from 'vue'
import {list,check,acknowledge,retry,preservationMessage} from './riskOutbox.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const rows=ref([]),states=ref({}),message=ref(''),busy=ref(false),storageError=ref(false)
let generation=0,controller,alive=true
function command(row){try{return JSON.parse(row.record.body)}catch{return {}}}
async function reload(){const g=generation;try{const next=await list(props.owner);if(!alive||g!==generation)return;rows.value=next;storageError.value=false}catch{if(!alive||g!==generation)return;storageError.value=true;message.value='교사 메모 보관함을 읽지 못했습니다. 기존 브라우저 자료를 지우지 말고 저장 공간을 확인하세요.'}}
function explanation(d){
 if(d.state==='legacy_unverifiable')return '과거 서버 기록에는 원문을 대조할 수 있는 수신 증명이 없습니다. 원래 메모를 보존하며 자동 반영·재전송하지 않습니다. 담당 교사와 이력을 확인하세요.'
 if(d.ordering==='past_revision')return '더 최근 교사 기록이 있습니다. 이 원래 메모는 수신 미확인 상태로 보존하며 다시 보내지 않습니다. 담당 교사와 이력을 확인하세요.'
 if(d.ordering==='revision_ahead')return '서버 이력과 요청의 순서가 맞지 않습니다. 원래 메모를 보존하며 다시 보내지 않습니다.'
 if(d.expired)return '24시간이 지났거나 기기 시각을 확인해야 하는 메모입니다. 원문을 보존하며 다시 보내지 않습니다.'
 return '조회 시점에는 서버 수신 기록을 찾지 못했습니다. 원래 요청을 유지합니다. 현재 상황을 확인한 뒤 같은 요청을 다시 보낼 수 있습니다.'
}
async function inspect(row,resend=false){
 if(busy.value||!props.active||!props.online||row.corrupt||row.record.actor!==props.owner)return
 const r=row.record,g=generation;controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),7000);busy.value=true
 try{
  if(resend){const result=await retry(r,props.csrf,c.signal);if(g!==generation||!alive)return;states.value[r.key]=null;message.value=result.confirmed?'원래 메모와 일치하는 서버 수신을 확인했습니다.':preservationMessage(result.status)}
  else{const d=await check(r,props.csrf,c.signal);if(g!==generation||!alive||c.signal.aborted)return;states.value[r.key]=d;if(d.state==='committed'){await acknowledge(r,d,c.signal);if(g!==generation||!alive)return;message.value='원래 메모와 일치하는 서버 수신을 확인했습니다.'}else message.value=explanation(d)}
 }catch(e){if(g===generation&&alive){states.value[r.key]=null;message.value=preservationMessage(e.status)}}
 finally{clearTimeout(t);if(g===generation&&alive){busy.value=false;await reload()}}
}
function reset(){generation++;controller?.abort();busy.value=false;states.value={};message.value='';rows.value=[];reload()}
watch(()=>props.owner,reset)
watch(()=>props.active,()=>{generation++;controller?.abort();busy.value=false;states.value={};reload()})
onMounted(()=>{reload();window.addEventListener('risk-change',reload)})
onUnmounted(()=>{alive=false;generation++;controller?.abort();window.removeEventListener('risk-change',reload)})
</script>
<template>
 <section v-if="rows.length||message||storageError" class="risk-recovery" data-testid="risk-recovery" aria-label="교사 메모 수신 대조">
  <h2>교사 메모 보관함</h2>
  <p role="status">{{message||'서버 수신을 정확히 확인하지 못한 원래 메모입니다. 행사 종료·권한 변경 후에도 이 브라우저에 보존합니다.'}}</p>
  <article v-for="row in rows" :key="row.record.key" :data-risk-request="row.record.key">
   <h3>{{row.corrupt?'읽을 수 없는 보관 기록':'수신 미확인 교사 메모'}}</h3>
   <template v-if="!row.corrupt">
    <p>작성 · {{new Date(row.record.createdAt).toLocaleString('ko-KR')}}</p>
    <details><summary>원래 메모와 요청 정보</summary><p class="saved-note">{{command(row).note}}</p><p>기록 종류 {{command(row).state}} · 기준 이력 {{command(row).expected_revision}}</p><p>행사 {{row.record.event}} · 후보 {{row.record.result}} · 요청 {{command(row).request_id}}</p></details>
    <p v-if="states[row.record.key]">{{explanation(states[row.record.key])}}</p>
   </template>
   <button class="secondary" @click="inspect(row)" :disabled="busy||!online||!active||row.corrupt">메모 서버 수신 확인</button>
   <button v-if="states[row.record.key]?.state==='not_recorded'&&states[row.record.key]?.ordering==='same_revision_unknown'&&!states[row.record.key]?.expired" class="secondary" @click="inspect(row,true)" :disabled="busy||!online||!active">같은 메모 요청 다시 보내기</button>
  </article>
  <p class="muted">미확인 메모는 자동 삭제하지 않습니다. 해당 후보의 새 메모는 수신 대조 전까지 제한됩니다. 다른 후보의 업무는 계속할 수 있습니다. 브라우저 데이터를 지우거나 다른 기기로 이동하면 이 보관함은 이어지지 않습니다.</p>
 </section>
</template>
<style scoped>
.risk-recovery{background:#fff7e8;border:2px solid #c99432;padding:20px;border-radius:16px;margin:20px 0;overflow-wrap:anywhere}.risk-recovery article{border-top:1px solid #dfc797;padding:12px 0}.risk-recovery button{margin:4px 10px 4px 0}.risk-recovery h3{font-size:16px}.saved-note{white-space:pre-wrap;background:white;padding:12px}
</style>
