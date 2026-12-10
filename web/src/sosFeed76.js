// A failed page never advances the caller's cursor. Callers bind one pump to one actor/event.
export async function readSosFeed(fetchPage, cursor, event, commit, limit=10) {
  let at=cursor
  for(let i=0;i<limit;i++) {
    const data=await fetchPage(at)
    if(data.event_id!==event||data.role!=='teacher'||!Array.isArray(data.results)||typeof data.has_more!=='boolean')throw Error('invalid_sos_feed')
    const next=data.next_cursor
    if(typeof next!=='string'||!/^\d{1,19}$/.test(next)||BigInt(next)<BigInt(at)||BigInt(next)>9223372036854775807n)throw Error('invalid_sos_cursor')
    let last=BigInt(at)
    for(const c of data.results) {
      if(typeof c.sequence_cursor!=='string'||!/^\d{1,19}$/.test(c.sequence_cursor)||BigInt(c.sequence_cursor)<=last||BigInt(c.sequence_cursor)>BigInt(next)||c.event_id!==event||c.origin!=='student_sos'||typeof c.id!=='string'||!Number.isInteger(c.revision)||c.revision<1)throw Error('invalid_sos_row')
      last=BigInt(c.sequence_cursor)
    }
    if((data.results.length&&last!==BigInt(next))||(!data.results.length&&BigInt(next)!==BigInt(at))||(data.has_more&&BigInt(next)===BigInt(at)))throw Error('nonprogress_sos_cursor')
    if(commit(data.results,next)===false)return {cursor:at,complete:false}
    at=next
    if(!data.has_more)return {cursor:at,complete:true}
  }
  return {cursor:at,complete:false}
}

export function mergeRevisions(primary, secondary) {
  const result=new Map()
  for(const c of [...primary,...secondary]){const old=result.get(c.id);if(!old||c.revision>old.revision)result.set(c.id,c)}
  return [...result.values()]
}

export function reconcileOpenCases(snapshotRows, backfill, live, watermark) {
  const authoritative=[...backfill.rows,...snapshotRows]
  const known=new Set(authoritative.map(c=>c.id))
  // Complete open-case traversal retires old cards absent from the server, while
  // retaining new arrivals received after the snapshot's committed watermark.
  const retained=live.filter(c=>!backfill.complete||known.has(c.id)||BigInt(c.sequence_cursor??c.sequence)>BigInt(watermark))
  return mergeRevisions(authoritative,retained).filter(c=>c.state!=='resolved')
}

// JSON numbers cannot represent every PostgreSQL bigint. Old servers remain supported
// only when their numeric watermark is exact; malformed new fields never downgrade.
export function snapshotCursor(snapshot) {
  if(Object.prototype.hasOwnProperty.call(snapshot,'event_revision_cursor')) {
    const value=snapshot.event_revision_cursor
    if(typeof value!=='string'||!/^\d{1,19}$/.test(value)||BigInt(value)>9223372036854775807n)throw Error('invalid_event_revision')
    return value
  }
  if(!Number.isSafeInteger(snapshot.event_revision)||snapshot.event_revision<0)throw Error('invalid_event_revision')
  return String(snapshot.event_revision)
}
