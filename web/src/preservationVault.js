// Read-only, account-scoped export. Original stores are never upgraded, deleted or restored here.
export const STORES=[['workflow','student-safety-workflow-v1','owner'],['operations','student-safety-operations-v041','actor'],['risk','student-safety-risk-reviews-v043','actor'],['credential','student-safety-device-commands-v045','actor']]
const enc=new TextEncoder(),dec=new TextDecoder('utf-8',{fatal:true}),MAX=8*1024*1024
function fail(code){throw Object.assign(Error(code),{code})}
export async function hash(value){return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',typeof value==='string'?enc.encode(value):value)),b=>b.toString(16).padStart(2,'0')).join('')}
function secretFree(value,depth=0){
 if(depth>24)fail('invalid_archive')
 if(typeof value==='string'){
  if(/sd1\.[0-9a-f-]{36}\.[A-Za-z0-9_-]{43}|SSJOIN1:|-----BEGIN .*PRIVATE KEY-----|Bearer\s+\S+/i.test(value))fail('secret_detected')
  if(/^[\s]*[\[{]/.test(value)){let parsed;try{parsed=JSON.parse(value)}catch{}if(parsed)secretFree(parsed,depth+1)}
 }else if(value&&typeof value==='object')for(const [k,v] of Object.entries(value)){if(/^(?:token|password|csrf_token|secret_digest|authorization|api_key|private_key)$/i.test(k))fail('secret_detected');secretFree(v,depth+1)}
 return JSON.stringify(value)
}
function identity(actor){if(!Number.isSafeInteger(actor)||actor<=0)fail('invalid_actor')}
async function read(name){
 const names=await indexedDB.databases();if(!names.some(x=>x.name===name))return {requests:[],ordering:[]}
 const db=await new Promise((resolve,reject)=>{const q=indexedDB.open(name);q.onupgradeneeded=()=>{q.transaction.abort();reject(Error('store_changed'))};q.onerror=()=>reject(Error('storage_unavailable'));q.onblocked=()=>reject(Error('storage_blocked'));q.onsuccess=()=>resolve(q.result)})
 try{return await new Promise((resolve,reject)=>{if(!db.objectStoreNames.contains('requests'))return reject(Error('invalid_store'));const names=['requests',...(db.objectStoreNames.contains('ordering')?['ordering']:[])],t=db.transaction(names,'readonly'),value={ordering:[]};for(const n of names){const q=t.objectStore(n).getAll();q.onsuccess=()=>value[n]=q.result}t.oncomplete=()=>resolve(value);t.onabort=t.onerror=()=>reject(Error('storage_unavailable'))})}finally{db.close()}
}
async function capture(actor){
 identity(actor);const entries=[],usage=[];let unattributed=0
 for(const [kind,name,field] of STORES){const data=await read(name),mine=data.requests.filter(r=>r[field]===actor);unattributed+=data.requests.filter(r=>!Number.isSafeInteger(r[field])||r[field]<=0).length+data.ordering.filter(o=>!data.requests.some(r=>r.key===o.key)).length
  const oldCount=mine.filter(r=>Number.isFinite(r.createdAt)&&r.createdAt>0&&Date.now()-r.createdAt>=86400000).length
  usage.push({kind,totalCount:data.requests.length,ownCount:mine.length,bytes:enc.encode(JSON.stringify(data)).length,maxCount:64,accountMax:kind==='workflow'?null:16,warning:data.requests.length>=52||(kind!=='workflow'&&mine.length>=13),blocked:data.requests.length>=64||(kind!=='workflow'&&mine.length>=16),ordinaryBlocked:kind==='operations'&&(data.requests.length>=60||mine.length>=12),oldCount,unknownAge:mine.filter(r=>!Number.isFinite(r.createdAt)||r.createdAt<=0||r.createdAt>Date.now()+300000).length})
  for(const record of mine){if(typeof record.key!=='string'||typeof record.body!=='string'||typeof record.event!=='string')fail('corrupt_owned_record');secretFree(record);const ordering=data.ordering.filter(x=>x.key===record.key);secretFree(ordering);const bytes=JSON.stringify({record,ordering});entries.push({kind,record,ordering,digest:await hash(bytes)})}
 }
 const result={version:'preservation-snapshot-v046',actor,createdAt:new Date().toISOString(),entries,usage,unattributed};if(enc.encode(JSON.stringify(result)).length>MAX)fail('export_too_large');return result
}
export async function snapshot(actor){
 const first=await capture(actor),last=await capture(actor)
 // Across distinct IndexedDB databases there is no single atomic transaction.
 // Reject changes observed during collection rather than silently omit them.
 if(JSON.stringify(first.entries)!==JSON.stringify(last.entries)||first.unattributed!==last.unattributed)fail('snapshot_changed')
 return last
}
function b64(bytes){let s='';for(const b of bytes)s+=String.fromCharCode(b);return btoa(s)}
function unb64(s,max){if(typeof s!=='string'||s.length>max*2||!/^[A-Za-z0-9+/]*={0,2}$/.test(s))fail('invalid_archive');const bytes=Uint8Array.from(atob(s),c=>c.charCodeAt(0));if(bytes.length>max||b64(bytes)!==s)fail('invalid_archive');return bytes}
async function key(password,salt){if(typeof password!=='string'||password.length<12||password.length>256)fail('passphrase_length');const material=await crypto.subtle.importKey('raw',enc.encode(password),'PBKDF2',false,['deriveKey']);return crypto.subtle.deriveKey({name:'PBKDF2',salt,iterations:310000,hash:'SHA-256'},material,{name:'AES-GCM',length:256},false,['encrypt','decrypt'])}
const aad=enc.encode('student-safety-encrypted-preservation-v046')
export async function encrypt(snapshot,password){secretFree(snapshot);const salt=crypto.getRandomValues(new Uint8Array(16)),iv=crypto.getRandomValues(new Uint8Array(12)),plain=enc.encode(JSON.stringify(snapshot));if(plain.length>MAX)fail('export_too_large');const cipher=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:aad},await key(password,salt),plain));return JSON.stringify({format:'preservation-encrypted-v046',kdf:'PBKDF2-SHA256',iterations:310000,salt:b64(salt),iv:b64(iv),ciphertext:b64(cipher)})}
export async function verifyArchive(text,password,actor){
 identity(actor);if(typeof text!=='string'||enc.encode(text).length>MAX*2)fail('invalid_archive');let a;try{a=JSON.parse(text)}catch{fail('invalid_archive')}
 if(!a||Object.keys(a).sort().join(',')!=='ciphertext,format,iterations,iv,kdf,salt'||a.format!=='preservation-encrypted-v046'||a.kdf!=='PBKDF2-SHA256'||a.iterations!==310000)fail('invalid_archive')
 const salt=unb64(a.salt,16),iv=unb64(a.iv,12),cipher=unb64(a.ciphertext,MAX+16);if(salt.length!==16||iv.length!==12)fail('invalid_archive');let d;try{d=JSON.parse(dec.decode(await crypto.subtle.decrypt({name:'AES-GCM',iv,additionalData:aad},await key(password,salt),cipher)))}catch{fail('decryption_failed')}
 if(d?.version!=='preservation-snapshot-v046'||d.actor!==actor||!Array.isArray(d.entries)||d.entries.length>256)fail('archive_identity');secretFree(d);const seen=new Set()
 for(const x of d.entries){const spec=STORES.find(s=>s[0]===x.kind);if(!spec||!x.record||!Array.isArray(x.ordering)||typeof x.record.key!=='string'||typeof x.record.body!=='string'||typeof x.record.event!=='string'||x.record[spec[2]]!==actor||x.ordering.some(o=>o.key!==x.record.key))fail('invalid_entry');const id=x.kind+':'+x.record.key;if(seen.has(id))fail('duplicate_entry');seen.add(id);if(x.digest!==await hash(JSON.stringify({record:x.record,ordering:x.ordering})))fail('digest_mismatch')}
 return {snapshot:d,archiveDigest:await hash(text)}
}
export async function verifyCurrent(archive,password,actor){const result=await verifyArchive(archive,password,actor),current=await snapshot(actor);for(const row of current.entries){if(!result.snapshot.entries.some(x=>x.kind===row.kind&&x.record.key===row.record.key&&x.digest===row.digest))fail('snapshot_changed')}return {...result,current}}
export async function browserStorage(){
 let estimate=null,persisted=null,error=null
 try{estimate=await navigator.storage?.estimate();if(!Number.isFinite(estimate?.usage)||!Number.isFinite(estimate?.quota)||estimate.quota<=0)estimate=null}catch{error='estimate_unavailable'}
 try{persisted=typeof navigator.storage?.persisted==='function'?await navigator.storage.persisted():null}catch{error='persistence_unavailable'}
 return {usage:estimate?.usage??null,quota:estimate?.quota??null,persisted,error,warning:estimate?estimate.usage/estimate.quota>=.8:null}
}
