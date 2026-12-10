// Cursor backfill is bounded; an incomplete read is visible and does not erase known cases.
export async function unresolvedCases(fetchPage, initial, limit=10) {
  const rows=new Map(initial.filter(c=>c.state!=='resolved').map(c=>[c.id,c]))
  let cursor=null, complete=false
  for(let page=0;page<limit;page++){
    const data=await fetchPage(cursor)
    if(!Array.isArray(data.results))throw Error('invalid_case_page')
    for(const c of data.results)rows.set(c.id,c)
    if(!data.has_more){complete=true;break}
    const next=data.next_cursor
    if(!Number.isSafeInteger(next)||next<=0||(cursor!==null&&next>=cursor))throw Error('invalid_case_cursor')
    cursor=next
  }
  return {rows:[...rows.values()],complete}
}
export function unionCases(primary, secondary){
  const seen=new Set(primary.map(c=>c.id))
  return [...primary,...secondary.filter(c=>!seen.has(c.id))]
}
