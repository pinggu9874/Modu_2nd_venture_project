import {accountFetch} from './accountBoundary.js'
import {canonical, digest} from './fieldOutbox.js'

const DB = 'student-safety-work-v070'

function packetMeta(row, receipt) {
  const p=receipt?.proof
  const verified=receipt?.digest===row.digest && p?.request_id===row.request_id &&
    p.share_id===row.share && /^[a-f0-9]{64}$/.test(p.wire_sha256) &&
    ['accepted','quarantined'].includes(p.disposition)
  return {key:row.key,actor:row.actor,event:row.event,share:row.share,request_id:row.request_id,
    digest:row.digest,created:row.created,state:verified?'confirmed':receipt?'suspect':'pending',
    disposition:verified?p.disposition:null,wire_sha256:verified?p.wire_sha256:null}
}

function database() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB, 2)
    req.onupgradeneeded = () => {
      const db=req.result
      for(const name of ['commands','receipts','packets','packetReceipts','keys','drafts','packetIndex','proofRepairs'])
        if(!db.objectStoreNames.contains(name))db.createObjectStore(name,{keyPath:'key'})
      const tx=req.transaction
      tx.objectStore('packets').openCursor().onsuccess=e=>{
        const c=e.target.result
        if(!c)return
        const row=c.value
        tx.objectStore('packetReceipts').get(row.key).onsuccess=found=>{
          tx.objectStore('packetIndex').put(packetMeta(row,found.target.result))
          c.continue()
        }
      }
    }
    req.onsuccess = () => resolve(req.result)
    req.onerror = req.onblocked = () => reject(Error('local_storage_unavailable'))
  })
}

async function access(name, mode, operation) {
  const db = await database()
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(name, mode)
      let result
      tx.oncomplete = () => resolve(result)
      tx.onerror = tx.onabort = () => reject(Error('local_storage_failed'))
      operation(tx.objectStore(name), value => { result = value })
    })
  } finally { db.close() }
}

const all = name => access(name, 'readonly', (s, done) => { s.getAll().onsuccess = e => done(e.target.result) })
const get = (name, key) => access(name, 'readonly', (s, done) => { s.get(key).onsuccess = e => done(e.target.result) })
async function addExact(name, row) {
  return access(name, 'readwrite', (s, done) => {
    const req = s.get(row.key)
    req.onsuccess = () => {
      if (req.result) {
        if (req.result.digest !== row.digest || (name === 'commands' &&
            (req.result.actor !== row.actor || req.result.event !== row.event || req.result.channel !== row.channel))) { s.transaction.abort(); return }
        done(req.result)
      } else { s.add(row); done(row) }
    }
  })
}

export async function request(url, actor, csrf, body) {
  const response = await accountFetch(url, {credentials: 'same-origin', cache: 'no-store',
    signal: AbortSignal.timeout(10000), method: body ? 'POST' : 'GET',
    headers: {'Content-Type': 'application/json', 'X-Workflow-Actor': String(actor), 'X-CSRFToken': csrf},
    ...(body ? {body: JSON.stringify(body)} : {})})
  const data = await response.json().catch(()=>({}))
  if (!response.ok) {
    const error=Error(data.code || data.detail || ('http_' + response.status))
    error.status=response.status
    throw error
  }
  return data
}

export async function queue(actor, event, channel, command) {
  if (!Number.isSafeInteger(actor) || actor < 1 || !['commands', 'share-commands'].includes(channel))
    throw Error('invalid_scope')
  const row = {key: actor + ':' + command.request_id, actor, event, channel,
    command: structuredClone(command), digest: await digest(command), created: Date.now()}
  return addExact('commands', row)
}

async function wireHash(value) {
  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(value)))
  return Array.from(new Uint8Array(bytes), n => n.toString(16).padStart(2, '0')).join('')
}

export async function submit(row, csrf, recovery = false) {
  if (await digest(row.command) !== row.digest) throw Error('local_digest_changed')
  const result = await request('/api/work/events/' + row.event + '/' + (recovery ? 'recovery' : row.channel) + '/',
    row.actor, csrf, row.command)
  if (result.actor_id !== row.actor || result.event_id !== row.event ||
      result.request_id !== row.command.request_id || result.command_digest !== row.digest ||
      result.wire_sha256 !== await wireHash(row.command)) throw Error('invalid_receipt')
  if (result.state === 'not_recorded') return result
  if (!result.result) throw Error('missing_committed_result')
  await addExact('receipts', {key: row.key, digest: row.digest, proof: result})
  return result
}

export async function commands(actor, event) {
  const receipts = await all('receipts')
  return (await all('commands')).filter(r => r.actor === actor && r.event === event)
    .map(r => ({...r, confirmed: receipts.some(p => p.key === r.key && p.digest === r.digest)}))
}

export async function saveDraft(actor, event, draft) {
  return access('drafts', 'readwrite', (s, done) => {
    s.put({key: actor + ':' + event, value: JSON.parse(JSON.stringify(draft))}); done(true)
  })
}
export async function loadDraft(actor, event) { return (await get('drafts', actor + ':' + event))?.value }

async function encryptionKey(scope) {
  const existing = await get('keys', scope)
  if (existing) return existing.value
  const key = await crypto.subtle.generateKey({name: 'AES-GCM', length: 256}, false, ['encrypt', 'decrypt'])
  // Serialize first writer and reuse its non-exportable CryptoKey across tabs.
  return access('keys', 'readwrite', (s, done) => {
    s.get(scope).onsuccess = e => {
      if (e.target.result) done(e.target.result.value)
      else { s.add({key: scope, value: key}); done(key) }
    }
  })
}

export async function preservePacket(actor,event,share,packet) {
  const [saved]=await preservePackets(actor,event,share,[packet])
  return saved
}

export async function preservePackets(actor,event,share,packets) {
  if(!packets.length||packets.length>16||new Set(packets.map(p=>p.request_id)).size!==packets.length)
    throw Error('invalid_local_batch')
  const scope=actor+':'+event+':'+share
  const encoder=new TextEncoder()
  const wires=packets.map(packet=>encoder.encode(JSON.stringify(packet)))
  const bytes=wires.reduce((n,b)=>n+b.length,0)
  const usage=await navigator.storage?.estimate?.()
  if(usage && usage.quota-usage.usage < bytes*3+1024*1024)throw Error('storage_full_preserve_existing')
  const secret=await encryptionKey(scope)
  const rows=await Promise.all(packets.map(async (packet,i)=>{
    const key=scope+':'+packet.request_id
    const iv=crypto.getRandomValues(new Uint8Array(12))
    const encrypted=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:encoder.encode(key)},secret,wires[i])
    return {key,scope,actor,event,share,iv,encrypted,digest:await digest(packet),
      request_id:packet.request_id,created:Date.now()}
  }))
  const db=await database()
  try{
    return await new Promise((resolve,reject)=>{
      const tx=db.transaction(['packets','packetIndex'],'readwrite')
      const bodies=tx.objectStore('packets'),index=tx.objectStore('packetIndex')
      const saved=[...rows]
      tx.oncomplete=()=>resolve(saved)
      tx.onerror=tx.onabort=()=>reject(Error('packet_write_failed'))
      rows.forEach((row,i)=>{
        bodies.get(row.key).onsuccess=e=>{
          const old=e.target.result
          if(old){if(old.digest!==row.digest){tx.abort();return}saved[i]=old;return}
          bodies.add(row);index.add(packetMeta(row,null))
        }
      })
    })
  }finally{db.close()}
}

async function unpack(row) {
  const existing = await get('keys', row.scope)
  if (!existing) throw Error('encryption_key_missing_preserve')
  const plain = await crypto.subtle.decrypt({name: 'AES-GCM', iv: row.iv,
    additionalData: new TextEncoder().encode(row.key)}, existing.value, row.encrypted)
  const body = JSON.parse(new TextDecoder().decode(plain))
  if (await digest(body) !== row.digest) throw Error('packet_digest_mismatch')
  return body
}

function scopeRange(actor,event,share) {
  const prefix = actor + ':' + event + ':' + (share ? share + ':' : '')
  return IDBKeyRange.bound(prefix,prefix+'\uffff')
}

function scopedMetadata(actor,event,share) {
  return access('packetIndex','readonly',(s,done)=>{
    s.getAll(scopeRange(actor,event,share)).onsuccess=e=>done(e.target.result)
  })
}

export async function packetStatus(actor,event,share=null) {
  const rows=await scopedMetadata(actor,event,share)
  return {total:rows.length,pending:rows.filter(r=>r.state!=='confirmed'),
    suspect:rows.filter(r=>r.state==='suspect').length}
}

async function updatePacket(row,proof,reason) {
  const db=await database()
  try {
    await new Promise((resolve,reject)=>{
      const tx=db.transaction(['packetIndex','packetReceipts','proofRepairs'],'readwrite')
      tx.oncomplete=resolve
      tx.onerror=tx.onabort=()=>reject(Error('receipt_write_failed'))
      const index=tx.objectStore('packetIndex')
      index.get(row.key).onsuccess=e=>{
        const meta=e.target.result
        if(!meta||meta.digest!==row.digest){tx.abort();return}
        if(meta.state==='confirmed')return
        if(!proof){index.put({...meta,state:'suspect',reason});return}
        const receipts=tx.objectStore('packetReceipts')
        receipts.get(row.key).onsuccess=ev=>{
          const old=ev.target.result
          const saved={key:row.key,digest:row.digest,proof}
          if(!old)receipts.add(saved)
          else if(old.digest!==row.digest||old.proof?.wire_sha256!==proof.wire_sha256)
            tx.objectStore('proofRepairs').add({...saved,key:row.key+':'+crypto.randomUUID()})
          index.put({...meta,state:'confirmed',reason:'',wire_sha256:proof.wire_sha256,disposition:proof.disposition})
        }
      }
    })
  }finally{db.close()}
}

async function accept(row,body,proof) {
  if(proof?.request_id!==row.request_id||proof.share_id!==row.share||
    !/^[a-f0-9]{64}$/.test(proof.digest)||proof.wire_sha256!==await wireHash(body)||
    !['accepted','quarantined'].includes(proof.disposition)){
    await updatePacket(row,null,'server_receipt_mismatch')
    return false
  }
  await updatePacket(row,proof)
  return true
}

const singleOnly=new Set()
export async function sendPending(actor,event,csrf,share=null,retrySuspect=false) {
  const status=await packetStatus(actor,event,share)
  const selection=status.pending.filter(r=>r.state!=='suspect'||retrySuspect)
    .sort((a,b)=>a.created-b.created).slice(0,32)
  const ready=[]
  for(const meta of selection){
    try{
      const row=await get('packets',meta.key)
      if(!row||row.digest!==meta.digest)throw Error('packet_digest_mismatch')
      const body=await unpack(row)
      ready.push({row:meta,body,wire:JSON.stringify(body)})
    }catch{await updatePacket(meta,null,'local_original_unverified')}
  }
  let sent=0
  for(let i=0;i<ready.length;){
    const first=ready[i]
    const url='/api/work/events/'+event+'/shares/'+first.row.share
    const group=[first]
    let bytes=new TextEncoder().encode(JSON.stringify({packets:[first.wire]})).length
    if(first.body.kind==='audio'&&!singleOnly.has(url)){
      for(let j=i+1;j<ready.length&&group.length<16;j++){
        const next=ready[j]
        if(next.body.kind!=='audio'||next.row.share!==first.row.share)break
        const extra=new TextEncoder().encode(JSON.stringify(next.wire)).length+1
        if(bytes+extra>256*1024)break
        group.push(next);bytes+=extra
      }
    }
    if(group.length>1){
      const envelope={packets:group.map(x=>x.wire)}
      let ack
      try{ack=await request(url+'/samples-batch/',actor,csrf,envelope)}
      catch(error){
        if([404,405,415].includes(error.status)){singleOnly.add(url);continue}
        throw error
      }
      if(ack.version!==2||ack.wire_sha256!==await wireHash(envelope)||
         !Array.isArray(ack.receipts)||ack.receipts.length!==group.length)throw Error('batch_unconfirmed')
      const proofs=new Map(ack.receipts.map(p=>[p.request_id,p]))
      if(proofs.size!==group.length||group.some(x=>!proofs.has(x.row.request_id)))throw Error('batch_unconfirmed')
      for(const {row,body} of group){
        const p=proofs.get(row.request_id)
        if(p.status==='received')sent+=Number(await accept(row,body,p))
        else if(['request_reused','sequence_reused','original_wire_mismatch','stored_body_unverified'].includes(p.code))
          await updatePacket(row,null,'server_conflict')
      }
    }else{
      let proof
      try{proof=await request(url+'/samples/',actor,csrf,first.body)}
      catch(e){
        if(e.status!==409||!['request_reused','sequence_reused','original_wire_mismatch','stored_body_unverified'].includes(e.message))throw e
        await updatePacket(first.row,null,'server_conflict')
      }
      if(proof)sent+=Number(await accept(first.row,first.body,proof))
    }
    i+=group.length
  }
  return sent
}

export async function exportPreserved(actor,event) {
  const [local,packets]=await Promise.all([commands(actor,event),scopedMetadata(actor,event,null)])
  return {version:2,content:'reconciliation_metadata',actor,event,
    commands:local.map(r=>({request_id:r.command.request_id,channel:r.channel,digest:r.digest,confirmed:r.confirmed})),
    packets:packets.map(p=>({request_id:p.request_id,share:p.share,digest:p.digest,
      disposition:p.state==='confirmed'?p.disposition:'unconfirmed',
      wire_sha256:p.state==='confirmed'?p.wire_sha256:null,state:p.state}))}
}

