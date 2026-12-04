<script setup lang="ts">
import { computed, onBeforeUnmount, watch } from 'vue'
import Button from 'primevue/button'
import Dialog from 'primevue/dialog'

/**
 * A popup for looking at images one at a time: fixed width, a little shorter than the window, previous/next
 * buttons and the arrow keys. `index` (v-model) is the image shown; null closes it.
 */
export interface ViewerImage {
  src: string
  label: string
}

const props = defineProps<{ images: ViewerImage[] }>()
const index = defineModel<number | null>('index', { required: true })

const visible = computed({
  get: () => index.value != null && props.images.length > 0,
  set: (v: boolean) => {
    if (!v) index.value = null
  },
})
const current = computed(() => (index.value == null ? null : props.images[index.value] ?? null))
const hasPrev = computed(() => index.value != null && index.value > 0)
const hasNext = computed(() => index.value != null && index.value < props.images.length - 1)

function step(d: -1 | 1) {
  if (index.value == null) return
  const next = index.value + d
  if (next >= 0 && next < props.images.length) index.value = next
}

function onKey(e: KeyboardEvent) {
  if (!visible.value) return
  if (e.key === 'ArrowLeft') {
    e.preventDefault()
    step(-1)
  } else if (e.key === 'ArrowRight') {
    e.preventDefault()
    step(1)
  }
}

watch(visible, (v) => {
  if (v) window.addEventListener('keydown', onKey)
  else window.removeEventListener('keydown', onKey)
})
onBeforeUnmount(() => window.removeEventListener('keydown', onKey))
</script>

<template>
  <Dialog v-model:visible="visible" modal dismissable-mask :draggable="false" :header="current?.label ?? ''"
    class="pl-viewer" :style="{ width: '900px', maxWidth: '95vw' }" :content-style="{ padding: 0 }">
    <div class="pl-viewer-stage">
      <img v-if="current" :key="current.src" :src="current.src" :alt="current.label" />
      <Button v-if="hasPrev" icon="pi pi-chevron-left" rounded severity="secondary" class="pl-viewer-nav pl-viewer-prev"
        aria-label="Previous image" @click="step(-1)" />
      <Button v-if="hasNext" icon="pi pi-chevron-right" rounded severity="secondary" class="pl-viewer-nav pl-viewer-next"
        aria-label="Next image" @click="step(1)" />
    </div>
    <div class="pl-viewer-foot">
      <span class="pl-muted">{{ (index ?? 0) + 1 }} / {{ images.length }} · ← → to browse</span>
      <a v-if="current" :href="current.src" target="_blank" rel="noopener">Open in a new tab <i class="pi pi-external-link" /></a>
    </div>
  </Dialog>
</template>

<style scoped>
.pl-viewer-stage {
  position: relative;
  height: 75vh;
  background: var(--p-surface-900);
  display: flex;
  align-items: center;
  justify-content: center;
}
.pl-viewer-stage img {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
}
.pl-viewer-nav {
  position: absolute;
  top: 50%;
  transform: translateY(-50%);
  opacity: 0.85;
}
.pl-viewer-prev {
  left: 0.75rem;
}
.pl-viewer-next {
  right: 0.75rem;
}
.pl-viewer-foot {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 0.6rem 1.25rem;
  font-size: 0.85rem;
}
</style>
