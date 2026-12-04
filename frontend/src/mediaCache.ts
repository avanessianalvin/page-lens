import { api, call, xsrfToken, type Schemas } from '@/api/client'

/**
 * Media cache state of a post, as badges, plus the owner's manual actions (Posts page and Post detail).
 * Badge rules live here so both pages show the same thing.
 */

export type Severity = 'success' | 'info' | 'warn' | 'danger' | 'secondary' | 'contrast'

export interface Badge {
  label: string
  severity: Severity
  icon?: string
  tooltip: string
}

export const CACHE_FILTERS = [
  { label: 'Cached', value: 'CACHED' },
  { label: 'Partial', value: 'PARTIAL' },
  { label: 'Not cached', value: 'NOT_CACHED' },
  { label: 'Failed', value: 'FAILED' },
  { label: 'Gone from Instagram', value: 'UNAVAILABLE' },
  { label: 'Video kept', value: 'HAS_VIDEO' },
]

/** 1536 → "1.5 KB" */
export function formatBytes(n?: number | null): string {
  if (n == null) return '—'
  if (n < 1024) return `${n} B`
  const units = ['KB', 'MB', 'GB']
  let v = n / 1024
  let i = 0
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024
    i++
  }
  return `${v >= 10 ? v.toFixed(0) : v.toFixed(1)} ${units[i]}`
}

export function isWithheld(c?: Schemas['CacheSummary'] | null): boolean {
  return (c?.error ?? '').includes('withheld by Meta')
}

/** The one status badge of a post. {@code last}: the "latest N posts" sync setting. */
export function statusBadge(c: Schemas['CacheSummary'] | undefined | null, last: number | null): Badge {
  const status = c?.status ?? 'PENDING'
  const err = c?.error ?? ''
  switch (status) {
    case 'CACHED':
      return { label: 'Cached', severity: 'success', icon: 'pi pi-check', tooltip: 'Everything PageLens takes for this post is stored locally.' }
    case 'PARTIAL':
      return isWithheld(c)
        ? { label: 'Video withheld', severity: 'warn', icon: 'pi pi-ban', tooltip: 'Meta withholds this video (usually copyrighted audio), so only the cover is available. PageLens can’t download the video: download it yourself and attach it (upload icon) to get its frames.' }
        : { label: 'Partial', severity: 'warn', icon: 'pi pi-exclamation-triangle', tooltip: err || 'Something is missing.' }
    case 'FAILED':
      return { label: 'Failed', severity: 'danger', icon: 'pi pi-times', tooltip: err || 'The last attempt failed.' }
    case 'UNAVAILABLE':
      return { label: 'Gone', severity: 'contrast', icon: 'pi pi-eye-slash', tooltip: err || 'Nothing downloadable: the post is gone from Instagram or has no media.' }
    case 'CLEARED':
      return { label: 'Cleared', severity: 'secondary', icon: 'pi pi-eraser', tooltip: 'You deleted this post’s cache. Syncs leave it alone until you cache it again.' }
    default: {
      const inScope = last != null && (c?.newerPosts ?? 0) < last
      return inScope
        ? { label: 'Next sync', severity: 'info', icon: 'pi pi-clock', tooltip: `Within the latest ${last} posts: the next syncs cache it (20 per sync).` }
        : { label: 'Not cached', severity: 'secondary', icon: 'pi pi-minus', tooltip: `Older than the latest ${last ?? 'N'} posts, so syncs don’t cache it. Use Cache to fetch it now.` }
    }
  }
}

/** What is stored: images, cover, frames, kept video. */
export function contentBadges(c?: Schemas['CacheSummary'] | null): Badge[] {
  const out: Badge[] = []
  if (!c) return out
  if (c.images) out.push({ label: String(c.images), severity: 'secondary', icon: 'pi pi-image', tooltip: `${c.images} image${c.images === 1 ? '' : 's'}` })
  if (c.covers) out.push({ label: String(c.covers), severity: 'secondary', icon: 'pi pi-id-card', tooltip: `${c.covers} video cover${c.covers === 1 ? '' : 's'}` })
  if (c.frames) out.push({ label: String(c.frames), severity: 'secondary', icon: 'pi pi-images', tooltip: `${c.frames} video frame${c.frames === 1 ? '' : 's'} (first frame + scene changes)` })
  if (c.videoAssetId != null) out.push({ label: formatBytes(c.videoBytes), severity: 'info', icon: 'pi pi-video', tooltip: 'Original video kept' })
  return out
}

export const cachePost = (id: number) =>
  call(api.POST('/api/posts/{id}/media/cache', { params: { path: { id } } }))
export const keepVideo = (id: number) =>
  call(api.POST('/api/posts/{id}/media/video', { params: { path: { id } } }))
export const clearPost = (id: number) =>
  call(api.DELETE('/api/posts/{id}/media', { params: { path: { id } } }))
export const deleteVideo = (id: number) =>
  call(api.DELETE('/api/posts/{id}/media/video', { params: { path: { id } } }))

/**
 * Attaches the owner's own copy of a video post (MP4/MOV, up to 2 GB): for videos Meta withholds, or the original
 * file. The server keeps it as the post's video and takes the frames from it. Multipart, so plain fetch.
 */
export async function attachVideo(id: number, file: File): Promise<Schemas['PostMedia']> {
  const form = new FormData()
  form.append('file', file)
  const res = await fetch(`/api/posts/${id}/media/video/attach`, {
    method: 'POST', credentials: 'same-origin', headers: { 'X-XSRF-TOKEN': xsrfToken() ?? '' }, body: form,
  })
  const json = await res.json().catch(() => ({}))
  if (!res.ok) throw new Error(json.detail ?? `Upload failed (${res.status})`)
  return json as Schemas['PostMedia']
}

/** Copies text to the clipboard; resolves false if the browser refuses. */
export async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    return false
  }
}
