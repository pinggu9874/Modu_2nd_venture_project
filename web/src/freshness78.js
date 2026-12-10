// Server-provided measurement age + monotonic time since response receipt.
// Wall-clock changes and reconnects must never make an old observation fresh.
export function freshness78(row, elapsedMs, unavailable, thresholdSeconds) {
  const age=Number.isFinite(row.age_seconds)&&row.age_seconds>=0?row.age_seconds+Math.max(0,elapsedMs)/1000:null
  const unknown=unavailable||age===null||!row.observed_at||!Number.isFinite(Date.parse(row.observed_at))||row.clock_skew===true
  return {...row,age_seconds:age,freshness_unknown:unknown,stale:row.stale===true||unknown||age>thresholdSeconds,
    freshness_label:unknown?'현재 정보 확인 불가':row.stale===true||age>thresholdSeconds?'오래된 정보':'최근 측정',
    age_label:age===null?'경과 시간 미확인':Math.floor(age)+'초 전 측정'}
}
