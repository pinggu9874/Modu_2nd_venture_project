import {accountFetch as fetch} from './accountBoundary.js'
// Persist the immutable command before sending. No credentials or raw QR tokens.
export const DB_NAME='student-safety-workflow-v1'
export const TTL=24*60*60*1000
const uuid='[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
let dbPromise
const channel=typeof BroadcastChannel!=='undefined'?new BroadcastChannel(DB_NAME):null
channel?.addEventListener('message',()=>window.dispatchEvent(new Event('workflow-change')))
function changed(){window.dispatchEvent(new Event('workflow-change'));channel?.postMessage('changed')}
function failure(code){return Object.assign(new Error(code),{status:400,code,local:true})}
export function route(url){
 let m=url.match(new RegExp(`^/api/gather/events/(${uuid})/(roster/)?actions/$`))
 if(m)return {event:m[1],kind:m[2]?'roster':'gather'}
 m=url.match(new RegExp(`^/api/enrollment/events/(${uuid})/invitations/(?:(${uuid})/decision/)?$`))
 if(m)return {event:m[1],kind:m[2]?'enrollment_decide':'enrollment_issue',...(m[2]?{invitation_id:m[2]}:{})}
 throw failure('unsupported_persistence')
}
function record(owner,url,body,createdAt=Date.now()){
 if(!Number.isSafeInteger(owner)||owner<=0||typeof body!=='string'||new TextEncoder().encode(body).length>8192)throw failure('invalid_outbox')
 const command=JSON.parse(body),meta=route(url)
 if(!command||typeof command!=='object'||!new RegExp(`^${uuid}$`).test(command.request_id)||/"(?:token|password|csrf_token)"\s*:|SSJOIN1:/.test(body))throw failure('invalid_outbox')
 if(!Number.isFinite(createdAt)||createdAt<=0)throw failure('invalid_outbox')
 return {v:1,key:`${owner}:${command.request_id}`,owner,url,body,createdAt,...meta}
}
function validated(r){if(!r||r.v!==1)throw failure('invalid_outbox');const n=record(r.owner,r.url,r.body,r.createdAt);if(JSON.stringify(n)!==JSON.stringify(r))throw failure('invalid_outbox');return r}
function db(){
 if(!dbPromise)dbPromise=new Promise((resolve,reject)=>{const q=indexedDB.open(DB_NAME,1);q.onupgradeneeded=()=>q.result.createObjectStore('requests',{keyPath:'key'});q.onsuccess=()=>{q.result.onversionchange=()=>{q.result.close();dbPromise=null};resolve(q.result)};q.onerror=()=>reject(failure('storage_unavailable'));q.onblocked=()=>reject(failure('storage_unavailable'))}).catch(e=>{dbPromise=null;throw e})
 return dbPromise
}
async function transaction(mode,run){
 try{const d=await db();return await new Promise((resolve,reject)=>{const t=d.transaction('requests',mode,mode==='readwrite'?{durability:'strict'}:{}),s=t.objectStore('requests');let value,error;t.oncomplete=()=>resolve(value);t.onerror=t.onabort=()=>reject(error||failure('storage_unavailable'));run(s,x=>value=x,e=>{error=e;t.abort()})})}
 catch(e){throw e.status?e:failure('storage_unavailable')}
}
export async function list(owner){return transaction('readonly',(s,done)=>{const q=s.getAll();q.onsuccess=()=>done(q.result.filter(r=>r.owner===owner).map(r=>{try{return validated(r)}catch{return {key:r.key,owner:r.owner,corrupt:true}}}))})}
export async function stage(owner,url,body){
 const n=record(owner,url,body)
 const r=await transaction('readwrite',(s,done,fail)=>{const q=s.getAll();q.onsuccess=()=>{
  const rows=q.result,old=rows.find(x=>x.key===n.key)
  if(old){try{validated(old)}catch(e){return fail(e)}if(old.url!==url||old.body!==body)return fail(failure('request_reused'));done(old);return}
  if(rows.length>=64)return fail(failure('storage_full'))
  if(rows.some(x=>x.owner===owner))return fail(failure('pending_exists'))
  s.add(n);done(n)
 }})
 changed();return r
}
// Match Python json.dumps(sort_keys=True,separators=(',',':'),ensure_ascii=True).
// Workflow schemas use safe integer numbers; refuse ambiguous numeric encodings.
export function canonicalCommand(value){
 const quote=s=>JSON.stringify(s).replace(/[\u007f-\uffff]/g,c=>'\\u'+c.charCodeAt(0).toString(16).padStart(4,'0'))
 if(value===null)return 'null'
 if(typeof value==='string')return quote(value)
 if(typeof value==='boolean')return String(value)
 if(typeof value==='number'){if(!Number.isSafeInteger(value))throw new Error('invalid_command_number');return String(value)}
 if(Array.isArray(value))return '['+value.map(canonicalCommand).join(',')+']'
 if(typeof value!=='object')throw new Error('invalid_command')
 const compare=(a,b)=>{const x=Array.from(a),y=Array.from(b);for(let i=0;i<Math.min(x.length,y.length);i++){const d=x[i].codePointAt(0)-y[i].codePointAt(0);if(d)return d}return x.length-y.length}
 return '{'+Object.keys(value).sort(compare).map(k=>quote(k)+':'+canonicalCommand(value[k])).join(',')+'}'
}
export async function commandDigest(body){return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(canonicalCommand(JSON.parse(body))))),b=>b.toString(16).padStart(2,'0')).join('')}
async function verifiedConfirmation(r,d){
 validated(r)
 const c=d?.confirmation,id=JSON.parse(r.body).request_id
 if(!c||c.version!=='workflow-confirmation-v039'||c.actor_id!==r.owner||c.event_id!==r.event||c.request_id!==id||c.kind!==r.kind||c.invitation_id!==r.invitation_id||c.command_digest!==await commandDigest(r.body))throw new Error('invalid_receipt')
 return id
}
function validTimestamp(value){
 if(typeof value!=='string')return false
 const m=value.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,6})?(?:Z|[+-](\d{2}):(\d{2}))$/)
 if(!m||!Number.isFinite(Date.parse(value)))return false
 const [,year,month,day,hour,minute,second,offsetHour,offsetMinute]=m.map(Number),date=new Date(0)
 date.setUTCFullYear(year,month-1,day)
 return date.getUTCFullYear()===year&&date.getUTCMonth()===month-1&&date.getUTCDate()===day&&hour<24&&minute<60&&second<60&&(!m[7]||offsetHour<24&&offsetMinute<60)
}
async function verifiedLookup(r,d){
 const id=await verifiedConfirmation(r,d)
 if(d.request_id!==id||!['committed','not_recorded'].includes(d.state)||!validTimestamp(d.server_time)||(d.state==='committed'?!validTimestamp(d.committed_at):d.committed_at!==null))throw new Error('invalid_receipt')
}
// No public unchecked deletion path. Recheck the immutable row in the same transaction.
async function removeConfirmed(r){await transaction('readwrite',(s,done,fail)=>{const q=s.get(r.key);q.onsuccess=()=>{if(q.result){try{validated(q.result);if(JSON.stringify(q.result)!==JSON.stringify(r))throw failure('invalid_outbox')}catch(e){return fail(e)}s.delete(r.key)}done(true)}});changed()}
export async function acknowledge(r,d){await verifiedLookup(r,d);if(d.state!=='committed')throw new Error('unconfirmed_request');await removeConfirmed(r)}
export function preservationMessage(status){return [401,403,404].includes(status)?'계정·행사 권한을 확인하지 못했습니다. 요청은 보존됩니다. 해당 계정으로 다시 로그인하고 교사에게 서버 이력 확인을 요청하세요. 수신 확인 전에는 새 작업이 차단됩니다.':'이번 응답만으로 이전 요청의 수신 여부를 판단할 수 없습니다. 요청은 보존됩니다. 위 보관함에서 서버 기록을 확인하세요. 수신 확인 전에는 새 작업이 차단됩니다.'}
export function settled(r){window.dispatchEvent(new CustomEvent('workflow-settled',{detail:r}));channel?.postMessage('changed')}
export async function durableFetch(owner,url,options){
 if(url==='/api/enrollment/claim/' || /^\/api\/enrollment\/events\/[0-9a-f-]{36}\/claim\/$/.test(url))return fetch(url,{...options,headers:{...options.headers,'X-Workflow-Actor':String(owner)}})
 const r=await stage(owner,url,options.body)
 if(options.signal?.aborted)throw new DOMException('Aborted','AbortError')
 const response=await fetch(url,{...options,headers:{...options.headers,'X-Workflow-Actor':String(owner)}})
 // A proxy's successful non-JSON page is not proof that Django committed.
 if(response.ok){
  if(response.status!==200)throw new Error('unverified_response')
  let d;try{d=await response.clone().json()}catch{throw new Error('unverified_response')}
  const id=await verifiedConfirmation(r,d),receipt=r.kind.startsWith('enrollment_')?d?.receipt:d
  if(receipt?.request_id!==id||!validTimestamp(receipt.committed_at))throw new Error('unverified_response')
  await removeConfirmed(r)
 }
 // A retry's rejection never proves that an earlier request did not commit.
 return response
}
export async function check(r,csrf,signal){
 validated(r)
 const body={kind:r.kind,command:JSON.parse(r.body),...(r.invitation_id?{invitation_id:r.invitation_id}:{})}
 const response=await fetch(`/api/gather/events/${r.event}/recovery/`,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.owner)},body:JSON.stringify(body),signal})
 let d;try{d=await response.json()}catch{}
 if(!response.ok)throw Object.assign(new Error('recovery'),{status:response.status,code:d?.code})
 if(response.status!==200)throw new Error('invalid_receipt')
 await verifiedLookup(r,d)
 return {...d,expired:Date.parse(d.server_time)-r.createdAt>TTL||r.createdAt-Date.parse(d.server_time)>300000}
}
