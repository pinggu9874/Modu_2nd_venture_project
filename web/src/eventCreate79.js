import {boundedAccount79} from './boundedAccount79.js'
const DB='student-safety-event-create-v079',uuid=/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/
export const profiles79=['default','1h-1t','1h-3t','4h-1t','4h-3t']
export async function sha79(body){return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(body))),b=>b.toString(16).padStart(2,'0')).join('')}
function validate(actor,body){
 if(!Number.isSafeInteger(actor)||actor<1||typeof body!=='string'||new TextEncoder().encode(body).length>2048)throw Error('invalid_record')
 const d=JSON.parse(body)
 if(!d||Object.keys(d).sort().join(',')!=='name,profile,request_id'||!uuid.test(d.request_id)||typeof d.name!=='string'||!d.name.trim()||Array.from(d.name).length>100||!profiles79.includes(d.profile)||JSON.stringify(d)!==body)throw Error('invalid_record')
 if(Array.from(d.name).some(c=>c.codePointAt(0)===0||(c.codePointAt(0)>=0xd800&&c.codePointAt(0)<=0xdfff)))throw Error('invalid_text')
 return d
}
function abort(signal){if(signal?.aborted)throw new DOMException('Aborted','AbortError')}
async function tx(mode,run,signal){
 abort(signal)
 const db=await new Promise((resolve,reject)=>{const q=indexedDB.open(DB,1);q.onupgradeneeded=()=>{q.result.createObjectStore('commands',{keyPath:'key'});q.result.createObjectStore('receipts',{keyPath:'key'})};q.onsuccess=()=>resolve(q.result);q.onerror=q.onblocked=()=>reject(Error('storage_unavailable'))})
 try{abort(signal);return await new Promise((resolve,reject)=>{
  const t=db.transaction(['commands','receipts'],mode,mode==='readwrite'?{durability:'strict'}:{});let value,error
  const cancel=()=>{try{t.abort()}catch{}};signal?.addEventListener('abort',cancel,{once:true})
  const done=()=>signal?.removeEventListener('abort',cancel)
  t.oncomplete=()=>{done();resolve(value)};t.onerror=t.onabort=()=>{done();reject(error||Error('storage_unavailable'))}
  run(t.objectStore('commands'),t.objectStore('receipts'),v=>value=v,e=>{error=e;cancel()})
 })}finally{db.close()}
}
export async function list79(actor){
 const records=await tx('readonly',(c,p,done)=>{let rows,proofs;const join=()=>{if(rows&&proofs)done(rows.filter(r=>r.actor===actor).map(r=>({...r,confirmed:proofs.some(p=>p.key===r.key&&p.sha256===r.sha256)})))};c.getAll().onsuccess=e=>{rows=e.target.result;join()};p.getAll().onsuccess=e=>{proofs=e.target.result;join()}})
 for(const r of records){validate(r.actor,r.body);if(await sha79(r.body)!==r.sha256)throw Error('local_record_changed')}
 return records
}
export async function stage79(actor,command,signal){
 const body=JSON.stringify(command),d=validate(actor,body),record={key:actor+':'+d.request_id,actor,body,sha256:await sha79(body),created_at:Date.now()}
 return tx('readwrite',(c,p,done,no)=>{
  let rows,proofs;const join=()=>{if(!rows||!proofs)return;try{
   for(const r of rows)validate(r.actor,r.body)
   const existing=rows.find(x=>x.key===record.key);if(existing){if(existing.body!==body||existing.sha256!==record.sha256)throw Error('request_reused');done(existing);return}
   if(rows.length>=256||rows.filter(x=>x.actor===actor).length>=32)throw Error('storage_limit_preserve_originals')
   if(rows.some(x=>x.actor===actor&&!proofs.some(p=>p.key===x.key&&p.sha256===x.sha256)))throw Error('pending_creation_preserved')
   c.add(record);done(record)
  }catch(e){no(e)}}
  c.getAll().onsuccess=e=>{rows=e.target.result;join()};p.getAll().onsuccess=e=>{proofs=e.target.result;join()}
 },signal)
}
function proof79(r,d){const cmd=validate(r.actor,r.body);return d?.state==='committed'&&d.actor_id===r.actor&&d.request_id===cmd.request_id&&d.wire_sha256===r.sha256&&uuid.test(d.event_id)&&d.event?.id===d.event_id&&d.profile===cmd.profile&&d.phone_mib===(cmd.profile==='default'?256:cmd.profile.startsWith('4h')?3072:1536)&&d.server_limits_changed===false}
export async function send79(r,csrf,{recover=false,signal}={}){
 validate(r.actor,r.body);if(await sha79(r.body)!==r.sha256)throw Error('local_record_changed')
 const headers={'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},cmd=JSON.parse(r.body)
 let d
 if(recover){
  const {response:q,data:found}=await boundedAccount79('/api/input/event-create/?'+new URLSearchParams({request_id:cmd.request_id,wire_sha256:r.sha256}),{headers,signal});if(!q.ok)throw Error('대조 실패 '+q.status);d=found;abort(signal)
  if(d.state==='not_recorded'&&d.actor_id===r.actor&&d.request_id===cmd.request_id&&d.wire_sha256===r.sha256)d=null
  else if(!proof79(r,d))throw Error('invalid_receipt')
 }
 if(!d){const {response,data:created}=await boundedAccount79('/api/input/event-create/',{method:'POST',headers,body:r.body,signal});if(![200,201].includes(response.status))throw Error('생성 미확인 '+response.status);d=created;abort(signal)}
 if(!proof79(r,d))throw Error('invalid_receipt')
 await tx('readwrite',(c,p,done,no)=>{c.get(r.key).onsuccess=e=>{if(e.target.result?.body!==r.body||e.target.result?.sha256!==r.sha256){no(Error('local_record_changed'));return}p.put({key:r.key,sha256:r.sha256,proof:d});done(true)}},signal)
 return d
}
