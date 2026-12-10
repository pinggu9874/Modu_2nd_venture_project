import {accountFetch as fetch} from './accountBoundary.js'
// v043: immutable teacher memos. Unknown requests never expire or disappear locally.
import {commandDigest} from './workflowOutbox.js'
export const DB_NAME='student-safety-risk-reviews-v043'
export const TTL=24*60*60*1000
const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
let connection
const firstSend=new WeakSet()
const channel=typeof BroadcastChannel!=='undefined'?new BroadcastChannel(DB_NAME):null
channel?.addEventListener('message',()=>window.dispatchEvent(new Event('risk-change')))
function changed(){window.dispatchEvent(new Event('risk-change'));channel?.postMessage('changed')}
function fail(code){return Object.assign(Error(code),{code,local:true})}
function revision(n){return Number.isInteger(n)&&n>=0&&n<=100}
// DRF CharField uses Python str.strip; raw command text itself stays unchanged.
function normalizedNote(s){return s.replace(/^[\u0009-\u000d\u001c-\u0020\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+|[\u0009-\u000d\u001c-\u0020\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+$/g,'')}
function record(actor,url,body,createdAt=Date.now()){
 if(!Number.isSafeInteger(actor)||actor<=0||typeof body!=='string'||new TextEncoder().encode(body).length>16384)throw fail('invalid_outbox')
 let c;try{c=JSON.parse(body)}catch{throw fail('invalid_outbox')}
 const m=typeof url==='string'&&url.match(/^\/api\/risk\/events\/([^/]+)\/results\/([^/]+)\/reviews\/$/)
 if(!m||!uuid.test(m[1])||!uuid.test(m[2])||!c||Array.isArray(c)||Object.keys(c).sort().join(',')!=='expected_revision,note,request_id,state'||!uuid.test(c.request_id)||!revision(c.expected_revision)||!['reviewing','action_recorded','dismissed'].includes(c.state)||typeof c.note!=='string'||!c.note.trim()||c.note.length>2000||c.note.includes('\0'))throw fail('invalid_outbox')
 for(const char of c.note){const n=char.codePointAt(0);if(n>=0xd800&&n<=0xdfff)throw fail('invalid_outbox')}
 if(!Number.isFinite(createdAt)||createdAt<=0)throw fail('invalid_outbox')
 return {v:1,key:`${actor}:${c.request_id}`,actor,event:m[1],result:m[2],kind:'risk_review',url,body,createdAt}
}
export function validated(r){if(!r||r.v!==1)throw fail('invalid_outbox');const n=record(r.actor,r.url,r.body,r.createdAt);if(JSON.stringify(n)!==JSON.stringify(r))throw fail('invalid_outbox');return r}
function database(){
 if(!connection)connection=new Promise((resolve,reject)=>{const q=indexedDB.open(DB_NAME,1);q.onupgradeneeded=()=>q.result.createObjectStore('requests',{keyPath:'key'});q.onsuccess=()=>{q.result.onversionchange=()=>{q.result.close();connection=null};resolve(q.result)};q.onerror=q.onblocked=()=>reject(fail('storage_unavailable'))}).catch(e=>{connection=null;throw e})
 return connection
}
async function transaction(mode,run){try{const db=await database();return await new Promise((resolve,reject)=>{const t=db.transaction('requests',mode,mode==='readwrite'?{durability:'strict'}:{});let value,error;t.oncomplete=()=>resolve(value);t.onerror=t.onabort=()=>reject(error||fail('storage_unavailable'));run(t.objectStore('requests'),v=>value=v,e=>{error=e;t.abort()})})}catch(e){throw e.local?e:fail('storage_unavailable')}}
export async function list(actor){return transaction('readonly',(s,done)=>{const q=s.getAll();q.onsuccess=()=>done(q.result.filter(r=>r.actor===actor).map(r=>{try{return {record:validated(r)}}catch{return {record:{key:r.key,actor:r.actor},corrupt:true}}}))})}
export async function stage(actor,url,body){
 const n=record(actor,url,body)
 const result=await transaction('readwrite',(s,done,reject)=>{const q=s.getAll();q.onsuccess=()=>{
  const rows=q.result,old=rows.find(r=>r.key===n.key)
  if(old){try{validated(old)}catch(e){reject(e);return}if(old.url!==url||old.body!==body){reject(fail('request_reused'));return}done({record:old,fresh:false});return}
  const mine=rows.filter(r=>r.actor===actor)
  if(rows.length>=64||mine.length>=16){reject(fail('storage_full'));return}
  if(mine.some(r=>{try{validated(r);return false}catch{return true}})){reject(fail('corrupt_pending'));return}
  if(mine.some(r=>r.event===n.event&&r.result===n.result)){reject(fail('result_pending'));return}
  try{s.add(n);done({record:n,fresh:true})}catch{reject(fail('storage_unavailable'))}
 }})
 if(result.fresh)firstSend.add(result.record)
 changed();return result.record
}
function timestamp(value){
 if(typeof value!=='string')return false
 const m=value.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,6})?(?:Z|[+-](\d{2}):(\d{2}))$/)
 if(!m||!Number.isFinite(Date.parse(value)))return false
 const [,y,mo,d,h,mi,s,oh,om]=m.map(Number),date=new Date(0);date.setUTCFullYear(y,mo-1,d)
 return date.getUTCFullYear()===y&&date.getUTCMonth()===mo-1&&date.getUTCDate()===d&&h<24&&mi<60&&s<60&&(!m[7]||oh<24&&om<60)
}
async function binding(r,c,version){
 validated(r);const id=JSON.parse(r.body).request_id
 if(!c||c.version!==version||c.kind!=='risk_review'||c.actor_id!==r.actor||c.event_id!==r.event||c.result_id!==r.result||c.request_id!==id||c.command_digest!==await commandDigest(r.body))throw Error('invalid_receipt')
 return id
}
async function committed(r,d){
 const id=await binding(r,d?.confirmation,'risk-review-confirmation-v043'),c=d.confirmation,command=JSON.parse(r.body)
 if(d.state!=='committed'||d.request_id!==id||!timestamp(d.committed_at)||!timestamp(d.server_time)||!uuid.test(c.review_id)||c.revision!==command.expected_revision+1||!d.review||d.review.id!==c.review_id||d.review.revision!==c.revision||d.review.request_id!==id||d.review.state!==command.state||d.review.note!==normalizedNote(command.note))throw Error('invalid_receipt')
}
export async function verifiedLookup(r,d){
 const id=await binding(r,d?.query_confirmation,'risk-review-query-v043')
 if(d.request_id!==id||!timestamp(d.server_time))throw Error('invalid_receipt')
 if(d.state==='committed'){await committed(r,d);return}
 if(d.confirmation!==null)throw Error('invalid_receipt')
 if(d.state==='legacy_unverifiable')return
 const rev=JSON.parse(r.body).expected_revision
 if(d.state!=='not_recorded'||!revision(d.current_revision)||d.ordering!==(d.current_revision>rev?'past_revision':d.current_revision===rev?'same_revision_unknown':'revision_ahead'))throw Error('invalid_receipt')
}
async function removeConfirmed(r){await transaction('readwrite',(s,done,reject)=>{const q=s.get(r.key);q.onsuccess=()=>{if(q.result&&JSON.stringify(q.result)!==JSON.stringify(r)){reject(fail('invalid_outbox'));return}s.delete(r.key);done(true)}});changed()}
export async function acknowledge(r,d,signal){await verifiedLookup(r,d);if(d.state!=='committed')throw Error('unconfirmed_request');if(signal?.aborted)throw new DOMException('Aborted','AbortError');await removeConfirmed(r);settled(r)}
export function settled(r){window.dispatchEvent(new CustomEvent('risk-settled',{detail:{actor:r.actor,event:r.event,result:r.result}}));channel?.postMessage('changed')}
async function sendStored(r,csrf,signal){
 validated(r)
 const own=(await list(r.actor)).find(row=>row.record.key===r.key)
 if(!own||own.corrupt||JSON.stringify(own.record)!==JSON.stringify(r))throw fail('invalid_outbox')
 if(signal?.aborted)throw new DOMException('Aborted','AbortError')
 const response=await fetch(r.url,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:r.body,signal})
 if(response.ok){
  if(![200,201].includes(response.status))throw Error('unverified_response')
  let d;try{d=await response.clone().json()}catch{throw Error('unverified_response')}
  // Historical records cannot prove the exact original body, even on a 200 replay.
  if(d?.state==='legacy_unverifiable')throw Error('legacy_unverifiable')
  await committed(r,d)
  if(signal?.aborted)throw new DOMException('Aborted','AbortError')
  await removeConfirmed(r);settled(r)
 }
 return response
}
// First send is a separate API from retries. Existing rows cannot bypass a fresh lookup.
export async function submit(r,csrf,signal){
 validated(r)
 if(!firstSend.has(r)||Date.now()-r.createdAt>60000||r.createdAt-Date.now()>300000)throw fail('lookup_required')
 firstSend.delete(r)
 return sendStored(r,csrf,signal)
}
export async function check(r,csrf,signal){
 validated(r)
 const response=await fetch(r.url+'recovery/',{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:JSON.stringify({kind:'risk_review',command:JSON.parse(r.body)}),signal})
 let d;try{d=await response.json()}catch{}
 if(!response.ok)throw Object.assign(Error('recovery'),{status:response.status,code:d?.code})
 if(response.status!==200)throw Error('invalid_receipt')
 await verifiedLookup(r,d)
 return {...d,expired:Date.parse(d.server_time)-r.createdAt>TTL||r.createdAt-Date.parse(d.server_time)>300000}
}
export async function retry(r,csrf,signal){
 // Always query again after the explicit click: the displayed proof may be stale.
 const d=await check(r,csrf,signal)
 if(signal?.aborted)throw new DOMException('Aborted','AbortError')
 if(d.state==='committed'){await acknowledge(r,d,signal);return {confirmed:true}}
 if(d.state!=='not_recorded'||d.ordering!=='same_revision_unknown'||d.expired)throw fail('retry_unavailable')
 const response=await sendStored(r,csrf,signal)
 return {confirmed:response.ok,status:response.status}
}
export function preservationMessage(status){return [401,403,404].includes(status)?'현재 계정의 행사 권한을 확인하지 못했습니다. 원래 메모와 요청은 이 브라우저에 보존됩니다. 원래 계정으로 다시 로그인하고 담당 교사에게 확인하세요.':'서버 수신을 아직 확인하지 못했습니다. 원래 메모와 요청은 이 브라우저에 보존됩니다. 교사 메모 보관함에서 수신을 대조하세요.'}
export function storageMessage(code){return ({storage_full:'교사 메모 보관함이 가득 찼습니다. 미확인 기록은 삭제하지 않으며 새 요청을 보내지 않았습니다.',result_pending:'이 후보에는 수신 미확인 메모가 있습니다. 원래 메모를 먼저 대조하세요.',invalid_outbox:'메모 형식 또는 보관 기록을 확인하지 못해 요청을 보내지 않았습니다.',corrupt_pending:'읽을 수 없는 보관 기록이 있어 새 요청을 보내지 않았습니다. 기존 브라우저 자료를 보존하고 담당자에게 확인하세요.'})[code]||'브라우저에 메모를 보관하지 못해 요청을 보내지 않았습니다. 입력 내용과 기존 브라우저 자료를 보존하고 저장 공간을 확인하세요.'}
