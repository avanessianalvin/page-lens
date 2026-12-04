import { onUnmounted, ref } from 'vue'

export interface HoverPreviewState {
  src: string
  top: number
  left: number
}

/**
 * A big image preview that appears after the pointer rests on a small image for `delayMs`, beside it (right if it
 * fits, otherwise left) and kept inside the window. Render it with <HoverPreview>.
 */
export function useHoverPreview(size: number, delayMs = 1000) {
  const preview = ref<HoverPreviewState | null>(null)
  let timer: number | undefined

  function show(e: MouseEvent, src: string) {
    window.clearTimeout(timer)
    const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
    timer = window.setTimeout(() => {
      const gap = 12
      const top = Math.min(Math.max(8, rect.top + rect.height / 2 - size / 2), window.innerHeight - size - 8)
      const fitsRight = rect.right + gap + size <= window.innerWidth - 8
      const left = fitsRight ? rect.right + gap : Math.max(8, rect.left - gap - size)
      preview.value = { src, top: Math.max(8, top), left }
    }, delayMs)
  }

  function hide() {
    window.clearTimeout(timer)
    preview.value = null
  }

  onUnmounted(() => window.clearTimeout(timer))
  return { preview, show, hide, size }
}
