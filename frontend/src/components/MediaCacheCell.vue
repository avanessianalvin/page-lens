<script setup lang="ts">
import { computed, ref } from 'vue'
import Button from 'primevue/button'
import Tag from 'primevue/tag'
import { useConfirm } from 'primevue/useconfirm'
import { useToast } from 'primevue/usetoast'
import { refreshPost } from '@/postActions'
import type { Schemas } from '@/api/client'
import { attachVideo, cachePost, clearPost, contentBadges, isWithheld, keepVideo, statusBadge } from '@/mediaCache'

/**
 * A post's media cache state as badges, plus small icon buttons: Cache / Re-cache, Keep original video, Attach your
 * own copy of a video (for videos Meta withholds, or the original file), Delete
 * cache. Used in each Posts row; clicks don't open the post. Emits `changed` after an action so the parent reloads.
 */
const props = defineProps<{
  postId: number
  cache?: Schemas['CacheSummary'] | null
  mediaType?: string | null
  /** The "latest N posts" sync setting, to tell "next sync" from "not cached". */
  last: number | null
  /** Instagram link of the post; shows an "Open on Instagram" icon first in the action row. */
  permalink?: string | null
  /** Show a "Refresh post from Instagram" icon (details, insights, comments). */
  refreshable?: boolean
}>()
const emit = defineEmits<{ changed: [] }>()

const toast = useToast()
const confirm = useConfirm()
const busy = ref<'cache' | 'video' | 'attach' | 'clear' | 'refresh' | null>(null)

async function refresh() {
  busy.value = 'refresh'
  try {
    await refreshPost(props.postId, toast)
    emit('changed')
  } finally {
    busy.value = null
  }
}

const status = computed(() => statusBadge(props.cache, props.last))
const content = computed(() => contentBadges(props.cache))
const stored = computed(() => {
  const c = props.cache
  return !!c && ((c.images ?? 0) + (c.covers ?? 0) + (c.frames ?? 0) > 0 || c.videoAssetId != null)
})
const tried = computed(() => props.cache?.status != null && props.cache.status !== 'PENDING')
const isVideo = computed(() => props.mediaType === 'VIDEO')
const withheld = computed(() => isWithheld(props.cache))
const hasVideo = computed(() => props.cache?.videoAssetId != null)

async function run(kind: 'cache' | 'video' | 'attach' | 'clear', action: () => Promise<unknown>, done: string) {
  busy.value = kind
  try {
    await action()
    toast.add({ severity: 'success', summary: done, life: 2500 })
    emit('changed')
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Media cache', detail: String(e), life: 8000 })
    emit('changed') // the post may now show FAILED
  } finally {
    busy.value = null
  }
}

function doCache() {
  run('cache', () => cachePost(props.postId), tried.value ? 'Re-cached' : 'Cached')
}

function doVideo() {
  run('video', () => keepVideo(props.postId), 'Original video kept')
}

/** Attach your own copy of the video: a hidden file input, opened by the upload icon. */
const fileInput = ref<HTMLInputElement | null>(null)
const attachTooltip = computed(() => withheld.value
  ? 'Attach your own copy of this video (Meta withholds it): PageLens keeps it and takes its frames'
  : hasVideo.value
    ? 'Attach another copy (e.g. the original file): replaces the kept video and the frames'
    : 'Attach your own copy (e.g. the original file): PageLens keeps it and takes its frames')

function onFile(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = '' // choosing the same file again fires change again
  if (!file) return
  run('attach', () => attachVideo(props.postId, file), 'Video attached, frames taken')
}

function doClear() {
  confirm.require({
    header: 'Delete cached media?',
    message: 'Deletes this post’s cached images, frames and kept video. Syncs won’t cache it again until you click Cache.',
    icon: 'pi pi-trash',
    acceptProps: { label: 'Delete', severity: 'danger' },
    rejectProps: { label: 'Cancel', severity: 'secondary', text: true },
    accept: () => run('clear', () => clearPost(props.postId), 'Cache deleted'),
  })
}
</script>

<template>
  <div class="pl-mc" @click.stop>
    <div class="pl-mc-badges">
      <Tag v-tooltip.top="status.tooltip" :value="status.label" :icon="status.icon" :severity="status.severity" class="pl-mc-tag" />
      <Tag v-for="b in content" :key="b.icon" v-tooltip.top="b.tooltip" :value="b.label" :icon="b.icon"
        :severity="b.severity" class="pl-mc-tag" />
    </div>
    <div class="pl-mc-actions">
      <a v-if="permalink" v-tooltip.top="'Open on Instagram'" :href="permalink" target="_blank" rel="noopener noreferrer"
        class="pl-mc-link" aria-label="Open on Instagram"><i class="pi pi-instagram" /></a>
      <Button v-if="refreshable" v-tooltip.top="'Refresh this post from Instagram (details, insights, comments)'"
        icon="pi pi-replay" text rounded size="small" :loading="busy === 'refresh'" :disabled="busy != null"
        aria-label="Refresh post" @click.stop="refresh" />
      <Button v-tooltip.top="tried ? 'Re-cache now (replaces images and frames; a kept video stays)' : 'Cache now'"
        :icon="tried ? 'pi pi-images' : 'pi pi-cloud-download'" text rounded size="small"
        :loading="busy === 'cache'" :disabled="busy != null" :aria-label="tried ? 'Re-cache' : 'Cache'" @click="doCache" />
      <span v-if="isVideo && !hasVideo"
        v-tooltip.top="withheld ? 'Meta withholds this video (copyrighted audio): it can’t be downloaded' : 'Download and keep the original video'">
        <Button icon="pi pi-video" text rounded size="small" :loading="busy === 'video'" :disabled="busy != null || withheld"
          aria-label="Keep original video" @click="doVideo" />
      </span>
      <Button v-if="isVideo" v-tooltip.top="attachTooltip" icon="pi pi-upload" text rounded size="small"
        :loading="busy === 'attach'" :disabled="busy != null" aria-label="Attach your video" @click="fileInput?.click()" />
      <input v-if="isVideo" ref="fileInput" type="file" accept="video/mp4,video/quicktime,.mp4,.mov,.m4v" hidden
        @change="onFile" />
      <Button v-if="stored" v-tooltip.top="'Delete this post’s cached media'" icon="pi pi-trash" text rounded
        size="small" severity="danger" :loading="busy === 'clear'" :disabled="busy != null" aria-label="Delete cache"
        @click="doClear" />
    </div>
  </div>
</template>

<style scoped>
.pl-mc {
  display: flex;
  flex-direction: column;
  gap: 0.15rem;
  cursor: default;
}
.pl-mc-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 0.25rem;
}
.pl-mc-tag {
  font-size: 0.7rem;
  padding: 0.1rem 0.4rem;
}
.pl-mc-actions {
  display: flex;
  gap: 0;
}
.pl-mc-link {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.9rem;
  height: 1.9rem;
  border-radius: 50%;
  color: var(--p-text-muted-color);
}
.pl-mc-link:hover {
  background: var(--p-content-hover-background);
  color: var(--p-primary-color);
}
.pl-mc-actions :deep(.p-button) {
  width: 1.9rem;
  height: 1.9rem;
}
</style>
