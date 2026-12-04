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
import MediaCacheCell from '@/components/MediaCacheCell.vue'
import SnapshotChart from '@/components/SnapshotChart.vue'
import { formatDateTime, formatDuration, formatNumber } from '@/format'
import { assetUrl, postImage, videoClock } from '@/media'
import { copyText, deleteVideo, formatBytes } from '@/mediaCache'
import { METRIC_ICONS } from '@/metrics'
import { refreshPost } from '@/postActions'
import HoverPreview from '@/components/HoverPreview.vue'
import { useHoverPreview } from '@/composables/useHoverPreview'
import { useConfirm } from 'primevue/useconfirm'
import { useToast } from 'primevue/usetoast'

const props = defineProps<{ id: string }>()

const detail = ref<Schemas['PostDetail'] | null>(null)
const comments = ref<Schemas['Comment'][]>([])
const media = ref<Schemas['PostMedia'] | null>(null)
const error = ref<string | null>(null)
const showTable = ref(false)

type MetricKey = 'reach' | 'views' | 'likes' | 'comments' | 'shares' | 'saves' | 'reposts' | 'follows' | 'totalInteractions' | 'profileVisits'
const METRICS: { key: MetricKey; label: string }[] = [
  { key: 'reach', label: 'Reach' },
  { key: 'views', label: 'Views' },
  { key: 'likes', label: 'Likes' },
  { key: 'comments', label: 'Comments' },
  { key: 'shares', label: 'Shares' },
  { key: 'saves', label: 'Saves' },
  { key: 'reposts', label: 'Reposts' },
  { key: 'follows', label: 'Follows' },
  { key: 'totalInteractions', label: 'Interactions' },
  { key: 'profileVisits', label: 'Profile visits' },
]
const chartMetric = ref<MetricKey>('reach')
const chartLabel = computed(() => METRICS.find((m) => m.key === chartMetric.value)!.label)

const post = computed(() => detail.value?.post)
const cover = computed(() => (post.value ? postImage(post.value) : null))

/** Big preview of the cover and of cached images/frames after a 1 s hover. */
const hover = useHoverPreview(480)

function assetLabel(a: Schemas['AssetView']): string {
  const item = a.itemIndex != null ? `Item ${a.itemIndex + 1} · ` : ''
  if (a.kind === 'FRAME') return `${item}frame at ${videoClock(a.positionMs)}`
  return item + (a.kind === 'COVER' ? 'cover' : 'photo')
}

const toast = useToast()
const confirm = useConfirm()
const last = ref<number | null>(null)
const video = computed(() => media.value?.video ?? null)
/** Kept video as a stream (seekable) and as a download; URLs built here, not in the template. */
const videoSrc = computed(() => (video.value?.id != null ? assetUrl(video.value.id) : null))
const videoDownload = computed(() => (video.value?.id != null ? `${assetUrl(video.value.id)}?download=true` : null))

async function copy(text?: string | null) {
  if (!text) return
  const ok = await copyText(text)
  toast.add(ok ? { severity: 'success', summary: 'Path copied', detail: text, life: 2500 }
    : { severity: 'warn', summary: 'Copy it by hand', detail: text, life: 10000 })
}

function removeVideo() {
  confirm.require({
    header: 'Delete the kept video?',
    message: 'Deletes the original MP4 from the media cache. Images and frames stay.',
    icon: 'pi pi-trash',
    acceptProps: { label: 'Delete', severity: 'danger' },
    rejectProps: { label: 'Cancel', severity: 'secondary', text: true },
    accept: async () => {
      try {
        media.value = await deleteVideo(Number(props.id))
        await reload()
      } catch (e) {
        toast.add({ severity: 'error', summary: 'Could not delete the video', detail: String(e), life: 8000 })
      }
    },
  })
}

/** After a media action: the post (badges) and its media panel. */
const refreshing = ref(false)
const refreshingComments = ref(false)

/** Re-reads this post's comments from Instagram, then reloads them. */
async function refreshComments() {
  refreshingComments.value = true
  try {
    await refreshPost(Number(props.id), toast, 'comments')
    await loadComments()
  } finally {
    refreshingComments.value = false
  }
}

/** Re-reads this post from Instagram, then reloads everything shown here. */
async function refreshFromInstagram() {
  refreshing.value = true
  try {
    await refreshPost(Number(props.id), toast)
    await reload()
    await loadComments()
  } finally {
    refreshing.value = false
  }
}

async function reload() {
  detail.value = await call(api.GET('/api/posts/{id}', { params: { path: { id: Number(props.id) } } }))
  media.value = await call(api.GET('/api/posts/{id}/media', { params: { path: { id: Number(props.id) } } }))
}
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
    call(api.GET('/api/media-cache')).then((v) => (last.value = v.settings?.last ?? null)).catch(() => {})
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
          referrerpolicy="no-referrer" @mouseenter="hover.show($event, cover)" @mouseleave="hover.hide" />
        <div class="pl-head-main">
          <div class="pl-head-meta">
            <Tag :value="post.productType" severity="secondary" />
            <span class="pl-muted pl-time">@{{ detail?.accountUsername }} · {{ formatDateTime(post.postedAt) }}</span>
            <a v-if="post.permalink" :href="post.permalink" target="_blank" rel="noopener noreferrer">
              Open on Instagram <i class="pi pi-external-link" />
            </a>
          </div>
          <p class="pl-text" dir="auto">{{ post.caption || '(no caption)' }}</p>
          <div class="pl-refresh-row">
            <span class="pl-muted pl-time">Insights updated {{ formatDateTime(post.lastInsightsAt) }}</span>
            <Button v-tooltip.top="'Re-read this post from Instagram now: details, insights and comments'"
              label="Refresh" icon="pi pi-replay" size="small" text :loading="refreshing"
              :disabled="refreshing"
              @click="refreshFromInstagram" />
          </div>
          <p class="pl-muted pl-gap">
            To edit the caption or delete this post, use the Instagram app. Instagram's API doesn't support caption
            edits, and post deletion isn't enabled in PageLens.
          </p>
        </div>
      </section>

      <section v-if="media" class="pl-card">
        <div class="pl-section-head">
          <h2>Media cache</h2>
          <span v-if="media.cachedAt" class="pl-muted">last change {{ formatDateTime(media.cachedAt) }}</span>
        </div>
        <MediaCacheCell :post-id="post.id!" :cache="post.cache" :media-type="post.mediaType" :last="last"
          class="pl-gap-b" @changed="reload" />
        <p v-if="media.note" class="pl-muted">{{ media.note }}</p>

        <div v-if="video" class="pl-video">
          <video :src="videoSrc!" controls preload="metadata" />
          <div class="pl-video-meta">
            <strong>Original video</strong>
            <span class="pl-muted">{{ formatBytes(video.bytes) }}<template v-if="video.durationMs != null">
              · {{ videoClock(video.durationMs) }}</template> · kept {{ formatDateTime(video.fetchedAt) }}</span>
            <div class="pl-path">
              <code>{{ video.file }}</code>
              <Button v-tooltip.top="'Copy the file path'" icon="pi pi-copy" text rounded size="small" aria-label="Copy path"
                @click="copy(video.file)" />
            </div>
            <div>
              <a :href="videoDownload!" class="p-button p-button-sm p-button-text"><i class="pi pi-download" />&nbsp;Download</a>
              <Button label="Delete video" icon="pi pi-trash" text size="small" severity="danger" @click="removeVideo" />
            </div>
          </div>
        </div>

        <div class="pl-path">
          <span class="pl-muted">Folder on disk:</span>
          <code>{{ media.folder }}</code>
          <Button v-tooltip.top="'Copy the folder path'" icon="pi pi-copy" text rounded size="small" aria-label="Copy folder path"
            @click="copy(media.folder)" />
        </div>
        <div v-if="media.assets?.length" class="pl-strip">
          <figure v-for="a in media.assets" :key="a.id">
            <a :href="assetUrl(a.id!)" target="_blank" rel="noopener"><img :src="assetUrl(a.id!)" :alt="assetLabel(a)" loading="lazy"
              @mouseenter="hover.show($event, assetUrl(a.id!))" @mouseleave="hover.hide" /></a>
            <figcaption class="pl-muted">{{ assetLabel(a) }}</figcaption>
          </figure>
        </div>
        <p v-else class="pl-muted">
          No images cached. Syncs keep local copies of the latest posts (photos, video covers, and a frame at each
          scene change), so Claude can look at them and these images don't expire. Use the cache button above to
          fetch this post now. Settings → Media cache.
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
          <Column header="Captured" style="width: 120px"><template #body="{ data }"><span class="pl-time">{{ formatDateTime(data.capturedAt) }}</span></template></Column>
          <Column v-for="m in METRICS" :key="m.key" class="pl-num pl-metric">
            <template #header><i v-tooltip.top="m.label" :class="METRIC_ICONS[m.key].icon" :aria-label="m.label" /></template>
            <template #body="{ data }">{{ formatNumber(data[m.key]) }}</template>
          </Column>
        </DataTable>
      </section>

      <section class="pl-card">
        <div class="pl-section-head">
          <h2>Comments <span class="pl-muted">({{ comments.length }} threads<template v-if="post.commentsCount != null">
            · {{ formatNumber(post.commentsCount) }} on Instagram</template>)</span></h2>
          <Button v-if="!post.story" v-tooltip.top="'Fetch this post’s comments and replies from Instagram now'"
            label="Refresh comments" icon="pi pi-comments" size="small" text :loading="refreshingComments"
            :disabled="refreshingComments" @click="refreshComments" />
        </div>
        <p v-if="!comments.length && (post.commentsCount ?? 0) > 0" class="pl-muted pl-gap">
          Not fetched yet: syncs fetch comments only for posts from the last 14 days. Use Refresh comments.
        </p>
        <CommentThreads :comments="comments" @changed="loadComments" />
      </section>
    </template>
    <HoverPreview :preview="hover.preview.value" :size="hover.size" fit="contain" />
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
.pl-time {
  font-size: 0.8rem;
  white-space: nowrap;
}
:deep(th.pl-metric), :deep(td.pl-metric) {
  width: 4.5rem;
  padding-inline: 0.4rem;
}
:deep(th.pl-metric .p-datatable-column-header-content) {
  justify-content: flex-end;
}
.pl-gap-b {
  margin-bottom: 0.75rem;
}
.pl-video {
  display: flex;
  gap: 1rem;
  align-items: flex-start;
  flex-wrap: wrap;
  margin-bottom: 0.75rem;
}
.pl-video video {
  max-height: 360px;
  max-width: 100%;
  border-radius: 6px;
  background: #000;
}
.pl-video-meta {
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
}
.pl-path {
  display: flex;
  align-items: center;
  gap: 0.4rem;
  flex-wrap: wrap;
  margin: 0.25rem 0 0.75rem;
}
.pl-path code {
  font-size: 0.75rem;
  word-break: break-all;
}
.pl-strip figcaption {
  font-size: 0.75rem;
  margin-top: 0.25rem;
}
.pl-head {
  display: flex;
  gap: 1.25rem;
}
.pl-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
}
.pl-refresh-row {
  display: flex;
  align-items: center;
  gap: 0.5rem;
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
