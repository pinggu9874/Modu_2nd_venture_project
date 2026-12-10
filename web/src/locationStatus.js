const koreanTime = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', month: 'numeric', day: 'numeric', hour: '2-digit',
  minute: '2-digit', second: '2-digit', hour12: false
})

export function measurementTime(value) {
  return value && Number.isFinite(Date.parse(value))
    ? koreanTime.format(new Date(value)) + ' (한국 시간)' : '시각 미확인'
}

export function withFreshness(point, elapsed, unavailable) {
  const age = Number.isFinite(point.age_seconds) ? point.age_seconds + elapsed : null
  return {...point, age_seconds: age, freshness_unknown: unavailable || age === null, stale: point.stale || unavailable || age === null || age > 30}
}

export function uncertainPosition(point) {
  const accuracy = point.position?.accuracy_m
  return point.collecting && (point.stale || !Number.isFinite(accuracy) || accuracy > 100)
}


export function locationMetadata(point) {
  const accuracy = point.position?.accuracy_m
  return '출처 '+point.source_id+' · 마지막 측정 '+measurementTime(point.observed_at)+' · 오차 '+(Number.isFinite(accuracy) ? '±'+accuracy+'m' : '미확인')
}

export function noticePositions(points) {
  return new Map(points.flatMap(p => ['outside_candidate','location_stale'].map(kind => ['rule:'+p.source_id+':'+kind,p])))
}
