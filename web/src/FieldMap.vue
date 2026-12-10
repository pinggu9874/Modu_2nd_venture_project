<script setup>
import {computed} from 'vue'
import {measurementTime} from './locationStatus.js'
const props=defineProps({locations:Array,zone:Object})
function ageText(seconds) {
  if (!Number.isFinite(seconds)) return '측정 경과 미확인'
  if (seconds < 60) return Math.floor(seconds)+'초 전 측정'
  if (seconds < 3600) return Math.floor(seconds/60)+'분 전 측정'
  if (seconds < 86400) return Math.floor(seconds/3600)+'시간 전 측정'
  return Math.floor(seconds/86400)+'일 전 측정'
}
const earth=6371008.8
const radians=x=>x*Math.PI/180
const wrap=x=>((x+540)%360)-180
const plot=computed(()=>{
  const valid=(props.locations||[]).filter(p=>p.position&&Number.isFinite(p.position.lat)&&Number.isFinite(p.position.lon))
  if(!valid.length&&!props.zone)return {points:[],radius:0,scale:1}
  const center=props.zone||valid[0].position
  const projected=valid.map(p=>({...p,east:earth*radians(wrap(p.position.lon-center.lon))*Math.cos(radians(center.lat)),
    north:earth*radians(p.position.lat-center.lat)}))
  const extent=Math.max(100,props.zone?.radius_m||0,...projected.flatMap(p=>[
    Math.abs(p.east)+Math.min(p.position.accuracy_m,100000),
    Math.abs(p.north)+Math.min(p.position.accuracy_m,100000)]))
  const scale=150/extent
  return {center,scale,extent,points:projected.map(p=>({...p,x:200+p.east*scale,y:180-p.north*scale,
    accuracy:Math.max(1,p.position.accuracy_m*scale)})),radius:(props.zone?.radius_m||0)*scale}
})
const scaleLabel=computed(()=>plot.value.extent>=1000?(plot.value.extent/1000).toFixed(1)+' km':Math.round(plot.value.extent)+' m')
</script>
<template>
<figure class="location-map">
  <svg viewBox="0 0 400 380" role="img" aria-label="북쪽을 위로 표시한 위치·오차·활동 경계도">
    <rect width="400" height="380" fill="#f2f6fb"/>
    <g stroke="#d8e2ee"><path d="M50 30V330M125 30V330M200 30V330M275 30V330M350 30V330M50 30H350M50 105H350M50 180H350M50 255H350M50 330H350"/></g>
    <circle v-if="plot.radius" cx="200" cy="180" :r="plot.radius" fill="#b9d3f133" stroke="#2d66a4" stroke-dasharray="6 4"/>
    <g v-for="p in plot.points" :key="p.source_id" :data-packet-id="p.packet_id" :data-measured-at="p.observed_at">
      <circle :cx="p.x" :cy="p.y" :r="p.accuracy" fill="#3c71b620" :stroke="p.stale?'#9a6d46':'#326bb2'"/>
      <circle :cx="p.x" :cy="p.y" r="5" :fill="p.stale?'#9a6d46':p.member_id?'#167a5d':'#326bb2'"/>
      <text :x="p.x+8" :y="p.y-8" font-size="11">{{p.label}}{{p.stale?' · 오래됨':''}}</text>
    </g>
    <text x="20" y="22" font-size="12">↑ 북</text>
    <path d="M200 350H350M200 346V354M350 346V354" stroke="#345"/>
    <text x="245" y="369" font-size="11">{{scaleLabel}}</text>
  </svg>
  <figcaption>좌표 기반 현황도 · 원은 GPS 정확도 범위, 점선은 행사 경계입니다. 도로·지형 배경은 표시하지 않습니다.</figcaption>
  <p v-if="plot.center">기준 좌표 {{plot.center.lat.toFixed(5)}}, {{plot.center.lon.toFixed(5)}}</p>
  <ul class="position-list" aria-label="위치 측정 목록"><li v-for="p in locations" :key="p.source_id">
    <strong>{{p.label}}</strong> <span>{{p.stale?'◷ 오래됨/미확인':'● 최근 측정'}} · {{ageText(p.age_seconds)}}</span>
    <p>출처 {{p.source_id}} · 측정 {{measurementTime(p.observed_at)}}</p>
    <p>{{p.position ? p.position.lat+', '+p.position.lon+' · 오차 ±'+p.position.accuracy_m+'m' : '위치·오차 미확인'}}{{p.position?.accuracy_m>100?' · 오차가 커서 경계 판단 보류':''}}</p>
  </li></ul>
  <p v-if="!plot.points.length">표시할 측정 위치가 없습니다.</p>
</figure>
</template>
<style scoped>.location-map{margin:0}.position-list{padding:0;list-style:none}.position-list li{padding:12px 0;border-bottom:1px solid #ccd8d2;overflow-wrap:anywhere}.position-list p{margin:4px 0}.location-map figcaption{font-size:14px;color:#40584f}svg{width:100%;max-height:420px}p{font-size:13px;color:#52657a}</style>
