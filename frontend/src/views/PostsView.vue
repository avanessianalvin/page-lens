<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRouter } from 'vue-router'
import { storeToRefs } from 'pinia'
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable, { type DataTablePageEvent, type DataTableSortEvent } from 'primevue/datatable'
import DatePicker from 'primevue/datepicker'
import Select from 'primevue/select'
import Tag from 'primevue/tag'
import { useToast } from 'primevue/usetoast'
import { api, call, type Schemas } from '@/api/client'
import { useAccountsStore } from '@/stores/accounts'
import { usePostsTableStore } from '@/stores/postsTable'
import { PRODUCT_TYPES, formatDateTime, formatNumber } from '@/format'
import { postImage } from '@/media'
import { CACHE_FILTERS } from '@/mediaCache'
import { METRIC_ICONS, type MetricKey } from '@/metrics'
import HoverPreview from '@/components/HoverPreview.vue'
import { useHoverPreview } from '@/composables/useHoverPreview'
import MediaCacheCell from '@/components/MediaCacheCell.vue'

const store = useAccountsStore()
const toast = useToast()
const router = useRouter()

const rows = ref<Schemas['Post'][]>([])
const total = ref(0)
const loading = ref(false)
/** Page, sort, filters and scroll live in a store, so going to a post and back keeps them. */
const table = usePostsTableStore()
const { page, size, sort, sortField, dir, type, range, cacheFilter } = storeToRefs(table)

/** Metric columns: icon headers (name on hover). */
const METRIC_COLUMNS: { key: MetricKey; field: string; sortable: boolean; value: (p: Schemas['Post']) => number | null | undefined }[] = [
  { key: 'reach', field: 'latest.reach', sortable: true, value: (p) => p.latest?.reach },
  { key: 'views', field: 'latest.views', sortable: true, value: (p) => p.latest?.views },
  { key: 'likes', field: 'likes', sortable: true, value: (p) => p.latest?.likes ?? p.likeCount },
  { key: 'comments', field: 'comments', sortable: true, value: (p) => p.latest?.comments ?? p.commentsCount },
  { key: 'shares', field: 'latest.shares', sortable: true, value: (p) => p.latest?.shares },
  { key: 'saves', field: 'latest.saves', sortable: true, value: (p) => p.latest?.saves },
  { key: 'reposts', field: 'latest.reposts', sortable: true, value: (p) => p.latest?.reposts },
]
const selected = ref<Schemas['Post'][]>([])
const last = ref<number | null>(null)
const queue = ref<Schemas['QueueStatus'] | null>(null)
let queuePoll: number | undefined
let lastDone = -1

/** DataTable column field → API sort key. */
const SORT_KEYS: Record<string, string> = {
  postedAt: 'posted_at', 'latest.reach': 'reach', 'latest.views': 'views', likes: 'likes', comments: 'comments',
  'latest.shares': 'shares', 'latest.saves': 'saves', 'latest.follows': 'follows',
  'latest.totalInteractions': 'total_interactions', 'latest.reposts': 'reposts',
}

function isoDay(d?: Date | null) {
  if (!d) return undefined
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

async function load() {
  if (!store.selectedId) return
  loading.value = true
  try {
    const res = await call(api.GET('/api/accounts/{id}/posts', {
      params: {
        path: { id: store.selectedId },
        query: {
          page: page.value, size: size.value, sort: sort.value, dir: dir.value, type: type.value ?? undefined,
          cache: cacheFilter.value ?? undefined,
          from: isoDay(range.value?.[0]), to: isoDay(range.value?.[1] ?? range.value?.[0]),
        },
      },
    }))
    rows.value = res.items ?? []
    total.value = res.total ?? 0
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Could not load posts', detail: String(e), life: 6000 })
  } finally {
    loading.value = false
  }
}

function onPage(e: DataTablePageEvent) {
  page.value = e.page
  size.value = e.rows
  load()
}

function onSort(e: DataTableSortEvent) {
  const field = e.sortOrder ? String(e.sortField) : undefined
  sortField.value = field
  sort.value = (field && SORT_KEYS[field]) || 'posted_at'
  dir.value = e.sortOrder === 1 ? 'asc' : 'desc'
  page.value = 0
  load()
}

/** Table preview of a caption: blank lines removed (Post detail keeps the caption as written). */
function caption(p: Schemas['Post']) {
  const c = (p.caption ?? '').split(/\r?\n/).filter((line) => line.trim() !== '').join('\n')
  return c.length > 90 ? c.slice(0, 90) + '…' : c
}

/** Big cover preview: shown after hovering a thumbnail for 1 s, next to it. */
const hover = useHoverPreview(240)

watch([() => store.selectedId, type, range, cacheFilter], () => {
  table.accountId = store.selectedId ?? null
  page.value = 0
  load()
})
onMounted(async () => {
  if (store.items.length === 0) await store.load()
  if (table.accountId !== (store.selectedId ?? null)) {
    // another account was selected since: start at the top of its first page
    table.accountId = store.selectedId ?? null
    page.value = 0
    table.scrollY = 0
  }
  await load()
  const y = table.scrollY
  if (y > 0) nextTick(() => window.scrollTo({ top: y }))
  call(api.GET('/api/media-cache')).then((v) => (last.value = v.settings?.last ?? null)).catch(() => {})
  refreshQueue()
})
onBeforeRouteLeave(() => {
  table.scrollY = window.scrollY
})
onUnmounted(() => {
  window.clearTimeout(queuePoll)
})

function openPost(e: { originalEvent: Event; data: Schemas['Post'] }) {
  const target = e.originalEvent.target as HTMLElement | null
  if (target?.closest('.p-checkbox, .p-datatable-checkbox, td.pl-select')) return
  router.push(`/posts/${e.data.id}`)
}

/** Bulk "cache selected": queued on the server and cached one at a time in the background. */
async function cacheSelected() {
  const ids = selected.value.map((p) => p.id!).filter((id) => id != null)
  if (ids.length === 0) return
  try {
    queue.value = await call(api.POST('/api/media-cache/queue', { body: { postIds: ids } }))
    toast.add({ severity: 'info', summary: `Caching ${ids.length} post${ids.length === 1 ? '' : 's'} in the background`, life: 3000 })
    selected.value = []
    pollQueue()
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Could not queue posts', detail: String(e), life: 8000 })
  }
}

async function stopQueue() {
  queue.value = await call(api.DELETE('/api/media-cache/queue'))
}

async function refreshQueue() {
  try {
    queue.value = await call(api.GET('/api/media-cache/queue'))
    if (queue.value.running) pollQueue()
  } catch {
    // progress is optional
  }
}

function pollQueue() {
  window.clearTimeout(queuePoll)
  queuePoll = window.setTimeout(async () => {
    try {
      queue.value = await call(api.GET('/api/media-cache/queue'))
    } catch {
      return
    }
    const done = (queue.value.done ?? 0) + (queue.value.failed ?? 0)
    if (done !== lastDone) {
      lastDone = done
      load()
    }
    if (queue.value.running) pollQueue()
    else if ((queue.value.failed ?? 0) > 0) {
      toast.add({ severity: 'warn', summary: `${queue.value.failed} post(s) could not be cached`,
        detail: (queue.value.errors ?? []).slice(-3).join(' · '), life: 10000 })
    }
  }, 2000)
}
</script>

<template>
  <main class="pl-page">
    <h1>Posts</h1>
    <div class="pl-toolbar">
      <Select v-model="store.selectedId" :options="store.items.map((a) => a.account)" option-label="username"
        option-value="id" placeholder="Account" @update:model-value="store.select">
        <template #value="{ value }">@{{ store.items.find((a) => a.account?.id === value)?.account?.username ?? '…' }}</template>
        <template #option="{ option }">@{{ option.username }}</template>
      </Select>
      <Select v-model="type" :options="PRODUCT_TYPES" option-label="label" option-value="value" placeholder="All formats" />
      <Select v-model="cacheFilter" :options="CACHE_FILTERS" option-label="label" option-value="value"
        placeholder="Any media" show-clear />
      <DatePicker v-model="range" selection-mode="range" :manual-input="false" show-button-bar placeholder="Any date"
        date-format="yy-mm-dd" show-icon />
      <span class="pl-muted">{{ total }} posts</span>
    </div>

    <div v-if="selected.length || queue?.running || queue?.done || queue?.failed" class="pl-toolbar pl-bulk">
      <Button v-if="selected.length" :label="`Cache selected (${selected.length})`" icon="pi pi-cloud-download" size="small"
        @click="cacheSelected" />
      <Button v-if="selected.length" label="Clear selection" text size="small" severity="secondary" @click="selected = []" />
      <template v-if="queue?.running">
        <i class="pi pi-spin pi-spinner" />
        <span>Caching in the background: {{ queue.done }} done{{ queue.failed ? `, ${queue.failed} failed` : '' }}, {{ queue.queued }} waiting</span>
        <Button label="Stop" icon="pi pi-stop" text size="small" severity="secondary" @click="stopQueue" />
      </template>
      <span v-else-if="queue?.done || queue?.failed" class="pl-muted">
        Last bulk cache: {{ queue.done }} done{{ queue.failed ? `, ${queue.failed} failed` : '' }}
      </span>
    </div>

    <p v-if="store.items.length === 0" class="pl-muted">Connect an account first.</p>

    <DataTable v-else :value="rows" :loading="loading" lazy paginator :rows="size" :total-records="total"
      :rows-per-page-options="[25, 50, 100]" :first="page * size" removable-sort data-key="id"
      v-model:selection="selected"
      :sort-field="sortField" :sort-order="sortField ? (dir === 'asc' ? 1 : -1) : 0" row-hover striped-rows size="small"
      @page="onPage" @sort="onSort" @row-click="openPost">
      <Column selection-mode="multiple" header-style="width: 2.5rem" body-class="pl-select" />
      <Column header="" style="width: 60px">
        <template #body="{ data }">
          <img v-if="postImage(data)" :src="postImage(data)!" alt="" class="pl-thumb"
            loading="lazy" referrerpolicy="no-referrer" @mouseenter="hover.show($event, postImage(data)!)"
            @mouseleave="hover.hide" />
          <div v-else class="pl-thumb" />
        </template>
      </Column>
      <Column field="caption" header="Caption">
        <template #body="{ data }">
          <div class="pl-text" dir="auto">{{ caption(data) }}</div>
          <Tag :value="data.productType === 'FEED' && data.mediaType === 'CAROUSEL_ALBUM' ? 'CAROUSEL' : data.productType"
            severity="secondary" class="pl-type" />
        </template>
      </Column>
      <Column field="postedAt" header="Posted" sortable style="width: 120px">
        <template #body="{ data }"><span class="pl-time">{{ formatDateTime(data.postedAt) }}</span></template>
      </Column>
      <Column v-for="m in METRIC_COLUMNS" :key="m.key" :field="m.field" :sortable="m.sortable" class="pl-num pl-metric">
        <template #header>
          <i v-tooltip.top="METRIC_ICONS[m.key].label"
            :class="METRIC_ICONS[m.key].icon" :aria-label="METRIC_ICONS[m.key].label" />
        </template>
        <template #body="{ data }">{{ formatNumber(m.value(data)) }}</template>
      </Column>
      <Column header="Media" style="width: 190px">
        <template #body="{ data }">
          <MediaCacheCell :post-id="data.id" :cache="data.cache" :media-type="data.mediaType" :last="last"
            :permalink="data.permalink" refreshable @changed="load" />
        </template>
      </Column>
      <template #empty><span class="pl-muted">No posts match. Run a sync from Accounts if this is new.</span></template>
    </DataTable>
    <HoverPreview :preview="hover.preview.value" :size="hover.size" />
  </main>
</template>

<style scoped>
.pl-type {
  margin-top: 0.25rem;
  font-size: 0.7rem;
}
:deep(.p-datatable-tbody > tr) {
  cursor: pointer;
}
.pl-time {
  font-size: 0.8rem;
  white-space: nowrap;
}
:deep(th.pl-metric), :deep(td.pl-metric) {
  width: 4.5rem;
  padding-inline: 0.4rem;
  text-align: center;
}
:deep(th.pl-metric .p-datatable-column-header-content) {
  justify-content: center;
}
.pl-bulk {
  align-items: center;
  gap: 0.75rem;
  min-height: 2.25rem;
}
</style>
