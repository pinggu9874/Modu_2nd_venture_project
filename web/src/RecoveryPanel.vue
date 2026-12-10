<script setup>
import {ref,onMounted,onUnmounted,watch} from 'vue'
import {list,check,acknowledge,settled,durableFetch,preservationMessage} from './workflowOutbox.js'
const props=defineProps({owner:Number,csrf:String,online:Boolean,active:Boolean})
const emit=defineEmits(['blocked'])
const rows=ref([]),message=ref(''),busy=ref(false),states=ref({}),storageError=ref(false)
let generation=0,controller
async function reload(){const g=generation;try{const r=await list(props.owner);if(g!==generation)return;rows.value=r;storageError.value=false;emit('blocked',!!r.length)}catch{if(g!==generation)return;storageError.value=true;message.value='브라우저 보관함을 사용할 수 없어 새 요청을 보낼 수 없습니다. 저장 공간과 브라우저 설정을 확인하세요.';emit('blocked',true)}}
async function inspect(r,retry=false){
 if(busy.value||!props.active||!props.online||r.corrupt)return
 const g=generation;controller=new AbortController();const c=controller,timer=setTimeout(()=>c.abort(),6500);busy.value=true
 try{const d=await check(r,props.csrf,controller.signal);if(g!==generation)return;states.value[r.key]=d
  if(d.state==='committed'){await acknowledge(r,d);if(g!==generation)return;settled(r);message.value='본인·행사·요청 번호·본문이 일치하는 서버 기록을 확인했습니다. 최신 화면을 다시 불러옵니다.'}
  else if(retry&&!d.expired){const response=await durableFetch(props.owner,r.url,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json','X-CSRFToken':props.csrf},body:r.body,signal:controller.signal});if(g!==generation)return;if(response.ok){message.value='같은 요청 번호와 본문으로 서버 기록을 확인했습니다.';settled(r)}else{states.value[r.key]=null;message.value=preservationMessage(response.status)}}
  else message.value=d.expired?'24시간이 지났거나 시계가 바뀐 요청입니다. 자동 재전송하지 않습니다. 현장을 다시 확인하세요.':'아직 서버 기록이 없습니다. 전송 중인 요청이 뒤늦게 도착할 수 있으므로 같은 요청으로만 재확인하세요.'
 }catch(e){if(g===generation){states.value[r.key]=null;message.value=preservationMessage(e.status)}}
 finally{clearTimeout(timer);if(g===generation){busy.value=false;await reload()}}
}
function reset(){generation++;controller?.abort();busy.value=false;rows.value=[];states.value={};message.value='';emit('blocked',true);reload()}
watch(()=>`${props.owner}/${props.active}`,reset)
onMounted(()=>{reload();window.addEventListener('workflow-change',reload)})
onUnmounted(()=>{generation++;controller?.abort();window.removeEventListener('workflow-change',reload)})
</script>
<template>
 <section v-if="rows.length||message||storageError" class="recovery" aria-label="전송 복구" data-testid="recovery-panel">
  <h2>전송 확인 보관함</h2><p role="status">{{message||'미확인 요청이 있습니다. 새 작업 전에 서버 기록을 확인하세요. 새로고침과 탭 종료 후에도 같은 브라우저·계정에서 이어집니다.'}}</p>
  <article v-for="r in rows" :key="r.key"><p>{{r.corrupt?'읽을 수 없는 보관 기록':JSON.parse(r.body).action||'참가 QR 발급'}} · {{r.key.split(':').slice(1).join(':')}}</p><p v-if="!r.corrupt">행사 {{r.event}} · {{new Date(r.createdAt).toLocaleString('ko-KR')}}</p>
   <button class="secondary" @click="inspect(r)" :disabled="busy||!online||!active||r.corrupt">서버 기록 확인</button>
   <button class="secondary" v-if="states[r.key]?.state==='not_recorded'&&!states[r.key]?.expired" @click="inspect(r,true)" :disabled="busy||!online||!active">같은 요청 다시 보내기</button>
  </article><p class="muted">정확한 서버 수신 확인 전에는 미확인 요청을 삭제하지 않으며 새 작업을 차단합니다. 권한이 복구되지 않거나 오류가 계속되면 해당 계정으로 다시 로그인하고 교사에게 서버 이력 확인을 요청하세요. 다른 PC로 이동하거나 브라우저 데이터를 삭제하면 보관함은 이어지지 않습니다. 참가 신청 QR 원문은 보관하지 않으므로 학생 신청 결과는 ‘내 참가 기록’에서 확인하세요.</p>
 </section>
</template>
<style scoped>.recovery{border:2px solid #c69033;background:#fff9eb;border-radius:14px;padding:20px;margin-bottom:20px;overflow-wrap:anywhere}.recovery button{margin:6px}.recovery article{border-top:1px solid #e2cfa8;padding:12px 0}</style>
