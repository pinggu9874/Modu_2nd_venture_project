<script setup>
import {ref,onMounted,onUnmounted,watch} from 'vue'
import {list,check,acknowledge,retry,preservationMessage} from './credentialOutbox.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const rows=ref([]),states=ref({}),message=ref(''),busy=ref(false),storageError=ref(false)
const kinds={create:'입력 출처 등록',issue:'인증 발급',rotate:'인증 교체',revoke:'인증 해지'}
let generation=0,controller,alive=true
function command(row){try{return JSON.parse(row.record.body)}catch{return {}}}
async function reload(){const g=generation;try{const next=await list(props.owner);if(!alive||g!==generation)return;rows.value=next;storageError.value=false}catch{if(!alive||g!==generation)return;storageError.value=true;message.value='기기 명령 보관함을 읽지 못했습니다. 기존 브라우저 자료를 지우지 말고 저장 공간을 확인하세요.'}}
function explanation(d){
 if(d.state==='legacy_unverifiable')return '과거 서버 기록에는 원래 명령을 정확히 대조할 수 있는 수신 증거가 없습니다. 원문을 보존하며 자동 반영·재전송하지 않습니다.'
 if(d.expired)return '24시간이 지났거나 기기 시각 확인이 필요한 명령입니다. 원문을 보존하며 다시 보내지 않습니다.'
 if(!d.retry_allowed)return '서버 수신 기록을 찾지 못했으며 행사 종료·출처·인증 상태 등 현재 조건에서 재전송할 수 없습니다. 원래 명령을 보존하고 담당 교사와 이력을 확인하세요.'
 return '조회 시점에 서버 수신 기록을 찾지 못했습니다. 원문을 보존합니다. 현재 상황을 확인한 뒤 같은 명령을 명시적으로 다시 보낼 수 있습니다.'
}
async function inspect(row,resend=false){
 if(busy.value||!props.active||!props.online||row.corrupt||row.record.actor!==props.owner)return
 const r=row.record,g=generation;controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),7000);busy.value=true
 try{
  if(resend){const result=await retry(r,props.csrf,c.signal);if(g!==generation||!alive||c.signal.aborted)return;states.value[r.key]=null;message.value=result.confirmed?'원래 명령과 일치하는 서버 수신을 확인했습니다. 인증 발급·교체의 비밀값은 복구하거나 다시 표시하지 않습니다. 인증 목록을 확인하고 필요하면 교체하세요.':preservationMessage(result.status)}
  else{const d=await check(r,props.csrf,c.signal);if(g!==generation||!alive||c.signal.aborted)return;states.value[r.key]=d;if(d.state==='committed'){await acknowledge(r,d,c.signal);if(g!==generation||!alive||c.signal.aborted)return;states.value[r.key]=null;message.value='원래 명령과 일치하는 서버 수신을 확인했습니다. 비밀값은 복구하거나 다시 표시하지 않습니다. 인증 목록을 확인하고 필요하면 교체하세요.'}else message.value=explanation(d)}
 }catch(e){if(g===generation&&alive){states.value[r.key]=null;message.value=preservationMessage(e.status)}}
 finally{clearTimeout(t);if(g===generation&&alive){busy.value=false;await reload()}}
}
function reset(){generation++;controller?.abort();busy.value=false;states.value={};message.value='';rows.value=[];reload()}
watch(()=>props.owner,reset,{flush:'sync'})
watch(()=>[props.active,props.online],()=>{generation++;controller?.abort();busy.value=false;states.value={};reload()},{flush:'sync'})
onMounted(()=>{reload();window.addEventListener('credential-change',reload)})
onUnmounted(()=>{alive=false;generation++;controller?.abort();window.removeEventListener('credential-change',reload)})
</script>
<template>
 <section v-if="rows.length||message||storageError" class="device-recovery" data-testid="device-recovery" aria-label="기기 명령 수신 대조">
  <h2>기기 명령 보관함</h2>
  <p role="status">{{message||'서버 수신을 정확히 확인하지 못한 원래 기기 명령입니다. 새로고침·행사 종료·계정 변경 후에도 이 브라우저에 보존합니다.'}}</p>
  <article v-for="row in rows" :key="row.record.key" :data-device-request="row.record.key">
   <h3>{{row.corrupt?'읽을 수 없는 보관 기록':kinds[row.record.kind]+' · 수신 미확인'}}</h3>
   <template v-if="!row.corrupt">
    <p>저장 · {{new Date(row.record.createdAt).toLocaleString('ko-KR')}}</p>
    <details><summary>원래 명령과 요청 정보</summary><p>{{command(row).device_label||command(row).label||command(row).reason}}</p><p v-if="command(row).ttl_minutes">유효 시간 {{command(row).ttl_minutes}}분</p><p>행사 {{row.record.event}} · 출처 {{row.record.source||'신규 등록'}} · 요청 {{command(row).request_id}}</p><p v-if="row.record.target">대상 인증 {{row.record.target}}</p></details>
    <p v-if="states[row.record.key]">{{explanation(states[row.record.key])}}</p>
   </template>
   <button class="secondary" @click="inspect(row)" :disabled="busy||!online||!active||row.corrupt">기기 명령 서버 수신 확인</button>
   <button v-if="states[row.record.key]?.state==='not_recorded'&&states[row.record.key]?.retry_allowed&&!states[row.record.key]?.expired" class="secondary" @click="inspect(row,true)" :disabled="busy||!online||!active">같은 기기 명령 다시 보내기</button>
  </article>
  <p class="muted">비밀값은 보관하지 않습니다. 미확인 명령은 자동 삭제하지 않으며 해당 행사의 새 기기 변경은 대조 전까지 제한됩니다. 다른 행사·계정으로 이동해도 원래 명령은 유지됩니다. 브라우저 데이터나 프로필을 삭제하면 이 보관함은 복구할 수 없습니다.</p>
 </section>
</template>
<style scoped>
.device-recovery{background:#fff7e8;border:2px solid #c99432;padding:20px;border-radius:16px;margin:20px 0;overflow-wrap:anywhere}.device-recovery article{border-top:1px solid #dfc797;padding:12px 0}.device-recovery button{margin:4px 10px 4px 0}.device-recovery h3{font-size:16px}
</style>
