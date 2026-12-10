import {accountFetch} from './accountBoundary.js'
import {commandDigest} from './workflowOutbox.js'
// Only immutable command input is durable. Responses and one-time tokens never enter this store.
export const DB_NAME='student-safety-device-commands-v045'
export const TTL=24*60*60*1000
const uuid='[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}',uuidRE=new RegExp(`^${uuid}$`)
let connection
const firstSend=new WeakSet(),channel=typeof BroadcastChannel!=='undefined'?new BroadcastChannel(DB_NAME):null
channel?.addEventListener('message',()=>window.dispatchEvent(new Event('credential-change')))
function changed(){window.dispatchEvent(new Event('credential-change'));channel?.postMessage('changed')}
function fail(code){return Object.assign(Error(code),{code,local:true})}
function text(s,max){if(typeof s!=='string'||!s.trim()||s.length>max||s.includes('\0'))return false;for(const c of s){const n=c.codePointAt(0);if(n>=0xd800&&n<=0xdfff)return false}return true}
export function route(url){
 const m=typeof url==='string'&&url.match(new RegExp(`^/api/input/events/(${uuid})/sources/(?:(${uuid})/credentials/(?:(${uuid})/(rotate|revoke)/)?)?$`))
 if(!m)throw fail('invalid_outbox')
 return {event:m[1],kind:m[4]||(m[2]?'issue':'create'),source:m[2]||null,target:m[3]||null}
}
function record(actor,url,body,createdAt=Date.now()){
 if(!Number.isSafeInteger(actor)||actor<=0||typeof body!=='string'||new TextEncoder().encode(body).length>4096||!Number.isFinite(createdAt)||createdAt<=0)throw fail('invalid_outbox')
 let c;try{c=JSON.parse(body)}catch{throw fail('invalid_outbox')}
 const meta=route(url)
 if(!c||Array.isArray(c)||!uuidRE.test(c.request_id))throw fail('invalid_outbox')
 const expected=meta.kind==='create'?'device_label,kind,modality,request_id':meta.kind==='revoke'?'reason,request_id':'label,request_id,ttl_minutes'
 if(Object.keys(c).sort().join(',')!==expected)throw fail('invalid_outbox')
 if(meta.kind==='create'){
  if(!text(c.device_label,80)||!['development','smartphone','meta_glasses'].includes(c.kind)||!['location','audio','video'].includes(c.modality))throw fail('invalid_outbox')
 }else if(meta.kind==='revoke'){
  if(!text(c.reason,160))throw fail('invalid_outbox')
 }else if(!text(c.label,80)||!Number.isSafeInteger(c.ttl_minutes)||c.ttl_minutes<1||c.ttl_minutes>1440)throw fail('invalid_outbox')
 // UI commands have unique keys and canonical scalar types; a duplicate-key body is never staged.
 if(JSON.stringify(c)!==body)throw fail('invalid_outbox')
 return {v:1,key:`${actor}:${c.request_id}`,actor,...meta,url,body,createdAt}
}
export function validated(r){if(!r||r.v!==1)throw fail('invalid_outbox');const n=record(r.actor,r.url,r.body,r.createdAt);if(JSON.stringify(n)!==JSON.stringify(r))throw fail('invalid_outbox');return r}
function database(){
 if(!connection)connection=new Promise((resolve,reject)=>{const q=indexedDB.open(DB_NAME,1);q.onupgradeneeded=()=>q.result.createObjectStore('requests',{keyPath:'key'});q.onsuccess=()=>{q.result.onversionchange=()=>{q.result.close();connection=null};resolve(q.result)};q.onerror=q.onblocked=()=>reject(fail('storage_unavailable'))}).catch(e=>{connection=null;throw e})
 return connection
}
function aborted(signal){if(signal?.aborted)throw new DOMException('Aborted','AbortError')}
async function transaction(mode,run,signal){
 try{aborted(signal);const db=await database();aborted(signal);return await new Promise((resolve,reject)=>{
  const t=db.transaction('requests',mode,mode==='readwrite'?{durability:'strict'}:{});let value,error
  const abort=()=>{try{t.abort()}catch{}}
  signal?.addEventListener('abort',abort,{once:true})
  function finish(){signal?.removeEventListener('abort',abort)}
  t.oncomplete=()=>{finish();resolve(value)};t.onerror=t.onabort=()=>{finish();reject(error||(signal?.aborted?new DOMException('Aborted','AbortError'):fail('storage_unavailable')))}
  run(t.objectStore('requests'),v=>value=v,e=>{error=e;t.abort()})
 })}catch(e){throw e.local||e.name==='AbortError'?e:fail('storage_unavailable')}
}
export async function list(actor){return transaction('readonly',(s,done)=>{const q=s.getAll();q.onsuccess=()=>done(q.result.filter(r=>r.actor===actor||!Number.isSafeInteger(r.actor)||r.actor<=0).map(r=>{try{return {record:validated(r)}}catch{return {record:{key:r.key,actor:r.actor},corrupt:true}}}))})}
export async function stage(actor,url,body){
 const n=record(actor,url,body)
 const result=await transaction('readwrite',(s,done,reject)=>{const q=s.getAll();q.onsuccess=()=>{
  const rows=q.result,old=rows.find(r=>r.key===n.key)
  if(old){try{validated(old)}catch(e){reject(e);return}if(old.url!==url||old.body!==body){reject(fail('request_reused'));return}done({record:old,fresh:false});return}
  if(rows.length>=64||rows.filter(r=>r.actor===actor).length>=16){reject(fail('storage_full'));return}
  if(rows.some(r=>{if(r.actor!==actor&&Number.isSafeInteger(r.actor)&&r.actor>0)return false;try{validated(r);return false}catch{return true}})){reject(fail('corrupt_pending'));return}
  if(rows.some(r=>r.actor===actor&&r.event===n.event)){reject(fail('event_pending'));return}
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
 if(!c||c.version!==version||c.actor_id!==r.actor||c.event_id!==r.event||c.kind!==r.kind||c.source_id!==r.source||c.target_id!==r.target||c.request_id!==id||c.command_digest!==await commandDigest(r.body))throw Error('invalid_receipt')
 return id
}
async function committed(r,d){
 const id=await binding(r,d?.confirmation,'device-command-confirmation-v045'),c=d.confirmation
 if(d.state!=='committed'||d.request_id!==id||!timestamp(d.committed_at)||!timestamp(d.server_time)||!Number.isSafeInteger(c.receipt_id)||c.receipt_id<=0||!uuidRE.test(c.result_source_id)||r.source&&c.result_source_id!==r.source)throw Error('invalid_receipt')
 if(r.kind==='create'?c.result_credential_id!==null:!uuidRE.test(c.result_credential_id)||r.kind==='revoke'&&c.result_credential_id!==r.target)throw Error('invalid_receipt')
}
export async function verifiedLookup(r,d){
 const id=await binding(r,d?.query_confirmation,'device-command-query-v045')
 if(d.request_id!==id||!timestamp(d.server_time)||'token' in d)throw Error('invalid_receipt')
 if(d.state==='committed'){await committed(r,d);return}
 if(d.confirmation!==null||d.committed_at!==null)throw Error('invalid_receipt')
 if(d.state==='legacy_unverifiable')return
 if(d.state!=='not_recorded'||typeof d.retry_allowed!=='boolean'||typeof d.reason!=='string'||!d.reason||d.retry_allowed&&d.reason!=='open')throw Error('invalid_receipt')
}
async function removeConfirmed(r,signal){
 await transaction('readwrite',(s,done,reject)=>{const q=s.get(r.key);q.onsuccess=()=>{
  if(signal?.aborted){reject(new DOMException('Aborted','AbortError'));return}
  if(q.result&&JSON.stringify(q.result)!==JSON.stringify(r)){reject(fail('invalid_outbox'));return}
  try{s.delete(r.key);done(true)}catch{reject(fail('storage_unavailable'))}
 }},signal);changed()
}
function settled(r){window.dispatchEvent(new CustomEvent('credential-settled',{detail:{actor:r.actor,event:r.event}}))}
export async function acknowledge(r,d,signal){await verifiedLookup(r,d);if(d.state!=='committed')throw Error('unconfirmed_request');aborted(signal);await removeConfirmed(r,signal);settled(r)}
async function sendStored(r,csrf,signal){
 validated(r);const own=(await list(r.actor)).find(x=>x.record.key===r.key)
 if(!own||own.corrupt||JSON.stringify(own.record)!==JSON.stringify(r))throw fail('invalid_outbox')
 aborted(signal)
 const response=await accountFetch(r.url,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:r.body,signal})
 let result
 if(response.ok){
  if(![200,201].includes(response.status))throw Error('unverified_response')
  try{result=await response.json()}catch{throw Error('unverified_response')}
  await committed(r,result)
  const c=result.confirmation
  if(r.kind==='create'?result.id!==c.result_source_id:result.credential?.id!==c.result_credential_id)throw Error('invalid_receipt')
  aborted(signal);await removeConfirmed(r,signal);settled(r)
 }
 return {response,result}
}
export async function submit(r,csrf,signal){
 validated(r);if(!firstSend.has(r)||Date.now()-r.createdAt>60000||r.createdAt-Date.now()>300000)throw fail('lookup_required')
 firstSend.delete(r);return sendStored(r,csrf,signal)
}
export async function check(r,csrf,signal){
 validated(r);aborted(signal)
 const response=await accountFetch(`/api/input/events/${r.event}/device-command-recovery/`,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:JSON.stringify({kind:r.kind,source_id:r.source,target_id:r.target,command:JSON.parse(r.body)}),signal})
 let d;try{d=await response.json()}catch{}
 if(!response.ok)throw Object.assign(Error('recovery'),{status:response.status,code:d?.code})
 if(response.status!==200)throw Error('invalid_receipt')
 await verifiedLookup(r,d);aborted(signal)
 return {...d,expired:Date.parse(d.server_time)-r.createdAt>TTL||r.createdAt-Date.parse(d.server_time)>300000}
}
export async function retry(r,csrf,signal){
 const d=await check(r,csrf,signal);aborted(signal)
 if(d.state==='committed'){await acknowledge(r,d,signal);return {confirmed:true}}
 if(d.state!=='not_recorded'||!d.retry_allowed||d.expired)throw fail('retry_unavailable')
 // A recovered command may mint a new token if it was never received. It is not
 // returned to the recovery UI, logged, persisted or displayed in a new context.
 const {response}=await sendStored(r,csrf,signal)
 return {confirmed:response.ok,status:response.status}
}
export function preservationMessage(status){return [401,403,404].includes(status)?'계정·행사 권한을 확인하지 못했습니다. 원래 기기 명령은 보존됩니다. 원래 계정으로 다시 로그인하고 서버 수신을 대조하세요.':'처리 여부를 정확히 확인하지 못했습니다. 원래 기기 명령을 보존했습니다. 기기 명령 보관함에서 서버 수신을 확인하세요.'}
