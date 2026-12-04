<script setup lang="ts">
// Meta API usage of one account: the highest of Meta's three usage percentages (calls, CPU time, total time), with
// PageLens's slow-down and stop thresholds. The tooltip shows all three and when they were recorded.
import { computed } from 'vue'
import ProgressBar from 'primevue/progressbar'
import type { Schemas } from '@/api/client'
import { formatDateTime } from '@/format'

const props = defineProps<{ usage?: Schemas['AccountUsage'] | null }>()

const HOUR = 3600_000

const pct = computed(() => props.usage?.usagePercent ?? null)
const level = computed(() => {
  const u = props.usage
  if (pct.value == null || !u) return 'none'
  if (u.blockedUntil || pct.value >= u.stopAt!) return 'stop'
  if (pct.value >= u.slowDownAt!) return 'slow'
  return 'ok'
})
const stale = computed(() => {
  const at = props.usage?.observedAt
  return at != null && Date.now() - new Date(at).getTime() > HOUR
})
const tooltip = computed(() => {
  const u = props.usage
  if (!u || pct.value == null) return 'No Instagram calls in the last 24 hours, so Meta reported no usage.'
  const lines = [
    `Calls: ${u.callCount ?? 0}% · CPU time: ${u.cpuTime ?? 0}% · Total time: ${u.totalTime ?? 0}%`,
    `Reported by Meta with the last call, ${formatDateTime(u.observedAt)}.`,
    `PageLens slows down at ${u.slowDownAt}% and pauses at ${u.stopAt}%; Meta may throttle at 100%.`,
  ]
  if (stale.value) lines.push('No calls since then, so the current usage is probably lower.')
  if (u.blockedUntil) lines.push(`Meta blocked calls until ${formatDateTime(u.blockedUntil)}.`)
  return lines.join('\n')
})
</script>

<template>
  <div v-tooltip.top="tooltip" class="pl-usage" :class="level">
    <div class="pl-usage-text">
      <span v-if="pct == null" class="pl-muted">—</span>
      <span v-else>{{ pct }}%<span v-if="stale" class="pl-muted"> (earlier)</span></span>
      <span v-if="usage?.blockedUntil" class="pl-usage-blocked">paused</span>
    </div>
    <ProgressBar :value="Math.min(100, pct ?? 0)" :show-value="false" />
  </div>
</template>

<style scoped>
.pl-usage {
  min-width: 7rem;
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
  cursor: help;
}
.pl-usage-text {
  display: flex;
  gap: 0.5rem;
  align-items: baseline;
}
.pl-usage-blocked {
  color: var(--p-red-500);
  font-size: 0.8rem;
}
.pl-usage :deep(.p-progressbar) {
  height: 0.45rem;
}
.pl-usage.ok :deep(.p-progressbar-value) {
  background: var(--p-primary-color);
}
.pl-usage.slow :deep(.p-progressbar-value) {
  background: var(--p-orange-500);
}
.pl-usage.stop :deep(.p-progressbar-value) {
  background: var(--p-red-500);
}
</style>
