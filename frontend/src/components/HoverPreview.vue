<script setup lang="ts">
// The floating image of useHoverPreview. fit="cover" crops to a square; fit="contain" keeps the whole image
// (frames and portrait covers) inside a size × size box.
import type { HoverPreviewState } from '@/composables/useHoverPreview'

defineProps<{ preview: HoverPreviewState | null; size: number; fit?: 'cover' | 'contain' }>()
</script>

<template>
  <Teleport to="body">
    <div v-if="preview" class="pl-hover-preview" :class="fit ?? 'cover'"
      :style="{ top: preview.top + 'px', left: preview.left + 'px', width: size + 'px', height: size + 'px' }">
      <img :src="preview.src" alt="" referrerpolicy="no-referrer" />
    </div>
  </Teleport>
</template>

<style scoped>
.pl-hover-preview {
  position: fixed;
  z-index: 1000;
  pointer-events: none;
  display: flex;
  align-items: center;
  justify-content: center;
}
.pl-hover-preview img {
  border-radius: 8px;
  box-shadow: 0 8px 24px rgb(0 0 0 / 0.35);
  background: var(--p-content-background);
}
.pl-hover-preview.cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.pl-hover-preview.contain img {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
}
</style>
