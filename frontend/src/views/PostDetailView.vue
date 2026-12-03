<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import Message from 'primevue/message'
import Select from 'primevue/select'
import Tag from 'primevue/tag'
import { api, call, type Schemas } from '@/api/client'
import CommentThreads from '@/components/CommentThreads.vue'
import SnapshotChart from '@/components/SnapshotChart.vue'
import { formatDateTime, formatDuration, formatNumber } from '@/format'
import { assetUrl, postImage, videoClock } from '@/media'

const props = defineProps<{ id: string }>()

const detail = ref<Schemas['PostDetail'] | null>(null)
const comments = ref<Schemas['Comment'][]>([])
const media = ref<Schemas['PostMedia'] | null>(null)
const error = ref<string | null>(null)
const showTable = ref(false)

type MetricKey = 'reach' | 'views' | 'likes' | 'comments' | 'shares' | 'saves' | 'follows' | 'totalInteractions' | 'profileVisits'
const METRICS: { key: MetricKey; label: string }[] = [
  { key: 'reach', label: 'Reach' },
  { key: 'views', label: 'Views' },
  { key: 'likes', label: 'Likes' },
  { key: 'comments', label: 'Comments' },
  { key: 'shares', label: 'Shares' },
  { key: 'saves', label: 'Saves' },
  { key: 'follows', label: 'Follows' },
  { key: 'totalInteractions', label: 'Interactions' },
  { key: 'profileVisits', label: 'Profile visits' },
]
const chartMetric = ref<MetricKey>('reach')
const chartLabel = computed(() => METRICS.find((m) => m.key === chartMetric.value)!.label)

const post = computed(() => detail.value?.post)
const cover = computed(() => (post.value ? postImage(post.value) : null))

function assetLabel(a: Schemas['AssetView']): string {
  const item = a.itemIndex != null ? `Item ${a.itemIndex + 1} · ` : ''
  if (a.kind === 'FRAME') return `${item}frame at ${videoClock(a.positionMs)}`
  return item + (a.kind === 'COVER' ? 'cover' : 'photo')
}

const CACHE_SEVERITY: Record<string, string> = { CACHED: 'success', PARTIAL: 'warn', FAILED: 'danger' }
const latest = computed(() => post.value?.latest)
const extra = computed<Record<string, unknown>>(() => {
  try {
    return latest.value?.extraMetrics ? JSON.parse(latest.value.extraMetrics) : {}
  } catch {
    return {}
  }
})

async function loadComments() {
  comments.value = await call(api.GET('/api/posts/{id}/comments', { params: { path: { id: Number(props.id) } } }))
}

onMounted(async () => {
  try {
    detail.value = await call(api.GET('/api/posts/{id}', { params: { path: { id: Number(props.id) } } }))
    await loadComments()
    media.value = await call(api.GET('/api/posts/{id}/media', { params: { path: { id: Number(props.id) } } }))
  } catch (e) {
    error.value = String(e)
  }
})
</script>

<template>
  <main class="pl-page">
    <Button label="Back to posts" icon="pi pi-arrow-left" text size="small" @click="$router.push('/posts')" />
    <Message v-if="error" severity="error" :closable="false">{{ error }}</Message>

    <template v-if="post">
      <section class="pl-card pl-head">
        <img v-if="cover" :src="cover" alt="" class="pl-cover"
          referrerpolicy="no-referrer" />
        <div class="pl-head-main">
          <div class="pl-head-meta">
            <Tag :value="post.productType" severity="secondary" />
            <span class="pl-muted">@{{ detail?.accountUsername }} · {{ formatDateTime(post.postedAt) }}</span>
            <a v-if="post.permalink" :href="post.permalink" target="_blank" rel="noopener noreferrer">
              Open on Instagram <i class="pi pi-external-link" />
            </a>
          </div>
          <p class="pl-text" dir="auto">{{ post.caption || '(no caption)' }}</p>
          <span class="pl-muted">Insights updated {{ formatDateTime(post.lastInsightsAt) }}</span>
          <p class="pl-muted pl-gap">
            To edit the caption or delete this post, use the Instagram app. Instagram's API doesn't support caption
            edits, and post deletion isn't enabled in PageLens.
          </p>
        </div>
      </section>

      <section v-if="media" class="pl-card">
        <div class="pl-section-head">
          <h2>Images and frames</h2>
          <Tag :value="media.status" :severity="CACHE_SEVERITY[media.status ?? ''] ?? 'secondary'" />
          <span v-if="media.cachedAt" class="pl-muted">cached {{ formatDateTime(media.cachedAt) }}</span>
        </div>
        <p v-if="media.note" class="pl-muted">{{ media.note }}</p>
        <div v-if="media.assets?.length" class="pl-strip">
          <figure v-for="a in media.assets" :key="a.id">
            <a :href="assetUrl(a.id!)" target="_blank" rel="noopener"><img :src="assetUrl(a.id!)" :alt="assetLabel(a)" loading="lazy" /></a>
            <figcaption class="pl-muted">{{ assetLabel(a) }}</figcaption>
          </figure>
        </div>
        <p v-else class="pl-muted">
          Not cached yet. Syncs keep local copies of the latest posts (photos, video covers, and a frame at each scene
          change), so Claude can look at them and these images don't expire. Settings → Media cache.
        </p>
      </section>

      <section class="pl-card">
        <h2>Latest insights</h2>
        <div class="pl-grid">
          <div v-for="m in METRICS" :key="m.key" class="pl-stat">
            <div class="label">{{ m.label }}</div>
            <div class="value">{{ formatNumber(latest?.[m.key]) }}</div>
          </div>
          <div v-if="latest?.avgWatchTimeMs != null" class="pl-stat">
            <div class="label">Avg watch time</div>
            <div class="value">{{ formatDuration(latest.avgWatchTimeMs) }}</div>
          </div>
        </div>
        <p v-if="Array.isArray(extra._unsupported)" class="pl-muted">
          Not returned by Instagram for this post: {{ (extra._unsupported as string[]).join(', ') }} (shown as —, not 0).
        </p>
      </section>

      <section class="pl-card">
        <div class="pl-section-head">
          <h2>{{ chartLabel }} over time</h2>
          <Select v-model="chartMetric" :options="METRICS" option-label="label" option-value="key" size="small" />
          <Button :label="showTable ? 'Show chart' : 'Show table'" text size="small" @click="showTable = !showTable" />
        </div>
        <SnapshotChart v-if="!showTable" :snapshots="detail?.history ?? []" :metric="chartMetric" :label="chartLabel" />
        <DataTable v-else :value="detail?.history ?? []" size="small" striped-rows>
          <Column header="Captured"><template #body="{ data }">{{ formatDateTime(data.capturedAt) }}</template></Column>
          <Column v-for="m in METRICS" :key="m.key" :header="m.label" class="pl-num">
            <template #body="{ data }">{{ formatNumber(data[m.key]) }}</template>
          </Column>
        </DataTable>
      </section>

      <section class="pl-card">
        <h2>Comments <span class="pl-muted">({{ comments.length }} threads)</span></h2>
        <CommentThreads :comments="comments" @changed="loadComments" />
      </section>
    </template>
  </main>
</template>

<style scoped>
.pl-card {
  margin-bottom: 1rem;
}
h2 {
  font-size: 1.05rem;
  margin: 0 0 0.75rem;
}
.pl-strip {
  display: flex;
  gap: 0.75rem;
  overflow-x: auto;
  padding-bottom: 0.25rem;
}
.pl-strip figure {
  margin: 0;
  flex: 0 0 auto;
}
.pl-strip img {
  height: 160px;
  width: auto;
  border-radius: 6px;
  display: block;
}
.pl-strip figcaption {
  font-size: 0.75rem;
  margin-top: 0.25rem;
}
.pl-head {
  display: flex;
  gap: 1.25rem;
}
.pl-cover {
  width: 160px;
  height: 160px;
  object-fit: cover;
  border-radius: 8px;
}
.pl-gap {
  font-size: 0.8rem;
}
.pl-head-main {
  flex: 1;
}
.pl-head-meta {
  display: flex;
  gap: 0.75rem;
  align-items: center;
  flex-wrap: wrap;
}
.pl-section-head {
  display: flex;
  gap: 0.75rem;
  align-items: center;
  margin-bottom: 0.5rem;
}
.pl-section-head h2 {
  margin: 0;
  flex: 1;
}
.pl-comments,
.pl-replies {
  list-style: none;
  padding: 0;
  margin: 0;
}
.pl-comments > li {
  border-top: 1px solid var(--p-content-border-color);
  padding: 0.6rem 0;
}
.pl-replies {
  padding-inline-start: 1.5rem;
  margin-top: 0.4rem;
}
.pl-comment {
  display: flex;
  flex-wrap: wrap;
  gap: 0.25rem 0.6rem;
  align-items: baseline;
}
.pl-comment .pl-text {
  flex-basis: 100%;
}
</style>
