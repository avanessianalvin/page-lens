import type { ToastServiceMethods } from 'primevue/toastservice'
import { api, call } from '@/api/client'

const LABELS = {
  post: { ok: 'Post refreshed', partly: 'Post partly refreshed', failed: 'Post not refreshed' },
  comments: { ok: 'Comments refreshed', partly: 'Comments partly refreshed', failed: 'Comments not refreshed' },
}

/**
 * Re-reads one post from Instagram now and reports the outcome as a toast. kind "post": details, insights and
 * comments (not the media cache); "comments": comment threads and replies only. Returns true if anything was stored.
 */
export async function refreshPost(id: number, toast: ToastServiceMethods, kind: 'post' | 'comments' = 'post'): Promise<boolean> {
  const label = LABELS[kind]
  try {
    const path = { params: { path: { id } } }
    const r = kind === 'post'
      ? await call(api.POST('/api/posts/{id}/refresh', path))
      : await call(api.POST('/api/posts/{id}/comments/refresh', path))
    const errors = r.errors ?? []
    const stored = (r.items ?? 0) > 0
    if (errors.length === 0) {
      toast.add({ severity: 'success', summary: label.ok, life: 2500 })
    } else {
      toast.add({ severity: stored ? 'warn' : 'error', summary: stored ? label.partly : label.failed, detail: errors.join('\n'), life: 8000 })
    }
    return stored
  } catch (e) {
    toast.add({ severity: 'error', summary: label.failed, detail: String(e), life: 8000 })
    return false
  }
}
