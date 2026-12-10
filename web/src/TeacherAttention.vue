<script setup>
import { computed, ref, watch } from 'vue'
import UncertainLocations from './UncertainLocations.vue'
import { locationMetadata, noticePositions, uncertainPosition, withFreshness } from './locationStatus.js'
import { accountFetch } from './accountBoundary.js'

const props = defineProps({ eventId: String, eventName: String, closed: Boolean, owner: Number, online: Boolean, cases: Array, members: Array })
const emit = defineEmits(['prepare-call', 'open-case'])
const notices = ref([])
const targets = ref([])
const locations = ref([])
const problem = ref('')
const checked = ref(null)
const clock = ref(Date.now())
const currentLocations = computed(() => {
  const elapsed = checked.value ? Math.max(0,(clock.value-checked.value.getTime())/1000) : 0
  return locations.value.map(p => withFreshness(p,elapsed,!props.online))
})
const uncertain = computed(() => props.closed ? [] : currentLocations.value.filter(uncertainPosition))
const uncertainIds = computed(() => new Set(uncertain.value.flatMap(p => [
  'rule:'+p.source_id+':location_stale', 'rule:'+p.source_id+':outside_candidate'
])))
const icons = { safety_case: '!', response_timeout: '◷', outside_candidate: '△', location_stale: '◷', battery: '▣' }
const openCases = computed(() => new Map((props.cases || []).map(c => [c.id, c])))
const ordered = computed(() => notices.value.filter(n => n.kind in icons && !uncertainIds.value.has(n.id)).map(n => {
  const c = openCases.value.get(n.case_id)
  return { ...n, weight: n.priority * 10 + (c && !c.teacher_ack_at ? 1 : 0) }
}).sort((a,b) => b.weight - a.weight))
const callable = computed(() => new Set((props.members || []).map(m=>m.id)))
const waiting = computed(() => props.closed ? [] : targets.value.filter(t => ['expected','late'].includes(t.disposition) && !t.acknowledged_at && !t.confirmed_at))
const locationNotice = computed(() => noticePositions(currentLocations.value))

watch(() => [props.eventId, props.owner, props.online], ([id, owner, online], _, cleanup) => {
  notices.value = []; targets.value = []; locations.value = []; checked.value = null; problem.value = ''
  if (!id || !online) return
  let stopped = false, timer
  const controller = new AbortController()
  const tick=setInterval(()=>{clock.value=Date.now()},1000)
  cleanup(() => { clearInterval(tick); stopped = true; controller.abort(); clearTimeout(timer) })
  async function read(url) {
    const response = await accountFetch(url, { headers: { 'X-Workflow-Actor': String(owner) }, signal: AbortSignal.any([controller.signal, AbortSignal.timeout(6000)]), cache: 'no-store' })
    if (!response.ok) throw Error('조회 실패')
    return response.json()
  }
  async function refresh() {
    const [field, gather] = await Promise.allSettled([read('/api/field/events/'+id+'/snapshot/'), read('/api/gather/events/'+id+'/')])
    if (stopped) return
    notices.value = field.value?.notices || []
    locations.value = [...(field.value?.locations || []), ...(field.value?.student_locations || [])]
    targets.value = gather.value?.round?.status === 'open' ? gather.value.round.targets : []
    problem.value = [field.status==='rejected' && '현장 알림', gather.status==='rejected' && '집합 명단'].filter(Boolean).join('·')
    checked.value = new Date()
    timer = setTimeout(refresh, 5000)
  }
  refresh()
}, { immediate: true })
</script>
<template>
<section class="attention" aria-label="지금 확인해야 할 학생">
  <p class="eyebrow">{{eventName || '현장 확인'}}</p><h2>지금 확인해야 할 학생</h2>
  <p v-if="!online" role="status">연결이 끊겨 현재 목록을 확인할 수 없습니다.</p>
  <p v-else-if="!checked">현장 알림과 집합 명단을 확인하고 있습니다.</p>
  <p v-if="problem" role="status">{{ problem }}을 불러오지 못했습니다.</p>
  <ul>
    <li v-for="n in ordered.filter(n=>n.priority>=2)" :key="n.id"><span><b aria-hidden="true" :class="{urgent:n.priority===3}">{{ n.kind==='safety_case' && n.priority<3 ? '?' : icons[n.kind] }}</b> {{ n.text }}</span><button v-if="openCases.has(n.case_id)" @click="emit('open-case',n.case_id)">사건 보기</button></li>
    <li v-for="t in waiting" :key="t.id"><span><b aria-hidden="true">◷</b> {{t.display_name}} · 집합 미응답</span><button v-if="callable.has(t.member_id)" :aria-label="t.display_name+' 호출 준비'" @click="emit('prepare-call', t.member_id)">호출 준비</button></li>
    <li v-for="n in ordered.filter(n=>n.priority<2)" :key="n.id"><span><b aria-hidden="true" :class="{urgent:n.priority===3}">{{ n.kind==='safety_case' && n.priority<3 ? '?' : icons[n.kind] }}</b> {{ n.text }}</span>
      <strong v-if="n.kind==='outside_candidate'" class="candidate-tag">△ 이탈 후보</strong>
      <small v-if="locationNotice.has(n.id)">{{locationMetadata(locationNotice.get(n.id))}}</small>
    </li>
  </ul>
  <UncertainLocations :points="uncertain"/>
  <p v-if="checked && !problem && !ordered.length && !waiting.length && !uncertain.length">현재 표시할 항목이 없습니다. 학생의 안전은 현장에서 확인해 주세요.</p>
</section>
</template>
<style scoped>
.attention{border:1px solid #9fb6ae;border-top:5px solid #165748;background:#fff;border-radius:16px;padding:clamp(16px,3vw,28px);margin:16px 0;color:#18362f}
.attention h2{font-size:clamp(22px,3vw,30px);margin:4px 0 16px}.attention ul{list-style:none;padding:0;margin:0}.attention li{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px;border-top:1px solid #d2ded9;padding:10px 0}.attention b{display:inline-grid;place-items:center;min-width:1.65em;height:1.65em;border-radius:8px;background:#fbedd7;color:#754008}.attention b.urgent{background:#fce5e9;color:#912c36}.attention small{color:#40584f;overflow-wrap:anywhere}.attention button{border:1px solid #487467;color:#174b3f;background:#f3f8f6;border-radius:8px;padding:8px 14px;font:inherit}
</style>
