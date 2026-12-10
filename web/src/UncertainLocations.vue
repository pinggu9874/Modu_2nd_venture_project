<script setup>
import { locationMetadata } from './locationStatus.js'
defineProps({ points: { type: Array, required: true } })
</script>
<template>
<section v-if="points.length" class="uncertain-locations" aria-label="위치 불확실">
  <h3><span aria-hidden="true">◷</span> 위치 불확실</h3>
  <ul><li v-for="p in points" :key="p.source_id">
    <strong>{{p.label}}</strong>
    <span>{{p.observed_at ? (p.freshness_unknown ? '현재 상태 미확인' : p.stale ? '오래된 측정' : '측정 오차 확인 필요') : '측정 기록 없음'}}</span>
    <small>{{locationMetadata(p)}}</small>
    <slot name="action" :point="p"/>
  </li></ul>
</section>
</template>
<style scoped>
.uncertain-locations{margin-top:16px}.uncertain-locations h3{font-size:17px;color:#754008}
.uncertain-locations ul{list-style:none;padding:0}.uncertain-locations li{display:flex;flex-wrap:wrap;gap:8px;padding:12px 0;border-top:1px solid #d2ded9}
.uncertain-locations small{flex-basis:100%;overflow-wrap:anywhere;color:#40584f}
</style>
