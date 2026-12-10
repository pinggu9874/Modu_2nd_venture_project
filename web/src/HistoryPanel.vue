<script setup>
import {accountFetch as fetch} from './accountBoundary.js'
import {ref,watch,onUnmounted} from 'vue'
const props=defineProps({eventId:String,owner:Number,csrf:String,active:Boolean})
const opened=ref(false),rounds=ref([]),next=ref(null),detail=ref(null),audit=ref([]),auditNext=ref(null),q=ref(''),error=ref(''),busy=ref(false)
let generation=0,controller
const labels={expected:'참가 예정',late:'지각',absent:'결석',departed:'조기 귀가',removed:'이번 회차 제외'}
async function get(path){const r=await fetch(`/api/gather/events/${props.eventId}/history/${path}`,{credentials:'same-origin',cache:'no-store',signal:controller.signal,headers:{'X-Workflow-Actor':String(props.owner)}});if(!r.ok)throw Error('denied');return r.json()}
async function load(kind='rounds',id=null,more=false){
 if(!props.active||busy.value)return
 const g=++generation;controller?.abort();controller=new AbortController();const c=controller,t=setTimeout(()=>c.abort(),6000);busy.value=true;error.value=''
 try{if(kind==='rounds'){const d=await get(more?`?before=${next.value}`:'');if(g!==generation)return;rounds.value=more?[...rounds.value,...d.results]:d.results;next.value=d.next_cursor}
 else if(kind==='detail'){const d=await get(`${id}/`);if(g!==generation)return;detail.value=d;audit.value=[];auditNext.value=null}
 else{const p=new URLSearchParams({q:q.value,...(detail.value?{round_id:detail.value.id}:{}),...(more?{before:auditNext.value}:{})});const d=await get('audit/?'+p);if(g!==generation)return;audit.value=more?[...audit.value,...d.results]:d.results;auditNext.value=d.next_cursor}}
 catch{if(g===generation){detail.value=null;audit.value=[];rounds.value=[];next.value=null;auditNext.value=null;error.value='이력을 조회하지 못했습니다. 연결과 행사 권한을 확인하세요.'}}
 finally{clearTimeout(t);if(g===generation)busy.value=false}
}
function reset(){generation++;controller?.abort();busy.value=false;opened.value=false;rounds.value=[];detail.value=null;audit.value=[];error.value='';next.value=null;auditNext.value=null;q.value=''}
watch(()=>`${props.eventId}/${props.active}`,reset)
onUnmounted(reset)
</script>
<template><section class="history" data-testid="history-panel"><h2>집합·정정 기록 조회</h2><p>지난 집합의 당시 명단과 이후 정정 내용을 확인하세요.</p><button class="secondary" :disabled="busy||!active" @click="opened=!opened;opened&&load()">{{opened?'이력 접기':'과거 집합 보기'}}</button>
 <template v-if="opened"><p>조회 전용입니다. 완료 당시 기록과 이후 정정은 구분해서 확인하세요.</p><p role="alert" v-if="error">{{error}}</p>
 <ul><li v-for="r in rounds" :key="r.id"><button class="text-button" :disabled="busy||!active" @click="load('detail',r.id)">{{r.number}}회 · {{r.place}} · {{r.status}} {{r.review_required?'· 정정 있음':''}}</button></li></ul><button v-if="next" @click="load('rounds',null,true)" :disabled="busy">이전 회차 더 보기</button>
 <article v-if="detail"><h3>{{detail.number}}회 · {{detail.place}} (조회 전용)</h3><p>{{detail.instruction}}</p><h4>{{detail.status==='completed'?'완료 당시 보존 명단':'회차 저장 명단'}}</h4><p v-if="detail.completion_snapshot?.origin">이전 버전에서 이전된 기록이며 완료 순간 원본은 아닙니다.</p><ul><li v-for="t in (detail.status==='completed'?detail.completion_snapshot?.targets:detail.targets)||[]" :key="t.id">{{t.display_name}} · {{labels[t.disposition]}} · {{t.confirmed_at?'직접 확인됨':'현장 확인 없음'}}</li></ul><h4>이후 정정·되돌림</h4><p v-if="!detail.corrections.results.length">정정 없음</p><ol><li v-for="c in detail.corrections.results" :key="c.id">{{c.display_name}} · {{labels[c.before_disposition]||'회차에 없음'}} → {{labels[c.after_disposition]}} · {{c.reason}} · {{c.actor}} · {{new Date(c.created_at).toLocaleString('ko-KR')}}</li></ol><p v-if="detail.corrections.truncated">최근 100개를 표시합니다. 아래 작업 이력에서 이전 기록을 조회하세요.</p><button class="text-button" @click="detail=null;audit=[];auditNext=null">행사 전체 작업 이력으로 전환</button></article>
 <label>작업 이력 검색 (교사 계정·사유·안내)<input v-model="q" maxlength="80"></label><button class="secondary" @click="load('audit')" :disabled="busy||!active">작업 이력 조회</button><ol><li v-for="a in audit" :key="a.id">{{a.command.action}} · {{a.actor}} · {{new Date(a.recorded_at).toLocaleString('ko-KR')}}<p>{{a.command.reason||a.command.instruction||''}}</p><small>요청 {{a.result.request_id}}</small></li></ol><button v-if="auditNext" @click="load('audit',null,true)" :disabled="busy||!active">이전 작업 더 보기</button>
 </template></section></template>
<style scoped>.history{background:white;border:1px solid #baccc4;border-radius:16px;padding:24px;margin:24px 0;overflow-wrap:anywhere}.history li{margin:12px 0}.history input{display:block;max-width:100%;padding:10px;margin:8px 0}.history article{border-left:4px solid #47796a;padding:16px;background:#f3f8f5}</style>
