<script setup>
import {ref,onMounted,onUnmounted,watch} from 'vue'
import {list,check,acknowledge,durableFetch,settled,preservationMessage} from './operationsOutbox.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['rows','settled'])
const rows=ref([]),states=ref({}),message=ref(''),busy=ref(false),storageError=ref(false)
const labels={open_sos:'학생 SOS',open_call:'교사 호출',display_reported:'화면 표시 기록',respond:'학생 응답',acknowledge:'교사 인지',record_action:'교사 조치',confirm_physical:'직접 확인',resolve:'사건 해결',link_source:'학생·출처 연결',retire_source_link:'출처 연결 해제'}
let generation=0,controller
function command(row){try{return JSON.parse(row.record.body)}catch{return {}}}
async function reload(){const g=generation;try{const next=await list(props.owner);if(g!==generation)return;rows.value=next;storageError.value=false;emit('rows',next)}catch{if(g!==generation)return;storageError.value=true;message.value='브라우저 보관함을 읽지 못했습니다. 기존 기록을 지우지 말고 브라우저 저장 공간을 확인하세요.';emit('rows',null)}}
async function inspect(row,retry=false){
 if(busy.value||!props.active||!props.online||row.corrupt)return
 const r=row.record,g=generation;controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),7000);busy.value=true
 try{
  const d=await check(r,props.csrf,c.signal);if(g!==generation)return;states.value[r.key]=d
  if(d.state==='committed'){await acknowledge(r,d);if(g!==generation)return;settled(r);emit('settled');message.value='원래 요청과 일치하는 서버 수신을 확인했습니다. 최신 사건 상태를 불러옵니다.'}
  else if(d.ordering?.reason==='past_revision'){message.value='과거 상태의 수신 미확인 기록으로 보존합니다. 이 요청을 다시 보내지 않습니다. 최신 사건 상태를 확인한 뒤 필요한 새 조치를 선택할 수 있습니다.';emit('settled')}
  else if(retry&&!d.expired){const response=await durableFetch(props.owner,r.url,{method:'POST',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf},body:r.body,signal:c.signal});if(g!==generation)return;if(response.ok){message.value='동일한 요청의 서버 수신을 확인했습니다.';emit('settled')}else{states.value[r.key]=null;message.value=preservationMessage(response.status)}}
  else message.value=d.expired?'오래되었거나 시각을 확인해야 하는 요청입니다. 원문은 보존하며 다시 보내지 않습니다. 담당 교사와 현재 상황을 확인하세요.':'조회 시점에는 서버 수신 기록을 찾지 못했습니다. 뒤늦게 도착할 수 있으므로 요청을 삭제하거나 내용을 바꾸지 않습니다.'
 }catch(e){if(g===generation){states.value[r.key]=null;message.value=preservationMessage(e.status)}}
 finally{clearTimeout(t);if(g===generation){busy.value=false;await reload()}}
}
function reset(){generation++;controller?.abort();busy.value=false;states.value={};message.value='';rows.value=[];emit('rows',null);reload()}
watch(()=>props.owner,reset)
watch(()=>props.active,()=>{generation++;controller?.abort();busy.value=false;reload()})
onMounted(()=>{reload();window.addEventListener('operations-change',reload)})
onUnmounted(()=>{generation++;controller?.abort();window.removeEventListener('operations-change',reload)})
</script>
<template>
 <section v-if="rows.length||message||storageError" class="operations-recovery" data-testid="operations-recovery" aria-label="SOS와 교사 조치 수신 확인">
  <h2>SOS·교사 조치 수신 확인</h2>
  <p role="status">{{message||'이 브라우저에 보관된 요청입니다. 서버 접수와 교사 인지·해결은 각각 확인해야 합니다.'}}</p>
  <article v-for="row in rows" :key="row.record.key" :data-request="row.record.key">
   <h3>{{row.corrupt?'읽을 수 없는 보관 기록':labels[command(row).action]||'보관 요청'}}</h3>
   <template v-if="!row.corrupt"><p>{{row.past?'과거 상태의 수신 미확인 기록':'서버 수신 미확인'}} · {{new Date(row.record.createdAt).toLocaleString('ko-KR')}}</p><p class="muted">행사 {{row.record.event}} · 요청 {{command(row).request_id}}</p><p v-if="row.past">원문을 계속 보존합니다. 미접수가 확정된 것은 아니며 이 과거 요청은 다시 보내지 않습니다.</p></template>
   <button class="secondary" @click="inspect(row)" :disabled="busy||!online||!active||row.corrupt">서버 수신 확인</button>
   <button v-if="!row.past&&states[row.record.key]?.state==='not_recorded'&&!states[row.record.key]?.expired" class="secondary" @click="inspect(row,true)" :disabled="busy||!online||!active">같은 요청 다시 보내기</button>
  </article>
  <p class="muted">확인되지 않은 원문은 자동 삭제하지 않습니다. 같은 사건의 순서를 확인하는 동안에도 별도 SOS를 보낼 수 있습니다. 브라우저 데이터를 지우거나 다른 기기로 이동하면 이 보관함은 이어지지 않습니다.</p>
 </section>
</template>
<style scoped>
.operations-recovery{background:#fff7e8;border:2px solid #c99432;padding:20px;border-radius:16px;margin:20px 0;overflow-wrap:anywhere}.operations-recovery article{border-top:1px solid #dfc797;padding:12px 0}.operations-recovery button{margin:4px 10px 4px 0}.operations-recovery h3{font-size:16px}
</style>
