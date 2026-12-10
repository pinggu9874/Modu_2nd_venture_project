<script setup>
import {onMounted,onUnmounted,ref,watch} from 'vue'
import * as vault from './preservationVault.js'
import * as audit from './preservationAudit.js'
const props=defineProps({owner:Number,active:Boolean})
const state=ref(null),storage=ref(null),history=ref([]),busy=ref(false),message=ref(''),failure=ref(''),password=ref(''),file=ref(null),fileInput=ref(null)
const names={workflow:'참가·명단·집합',operations:'학생 SOS·교사 조치',risk:'위험 검토',credential:'기기 자격 명령'}
const errors={snapshot_changed:'보관 내용이 변경됐습니다. 새 파일을 내보내고 다시 검증해 주세요.',secret_detected:'비밀값으로 의심되는 내용이 있어 내보내기를 중단했습니다. 원문은 그대로 보존됩니다.',corrupt_owned_record:'본인 기록의 구조가 손상됐습니다. 자동으로 제외하지 않았습니다. 원본 브라우저를 보존하고 운영자에게 복구를 요청해 주세요.',decryption_failed:'암호가 다르거나 파일이 손상됐습니다. 검증되지 않았습니다.',archive_identity:'현재 계정의 지원되는 보관 파일이 아닙니다.',audit_full:'내보내기 감사 기록 한도에 도달했습니다. 자동 삭제하지 않습니다. 운영자 점검이 필요합니다.',audit_corrupt:'감사 기록이 손상됐습니다. 원본을 보존하고 운영자에게 문의해 주세요.',audit_binding:'이 브라우저에서 준비한 내보내기와 연결할 수 없습니다.',passphrase_length:'내보내기 암호는 12~256자로 입력해 주세요.'}
let generation=0,alive=true
function valid(g){return alive&&g===generation&&props.active}
function clear(){generation++;password.value='';file.value=null;if(fileInput.value)fileInput.value.value='';message.value='';failure.value='';state.value=null;storage.value=null;history.value=[];busy.value=false}
async function work(fn){if(!props.active||busy.value)return;const g=generation;busy.value=true;failure.value='';message.value='';try{await fn(g)}catch(e){if(valid(g))failure.value=errors[e.message]||'저장소 또는 파일을 확인하지 못했습니다. 완료나 0건으로 간주하지 않으며 기존 기록은 보존됩니다.'}finally{if(valid(g))busy.value=false}}
async function refresh(g){const s=await vault.snapshot(props.owner),b=await vault.browserStorage(),h=await audit.list(props.owner);if(valid(g)){state.value=s;storage.value=b;history.value=h}}
function reload(){return work(refresh)}
async function exportFile(){await work(async g=>{
 const actor=props.owner,s=await vault.snapshot(actor),h=await audit.list(actor);if(h.some(x=>x.corrupt))throw Error('audit_corrupt');s.auditHistory=h
 const text=await vault.encrypt(s,password.value),digest=await vault.hash(text);if(!valid(g))return
 const row=await audit.append({actor,exportId:crypto.randomUUID(),archiveDigest:digest,count:s.entries.length,state:'prepared'});if(!valid(g))return
 const url=URL.createObjectURL(new Blob([text],{type:'application/json'})),a=document.createElement('a');a.href=url;a.download=`student-safety-preserved-${row.exportId}.json`;a.click();setTimeout(()=>URL.revokeObjectURL(url),1000)
 password.value='';message.value='암호화 파일 다운로드를 요청했습니다. 저장 완료 확인은 아직입니다. 저장한 파일을 아래에서 직접 선택하고 암호를 다시 입력해 검증해 주세요.';await refresh(g)
})}
function choose(e){file.value=e.target.files?.[0]||null;message.value='';failure.value=''}
async function verifyFile(){await work(async g=>{
 const actor=props.owner,chosen=file.value;if(!chosen||chosen.size>16*1024*1024)throw Error('invalid_archive')
 const result=await vault.verifyCurrent(await chosen.text(),password.value,actor);if(!valid(g))return
 const prior=(await audit.list(actor)).find(x=>x.state==='prepared'&&x.archiveDigest===result.archiveDigest&&x.count===result.snapshot.entries.length);if(!prior)throw Error('audit_binding');if(!valid(g))return
 await audit.append({actor,exportId:prior.exportId,archiveDigest:result.archiveDigest,count:prior.count,state:'file_verified'});if(!valid(g))return
 password.value='';message.value=`파일 복호화·원문 해시·현재 미확인 ${result.current.entries.length}건 포함 여부를 검증했습니다. 원문 삭제·수신 확정·행정 종결·재전송은 수행하지 않았습니다.`;await refresh(g)
})}
function persist(){return work(async g=>{const granted=typeof navigator.storage?.persist==='function'?await navigator.storage.persist():false;if(valid(g)){message.value=granted?'브라우저의 지속 저장 허용을 확인했습니다. 사용자의 사이트 데이터 삭제나 기기 고장까지 방지하지는 못합니다.':'브라우저가 지속 저장을 허용하지 않았거나 지원하지 않습니다. 암호화 파일을 별도로 보관해 주세요.';await refresh(g)}})}
function bytes(n){return n===null||n===undefined?'확인 불가':`${(n/1024).toFixed(1)} KiB`}
onMounted(reload)
watch(()=>[props.owner,props.active],()=>{clear();if(props.active)reload()})
onUnmounted(()=>{clear();alive=false})
</script>
<template>
<details class="preservation-panel" data-testid="preservation-panel">
 <summary>장기 미확인 자료 · 내보내기와 저장 한도</summary>
 <p>행정 종결은 보류 중입니다. 내보낸 뒤에도 원문과 기존 차단 조건을 유지합니다. 이 화면은 현재 브라우저의 4개 웹 보관함을 다룹니다. 안드로이드 앱·서버·다른 브라우저의 저장량은 포함하지 않습니다.</p>
 <button @click="reload" :disabled="busy||!active">보관 현황 다시 확인</button>
 <p v-if="failure" role="alert" class="notice">{{ failure }}</p><p v-if="message" role="status">{{ message }}</p>
 <template v-if="state&&!failure">
  <p>마지막 조회: {{ state.createdAt }} · 작업 중 기록이 바뀌면 다시 확인해 주세요.</p>
  <p>원문 JSON 환산 합계: {{ bytes(state.usage.reduce((n,x)=>n+x.bytes,0)) }} · 실제 디스크 사용량과 다릅니다. 다른 계정은 건수·용량 합계만 포함하며 원문은 내보내지 않습니다.</p>
  <p v-if="state.unattributed" role="alert">소유 계정이 불명확한 {{ state.unattributed }}건은 내보내기에 포함할 수 없습니다. 원본은 보존되며 전체 보존 완료로 판단하지 마세요.</p>
  <div class="preservation-table"><table><caption>현재 브라우저 보관함별 저장 한도</caption><thead><tr><th>보관함</th><th>전체 / 한도</th><th>내 계정 / 한도</th><th>24시간 경과</th><th>운영 상태</th></tr></thead><tbody>
   <tr v-for="u in state.usage" :key="u.kind"><th>{{ names[u.kind] }}</th><td>{{ u.totalCount }} / {{ u.maxCount }}</td><td>{{ u.ownCount }} / {{ u.accountMax??'별도 조건' }}</td><td>{{ u.oldCount }}<span v-if="u.unknownAge"> · 시각 이상 {{ u.unknownAge }}</span></td><td>{{ u.blocked?'저장 한도로 새 명령 차단':u.ordinaryBlocked?'일반 조치 한도 도달 · SOS 예약분만 남음':u.warning?'용량 경고':'건수 한도 이내' }}<small> 행사·작업별 미확인 충돌은 별도로 차단됩니다.</small></td></tr>
  </tbody></table></div>
  <p>참가·명단·집합은 계정에 미확인 작업이 하나라도 있으면 새 작업이 차단됩니다. 일반 조치는 전체 60건·계정 12건부터 차단하고, SOS는 64건·16건까지 예약 공간을 사용합니다. 위험 검토·기기 명령은 계정당 16건입니다.</p>
 </template>
 <p v-if="storage">브라우저 사이트 전체 추정 사용량 {{ bytes(storage.usage) }} / 추정 할당량 {{ bytes(storage.quota) }} · 지속 저장 {{ storage.persisted===null?'확인 불가':storage.persisted?'허용':'미허용' }}<strong v-if="storage.warning"> · 80% 이상 사용 경고</strong><span v-if="storage.error"> · 일부 정보 확인 불가</span></p>
 <button @click="persist" :disabled="busy||!active">브라우저 지속 저장 요청</button>
 <p>저장 공간 부족 시 새 명령의 로컬 보관이 먼저 실패하므로 전송되지 않습니다. 자료를 지우거나 새 브라우저로 우회하지 말고 원래 계정으로 수신 대조를 진행하세요. SOS 접수가 막히면 현장 교사에게 직접 알리고 행사 비상 연락 절차를 사용하세요.</p>
 <label>보관 파일 암호 (12~256자)<input data-testid="archive-password" v-model="password" type="password" autocomplete="new-password" maxlength="256" :disabled="busy||!active"></label>
 <p>암호는 저장하거나 서버에 보내지 않습니다. 암호 분실 시 복호화할 수 없습니다. 파일과 암호는 서로 다른 안전한 위치에 보관하세요. 학생 원문이 들어 있는 파일을 프로젝트 소스 동기화 폴더에 넣지 마세요.</p>
 <button @click="exportFile" :disabled="busy||!active||password.length<12">내 계정 원문 암호화 내보내기</button>
 <label>저장한 파일 다시 선택<input ref="fileInput" data-testid="archive-file" type="file" accept=".json,application/json" @change="choose" :disabled="busy||!active"></label>
 <button @click="verifyFile" :disabled="busy||!active||!file||password.length<12">저장한 파일 재검증</button>
 <p>파일 재검증은 그 시점의 현재 기록이 포함됐는지 확인합니다. 서버 수신 여부나 재전송 가능 여부는 기존 수신 대조 화면에서 확인해야 합니다. 자동 복원·자동 삭제 기능은 없습니다.</p>
 <details><summary>내보내기 감사 이력 {{ history.length }}건</summary><p>이 브라우저의 메타데이터 기록입니다. 서버 감사 영수증이 아니며, 브라우저 저장소가 삭제되면 사라집니다. 이전 이력은 다음 암호화 파일에 함께 포함됩니다. 2,048건 한도에서 자동 삭제 없이 새 내보내기를 차단합니다.</p><ul><li v-for="r in history.slice(-30).reverse()" :key="r.id">{{ r.corrupt?'손상된 감사 기록':`${r.time} · ${r.state==='prepared'?'다운로드 준비 (저장 미확인)':'파일 재검증 완료'} · ${r.count}건 · SHA256 ${r.archiveDigest}` }}</li></ul></details>
</details>
</template>
<style scoped>
.preservation-panel{margin:16px 0;padding:16px;border:1px solid #cbd5e1;border-radius:10px;background:#fff;color:#172033}.preservation-panel summary{font-weight:700;cursor:pointer}.preservation-panel p{line-height:1.65}.preservation-panel label{display:block;margin:12px 0}.preservation-panel input{display:block;max-width:100%;margin-top:6px}.preservation-panel button{margin:6px 12px 6px 0}.preservation-table{overflow:auto}table{width:100%;border-collapse:collapse}td,th{text-align:left;padding:10px;border-bottom:1px solid #ddd;vertical-align:top}small{display:block}li{overflow-wrap:anywhere}
</style>
