// Metadata-only append log. No payload, passphrase, ciphertext or response token.
// Administrative closure is deliberately NOT implemented (user deferred it).
export const DB_NAME='student-safety-preservation-audit-v046'
const fields=['actor','archiveDigest','count','exportId','id','state','time','version']
function validate(r){if(!r||Object.keys(r).sort().join(',')!==fields.join(',')||r.version!==1||!Number.isSafeInteger(r.actor)||r.actor<=0||!Number.isSafeInteger(r.count)||r.count<0||r.count>256||!['prepared','file_verified'].includes(r.state)||!Number.isFinite(Date.parse(r.time))||![r.id,r.exportId].every(s=>typeof s==='string'&&/^[0-9a-f-]{36}$/.test(s))||!/^[0-9a-f]{64}$/.test(r.archiveDigest))throw Error('audit_corrupt');return r}
async function db(){return new Promise((resolve,reject)=>{const q=indexedDB.open(DB_NAME,1);q.onupgradeneeded=()=>q.result.createObjectStore('events',{keyPath:'id'});q.onsuccess=()=>resolve(q.result);q.onerror=q.onblocked=()=>reject(Error('audit_unavailable'))})}
async function tx(mode,run){const d=await db();try{return await new Promise((resolve,reject)=>{const t=d.transaction('events',mode,mode==='readwrite'?{durability:'strict'}:{});let result,error;run(t.objectStore('events'),v=>result=v,e=>{error=e;t.abort()});t.oncomplete=()=>resolve(result);t.onerror=t.onabort=()=>reject(error||Error('audit_unavailable'))})}finally{d.close()}}
export async function list(actor){return tx('readonly',(s,done)=>{const q=s.getAll();q.onsuccess=()=>{try{done(q.result.filter(r=>r.actor===actor).map(validate).sort((a,b)=>a.time.localeCompare(b.time)))}catch(e){done([{corrupt:true}])}}})}
export async function append({actor,exportId,archiveDigest,count,state}){
 const row=validate({version:1,id:crypto.randomUUID(),actor,exportId,archiveDigest,count,state,time:new Date().toISOString()})
 return tx('readwrite',(s,done,reject)=>{const q=s.getAll();q.onsuccess=()=>{try{
  const rows=q.result;rows.forEach(validate);const same=rows.filter(x=>x.actor===actor&&x.exportId===exportId)
  if(same.some(x=>x.archiveDigest!==archiveDigest||x.count!==count))throw Error('audit_binding')
  const existing=same.find(x=>x.state===state);if(existing){done(existing);return}
  if(state==='file_verified'&&!same.some(x=>x.state==='prepared'))throw Error('audit_binding')
  const pending=rows.filter(x=>x.state==='prepared'&&!rows.some(y=>y.actor===x.actor&&y.exportId===x.exportId&&y.state==='file_verified')).length
  // Reserve a confirmation slot for every prepared file, even across tabs.
  if(rows.length>=2048||(state==='prepared'&&rows.length+pending+2>2048))throw Error('audit_full')
  s.add(row);done(row)
 }catch(e){reject(e)}}})
}
