<script setup>
import {computed,onMounted,onUnmounted,ref,watch} from 'vue'
import {accountFetch} from './accountBoundary.js'
import {readSosFeed,mergeRevisions} from './sosFeed76.js'
const props=defineProps({owner:Number,scope:Object,active:Boolean,online:Boolean})
const emit=defineEmits(['open','invalid'])
const rows=ref([]),uncertain=ref(false)
const valid=computed(()=>props.scope?.owner===props.owner&&props.scope?.role==='teacher'&&typeof props.scope?.event_id==='string'&&/^\d{1,19}$/.test(props.scope?.cursor||''))
let generation=0,controller,timer,busy=false,cursor='0'
function reset(){generation++;controller?.abort();busy=false;rows.value=[];uncertain.value=false;cursor=valid.value?props.scope.cursor:'0'}
async function poll(){
 if(!props.active||!props.online||!valid.value||busy||document.hidden)return
 const g=generation,actor=props.owner,id=props.scope.event_id,c=new AbortController(),timeout=setTimeout(()=>c.abort(),6500)
 controller=c;busy=true
 try{
  await readSosFeed(async after=>{
   const r=await accountFetch(`/api/operations/events/${id}/sos-feed/?after=${after}`,{credentials:'same-origin',cache:'no-store',headers:{'X-Workflow-Actor':String(actor)},signal:c.signal})
   if(!r.ok)throw Object.assign(Error('feed'),{status:r.status})
   const data=await r.json()
   if(data.role!=='teacher')throw Object.assign(Error('teacher_role_lost'),{status:403})
   return data
  },cursor,id,(incoming,next)=>{
   if(g!==generation||actor!==props.owner||id!==props.scope?.event_id||!props.active)return false
   rows.value=mergeRevisions(rows.value,incoming).filter(x=>x.state!=='resolved');cursor=next;uncertain.value=false
  })
 }catch(e){
  if(g!==generation)return
  if([401,403,404].includes(e.status)){reset();emit('invalid',{owner:actor,event_id:id})}
  else uncertain.value=true
 }finally{clearTimeout(timeout);if(g===generation)busy=false}
}
watch(()=>[props.owner,props.scope?.owner,props.scope?.event_id,props.scope?.cursor,props.active],()=>{reset();void poll()},{flush:'sync'})
watch(()=>props.online,v=>{if(v)void poll();else uncertain.value=true})
onMounted(()=>{reset();void poll();timer=setInterval(poll,1000)})
onUnmounted(()=>{reset();clearInterval(timer)})
</script>
<template>
 <section v-if="active&&valid&&(rows.length||uncertain)" class="global-sos-banner" role="alert" data-testid="global-sos-banner">
  <strong>{{scope.name||'선택한 행사'}}</strong>
  <button v-if="rows.length" class="primary" @click="emit('open')">새 SOS {{rows.length}}건 → 바로가기</button>
  <span v-if="uncertain">연결 재확인 필요 · 마지막 수신 알림입니다.</span>
  <small>마지막으로 선택한 담당 행사의 새 요청입니다. 인지·조치는 SOS 화면에서 확인하세요.</small>
 </section>
</template>
<style scoped>
.global-sos-banner{position:sticky;top:0;z-index:30;display:flex;align-items:center;flex-wrap:wrap;gap:12px;padding:16px;background:#fff1f2;border:2px solid #be123c;color:#881337}.global-sos-banner small{flex-basis:100%}.global-sos-banner button{min-height:48px}
</style>
