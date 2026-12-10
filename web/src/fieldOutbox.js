import {accountFetch} from './accountBoundary.js'
export const DB='student-safety-field-v057'
export function canonical(v){if(Array.isArray(v))return '['+v.map(canonical).join(',')+']';if(v&&typeof v==='object')return '{'+Object.keys(v).sort().map(k=>JSON.stringify(k)+':'+canonical(v[k])).join(',')+'}';return JSON.stringify(v)}
export async function digest(v){return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(canonical(v)))),b=>b.toString(16).padStart(2,'0')).join('')}
function database(){return new Promise((ok,no)=>{const q=indexedDB.open(DB,1);q.onupgradeneeded=()=>{q.result.createObjectStore('commands',{keyPath:'key'});q.result.createObjectStore('receipts',{keyPath:'key'});q.result.createObjectStore('drafts',{keyPath:'key'})};q.onsuccess=()=>ok(q.result);q.onerror=q.onblocked=()=>no(Error('storage_unavailable'))})}
async function tx(store,mode,run){const db=await database();try{return await new Promise((ok,no)=>{const t=db.transaction(store,mode);let value;t.oncomplete=()=>ok(value);t.onerror=t.onabort=()=>no(Error('storage_unavailable'));run(t.objectStore(store),v=>value=v)})}finally{db.close()}}
export async function queue(actor,event,command){
 if(!Number.isSafeInteger(actor)||actor<1||!/^[-a-f0-9]{36}$/.test(event)||!/^[-a-f0-9]{36}$/.test(command.request_id))throw Error('invalid_scope')
 const body=JSON.stringify(command);if(body.length>16000||/"(?:token|password|csrf)"\s*:/.test(body))throw Error('invalid_body')
 const r={key:actor+':'+command.request_id,actor,event,command,created:Date.now(),digest:await digest(command)}
 return tx('commands','readwrite',(s,done)=>{const q=s.get(r.key);q.onsuccess=()=>{if(q.result){if(q.result.digest!==r.digest||q.result.event!==event||q.result.actor!==actor){s.transaction.abort();return}done(q.result)}else{s.add(r);done(r)}}})
}
export async function rows(actor){const all=await tx('commands','readonly',(s,d)=>{s.getAll().onsuccess=e=>d(e.target.result)});const proofs=await tx('receipts','readonly',(s,d)=>{s.getAll().onsuccess=e=>d(e.target.result)});return all.filter(r=>r.actor===actor).map(r=>({...r,confirmed:proofs.some(p=>p.key===r.key&&p.digest===r.digest)}))}
export async function submit(r,csrf,recover=false){
 if(r.digest!==await digest(r.command))throw Error('local_digest_changed')
 const response=await accountFetch(`/api/field/events/${r.event}/${recover?'recover':'commands'}/`,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json','X-CSRFToken':csrf,'X-Workflow-Actor':String(r.actor)},body:JSON.stringify(r.command)})
 const d=await response.json();if(!response.ok)throw Error(typeof d.code==='string'?d.code:'request_failed_'+response.status)
 const wire=Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(JSON.stringify(r.command)))),b=>b.toString(16).padStart(2,'0')).join('')
 if(d.actor_id!==r.actor||d.event_id!==r.event||d.request_id!==r.command.request_id||d.wire_sha256!==wire||!['committed','not_recorded'].includes(d.state))throw Error('invalid_receipt')
 if(d.state==='committed')await tx('receipts','readwrite',(s,done)=>{s.put({key:r.key,digest:r.digest,proof:d});done(d)})
 return d
}
export async function draft(actor,event,value){const copy=JSON.parse(JSON.stringify(value));return tx('drafts','readwrite',(s,d)=>{s.put({key:actor+':'+event,value:copy});d(true)})}
export async function readDraft(actor,event){return tx('drafts','readonly',(s,d)=>{s.get(actor+':'+event).onsuccess=e=>d(e.target.result?.value||{})})}
