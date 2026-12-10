import {accountFetch as fetch} from './accountBoundary.js'
// Independent of the v039 workflow database. Immutable commands, exact receipts only.
import {commandDigest} from './workflowOutbox.js'
export const DB_NAME='student-safety-operations-v041'
export const TTL=24*60*60*1000
const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const actions=new Set(['open_sos','open_call','display_reported','respond','acknowledge','record_action','confirm_physical','resolve','link_source','retire_source_link'])
const caseActions=new Set(['display_reported','respond','acknowledge','record_action','confirm_physical','resolve'])
let connection
const channel=typeof BroadcastChannel!=='undefined'?new BroadcastChannel(DB_NAME):null
channel?.addEventListener('message',()=>window.dispatchEvent(new Event('operations-change')))
function changed(){window.dispatchEvent(new Event('operations-change'));channel?.postMessage('changed')}
function fail(code){return Object.assign(new Error(code),{code,local:true})}
function integer(n){return Number.isSafeInteger(n)&&n>=0}
function revision(n){return integer(n)&&n>=1&&n<=2147483646}
function record(actor,url,body,createdAt=Date.now()){
 if(!Number.isSafeInteger(actor)||actor<=0||typeof body!=='string'||new TextEncoder().encode(body).length>8192)throw fail('invalid_outbox')
 let command;try{command=JSON.parse(body)}catch{throw fail('invalid_outbox')}
 const m=url.match(/^\/api\/operations\/events\/([^/]+)\/commands\/$/)
 if(!m||!uuid.test(m[1])||!command||Array.isArray(command)||typeof command!=='object'||!uuid.test(command.request_id)||!actions.has(command.action)||/"(?:token|password|csrf_token)"\s*:|SSJOIN1:/.test(body))throw fail('invalid_outbox')
 let lane
 if(caseActions.has(command.action)){if(!uuid.test(command.case_id)||!revision(command.expected_revision))throw fail('invalid_outbox');lane='case:'+command.case_id}
 else if(command.action==='link_source'){if(!uuid.test(command.source_id))throw fail('invalid_outbox');lane='source:'+command.source_id}
 else if(command.action==='retire_source_link'){if(!uuid.test(command.link_id)||!revision(command.expected_link_revision))throw fail('invalid_outbox');lane='link:'+command.link_id}
 else lane='new:'+command.request_id
 if(!Number.isFinite(createdAt)||createdAt<=0)throw fail('invalid_outbox')
 return {v:1,key:`${actor}:${command.request_id}`,actor,event:m[1],kind:'operations',url,body,createdAt,lane}
}
export function validated(r){if(!r||r.v!==1)throw fail('invalid_outbox');const next=record(r.actor,r.url,r.body,r.createdAt);if(JSON.stringify(next)!==JSON.stringify(r))throw fail('invalid_outbox');return r}
function database(){
 if(!connection)connection=new Promise((resolve,reject)=>{const q=indexedDB.open(DB_NAME,1);q.onupgradeneeded=()=>{q.result.createObjectStore('requests',{keyPath:'key'});q.result.createObjectStore('ordering',{keyPath:'key'})};q.onsuccess=()=>{q.result.onversionchange=()=>{q.result.close();connection=null};resolve(q.result)};q.onerror=q.onblocked=()=>reject(fail('storage_unavailable'))}).catch(e=>{connection=null;throw e})
 return connection
}
async function transaction(mode,run){try{const d=await database();return await new Promise((resolve,reject)=>{const t=d.transaction(['requests','ordering'],mode,mode==='readwrite'?{durability:'strict'}:{});let value,error;t.oncomplete=()=>resolve(value);t.onerror=t.onabort=()=>reject(error||fail('storage_unavailable'));run(t.objectStore('requests'),t.objectStore('ordering'),x=>value=x,e=>{error=e;t.abort()})})}catch(e){throw e.local?e:fail('storage_unavailable')}}
async function snapshot(){return transaction('readonly',(s,o,done)=>{const a=s.getAll(),b=o.getAll();let rows,proofs;const complete=()=>{if(rows&&proofs)done({rows,proofs})};a.onsuccess=()=>{rows=a.result;complete()};b.onsuccess=()=>{proofs=b.result;complete()}})}
function timestamp(value){
 if(typeof value!=='string')return false
 const m=value.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,6})?(?:Z|[+-](\d{2}):(\d{2}))$/)
 if(!m||!Number.isFinite(Date.parse(value)))return false
 const [,y,mo,d,h,mi,s,oh,om]=m.map(Number),date=new Date(0);date.setUTCFullYear(y,mo-1,d)
 return date.getUTCFullYear()===y&&date.getUTCMonth()===mo-1&&date.getUTCDate()===d&&h<24&&mi<60&&s<60&&(!m[7]||oh<24&&om<60)
}
async function confirmation(r,data){
 validated(r);const c=data?.confirmation,id=JSON.parse(r.body).request_id
 if(!c||c.version!=='workflow-confirmation-v039'||c.actor_id!==r.actor||c.event_id!==r.event||c.request_id!==id||c.kind!=='operations'||c.invitation_id!==undefined||c.command_digest!==await commandDigest(r.body))throw Error('invalid_receipt')
 return id
}
export async function verifiedLookup(r,d){
 const id=await confirmation(r,d),cmd=JSON.parse(r.body)
 if(d.request_id!==id||!['committed','not_recorded'].includes(d.state)||!timestamp(d.server_time)||(d.state==='committed'?!timestamp(d.committed_at):d.committed_at!==null))throw Error('invalid_receipt')
 if(!caseActions.has(cmd.action)){if(d.ordering!==null)throw Error('invalid_ordering');return false}
 const o=d.ordering
 if(!o||o.case_id!==cmd.case_id||o.expected_revision!==cmd.expected_revision||!integer(o.current_revision)||o.current_revision<1||o.current_revision>2147483647||typeof o.blocked_for_new_command!=='boolean')throw Error('invalid_ordering')
 const expected=d.state==='committed'?['committed',false]:o.current_revision>cmd.expected_revision?['past_revision',false]:o.current_revision===cmd.expected_revision?['same_revision_unknown',true]:['revision_ahead',true]
 if(o.reason!==expected[0]||o.blocked_for_new_command!==expected[1])throw Error('invalid_ordering')
 return d.state==='not_recorded'&&o.reason==='past_revision'
}
async function pastProof(r,p){try{return p?.key===r.key&&await verifiedLookup(r,p.data)}catch{return false}}
export async function list(actor){
 const {rows,proofs}=await snapshot(),result=[]
 for(const r of rows.filter(r=>r.actor===actor)){try{validated(r);const p=proofs.find(p=>p.key===r.key);result.push({record:r,past:await pastProof(r,p),proof:p?.data})}catch{result.push({record:{key:r.key,actor:r.actor},corrupt:true,past:false})}}
 return result
}
export async function stage(actor,url,body){
 const n=record(actor,url,body)
 // Proof hashing occurs outside the IDB transaction. Re-read and compare both stores
 // atomically before using those results, so competing tabs cannot bypass ordering.
 for(let attempt=0;attempt<4;attempt++){
  const before=await snapshot(),past=new Set()
  for(const r of before.rows)if(await pastProof(r,before.proofs.find(p=>p.key===r.key)))past.add(r.key)
  const result=await transaction('readwrite',(s,o,done,reject)=>{const a=s.getAll(),b=o.getAll();let rows,proofs;const complete=()=>{if(!rows||!proofs)return;if(JSON.stringify(rows)!==JSON.stringify(before.rows)||JSON.stringify(proofs)!==JSON.stringify(before.proofs)){done(null);return}
   const old=rows.find(r=>r.key===n.key)
   if(old){try{validated(old)}catch(e){reject(e);return}if(old.url!==url||old.body!==body){reject(fail('request_reused'));return}if(past.has(old.key)){reject(fail('past_request'));return}done(old);return}
   const mine=rows.filter(r=>r.actor===actor),sos=JSON.parse(body).action==='open_sos'
   if(rows.length>=64||mine.length>=16||(!sos&&(rows.length>=60||mine.length>=12))){reject(fail('storage_full'));return}
   if(mine.some(r=>{try{validated(r);return false}catch{return true}})){reject(fail('corrupt_pending'));return}
   if(mine.some(r=>r.event===n.event&&r.lane===n.lane&&!past.has(r.key))){reject(fail('case_pending'));return}
   s.add(n);done(n)
  };a.onsuccess=()=>{rows=a.result;complete()};b.onsuccess=()=>{proofs=b.result;complete()}})
  if(result){changed();return result}
 }
 throw fail('storage_busy')
}
async function removeConfirmed(r){await transaction('readwrite',(s,o,done,reject)=>{const q=s.get(r.key);q.onsuccess=()=>{if(q.result&&JSON.stringify(q.result)!==JSON.stringify(r)){reject(fail('invalid_outbox'));return}s.delete(r.key);o.delete(r.key);done(true)}});changed()}
export async function acknowledge(r,d){await verifiedLookup(r,d);if(d.state!=='committed')throw Error('unconfirmed_request');await removeConfirmed(r)}
async function keepOrdering(r,d){
 if(!await verifiedLookup(r,d))return
 await transaction('readwrite',(s,o,done,reject)=>{const q=s.get(r.key);q.onsuccess=()=>{if(!q.result||JSON.stringify(q.result)!==JSON.stringify(r)){reject(fail('invalid_outbox'));return}o.put({key:r.key,data:d});done(true)}});changed()
}
export function settled(r){window.dispatchEvent(new CustomEvent('operations-settled',{detail:r}));channel?.postMessage('changed')}
export async function durableFetch(actor,url,options){
 const r=await stage(actor,url,options.body)
 if(options.signal?.aborted)throw new DOMException('Aborted','AbortError')
 const response=await fetch(url,{credentials:'same-origin',cache:'no-store',...options,headers:{...options.headers,'X-Workflow-Actor':String(actor)}})
 if(response.ok){
  if(response.status!==200)throw Error('unverified_response')
  let d;try{d=await response.clone().json()}catch{throw Error('unverified_response')}
  const id=await confirmation(r,d)
  if(d.request_id!==id||!timestamp(d.committed_at))throw Error('unverified_response')
  await removeConfirmed(r);settled(r)
 }
 return response
}
export async function check(r,csrf,signal){
 validated(r)
 const response=await fetch(`/api/operations/events/${r.event}/recovery/`,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:JSON.stringify({kind:'operations',command:JSON.parse(r.body)}),signal})
 let d;try{d=await response.json()}catch{}
 if(!response.ok)throw Object.assign(Error('recovery'),{status:response.status,code:d?.code})
 if(response.status!==200)throw Error('invalid_receipt')
 await verifiedLookup(r,d)
 await keepOrdering(r,d)
 return {...d,expired:Date.parse(d.server_time)-r.createdAt>TTL||r.createdAt-Date.parse(d.server_time)>300000}
}
export function preservationMessage(status){return [401,403,404].includes(status)?'현재 계정의 행사 권한을 확인하지 못했습니다. 요청은 이 브라우저에 보존됩니다. 원래 계정으로 다시 로그인하고 교사에게 확인하세요.':'서버 수신을 아직 확인하지 못했습니다. 요청은 이 브라우저에 보존됩니다. 아래 보관함에서 서버 기록을 확인하세요.'}
