import assert from 'node:assert/strict'
import fs from 'node:fs'
import {readSosFeed,mergeRevisions,reconcileOpenCases,snapshotCursor} from '../src/sosFeed76.js'
const checks=[]
async function check(name,fn){await fn();checks.push({name,pass:true})}
const event='synthetic-event'
const row=(n,extra={})=>({id:'case-'+n,event_id:event,origin:'student_sos',sequence_cursor:String(n),revision:1,state:'open',...extra})
const page=(rows,next,more=false)=>({event_id:event,role:'teacher',results:rows,next_cursor:String(next),has_more:more})
let error
try {
 await check('250 rows paginate with no omission and exact forward cursor',async()=>{
  const committed=[]
  const result=await readSosFeed(async at=>{const start=Number(at)+1,end=Math.min(start+99,250);return page(Array.from({length:end-start+1},(_,i)=>row(start+i)),end,end<250)},'0',event,(rows)=>committed.push(...rows))
  assert.equal(committed.length,250);assert.equal(new Set(committed.map(r=>r.id)).size,250);assert.deepEqual(result,{cursor:'250',complete:true})
 })
 await check('failed page retains last durable UI cursor for retry',async()=>{
  let cursor='0'
  await assert.rejects(readSosFeed(async at=>{if(at==='1')throw Error('offline');return page([row(1)],1,true)},'0',event,(_,n)=>{cursor=n}))
  assert.equal(cursor,'1')
  assert.deepEqual(await readSosFeed(async()=>page([row(2)],2),'1',event,()=>{}),{cursor:'2',complete:true})
 })
 await check('scope invalidation never commits subsequent pages',async()=>{
  let calls=0
  const result=await readSosFeed(async()=>{calls++;return page([row(1)],1,true)},'0',event,()=>false)
  assert.equal(calls,1);assert.equal(result.cursor,'0')
 })
 await check('malformed, cross-event and reverse pages do not commit',async()=>{
  for(const invalid of [page([row(1,{event_id:'other'})],1),page([row(2),row(1)],2),page([],0,true),page([row(1,{origin:'teacher_call'})],1),page([row(1)],'9223372036854775808')]){
   let committed=false
   await assert.rejects(readSosFeed(async()=>invalid,'0',event,()=>{committed=true}))
   assert.equal(committed,false)
  }
 })
 await check('large integer cursor crosses JS precision boundary losslessly',async()=>{
  const next='9007199254740993'
  assert.equal((await readSosFeed(async()=>page([row(next)],next),'9007199254740992',event,()=>{})).cursor,next)
 })
 await check('bounded pump resumes next tick without skipping the eleventh page',async()=>{
  let latest='0',seen=[]
  const get=async at=>page([row(BigInt(at)+1n)],String(BigInt(at)+1n),BigInt(at)<11n)
  const first=await readSosFeed(get,'0',event,(rows,n)=>{seen.push(...rows);latest=n})
  assert.equal(first.complete,false);assert.equal(latest,'10')
  await readSosFeed(get,latest,event,rows=>seen.push(...rows))
  assert.equal(seen.length,12);assert.equal(new Set(seen.map(r=>r.id)).size,12)
 })
 await check('out-of-order snapshots cannot regress case revision or resurrect resolved state',async()=>{
  const latest=row(1,{revision:5,state:'resolved'})
  assert.equal(mergeRevisions([row(1)], [latest])[0].state,'resolved')
  assert.equal(mergeRevisions([latest], [row(1)])[0].revision,5)
  assert.equal(mergeRevisions([latest,row(1)], [])[0].revision,5)
 })
 await check('complete backfill removes old absent cases but preserves concurrent arrivals and revisions',async()=>{
  const live=[row(1),row(2,{revision:3,state:'acknowledged'}),row(101)]
  const result=reconcileOpenCases([row(2)],{rows:[row(2)],complete:true},live,100)
  assert.deepEqual(result.map(c=>c.id),['case-2','case-101'])
  assert.equal(result[0].revision,3)
  assert.equal(reconcileOpenCases([],{rows:[],complete:false},live,100).length,3)
 })

 await check('snapshot exact bigint highwater resumes without rounding',async()=>{
  const wire=JSON.parse('{"event_revision":9007199254740995,"event_revision_cursor":"9007199254740995"}')
  const cursor=snapshotCursor(wire)
  assert.equal(cursor,'9007199254740995')
  let seen=[]
  await readSosFeed(async at=>{assert.equal(at,cursor);return page([row('9007199254740996')],'9007199254740996')},cursor,event,rows=>seen.push(...rows))
  assert.equal(seen.length,1)
  assert.equal(reconcileOpenCases([],{rows:[],complete:true},seen,cursor).length,1)
 })
 await check('snapshot old safe numbers supported and unsafe numbers fail closed',async()=>{
  assert.equal(snapshotCursor({event_revision:0}),'0')
  assert.equal(snapshotCursor({event_revision:Number.MAX_SAFE_INTEGER}),'9007199254740991')
  for(const value of [9007199254740996,-1,1.1,NaN,null,'12'])assert.throws(()=>snapshotCursor({event_revision:value}))
 })
 await check('snapshot malformed explicit string never downgrades to numeric fallback',async()=>{
  for(const value of [null,12,'','-1','1.1','１','9223372036854775808'])assert.throws(()=>snapshotCursor({event_revision_cursor:value,event_revision:0}))
  assert.equal(snapshotCursor({event_revision_cursor:'9223372036854775807'}),'9223372036854775807')
 })
}catch(e){error=e.stack;process.exitCode=1}
const report={checks,success:!error,error}
if(process.argv[2])fs.writeFileSync(process.argv[2],JSON.stringify(report,null,2),{flag:'wx'})
console.log(JSON.stringify(report))
