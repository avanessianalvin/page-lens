/**
 * Image sources for posts. A locally cached copy (media cache) is preferred: Meta's own links are signed and
 * expire, so older posts' thumbnails would otherwise break. Kept out of templates (no URLs in template expressions).
 */
export function assetUrl(assetId: number): string {
  return `/api/media-assets/${assetId}`
}

interface PostImageFields {
  coverAssetId?: number | null
  thumbnailUrl?: string | null
  mediaUrl?: string | null
  mediaType?: string | null
}

/** Local cover if cached, else Meta's thumbnail, else the media URL for photos (a video's URL is an MP4). */
export function postImage(p: PostImageFields): string | null {
  if (p.coverAssetId != null) return assetUrl(p.coverAssetId)
  if (p.thumbnailUrl) return p.thumbnailUrl
  return p.mediaType === 'VIDEO' ? null : (p.mediaUrl ?? null)
}

/** 7500 → "0:07.5" */
export function videoClock(ms?: number | null): string {
  if (ms == null) return ''
  const m = Math.floor(ms / 60_000)
  const s = (ms % 60_000) / 1000
  return `${m}:${s.toFixed(1).padStart(4, '0')}`
}
