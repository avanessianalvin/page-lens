import type { ToastServiceMethods } from 'primevue/toastservice'
import { api, call } from '@/api/client'

/**
 * Re-reads one post from Instagram now (details, insights, comments; not the media cache) and reports the outcome
 * as a toast. Returns true if anything was stored.
 */
export async function refreshPost(id: number, toast: ToastServiceMethods): Promise<boolean> {
  try {
    const r = await call(api.POST('/api/posts/{id}/refresh', { params: { path: { id } } }))
    const errors = r.errors ?? []
    if (errors.length === 0) {
      toast.add({ severity: 'success', summary: 'Post refreshed', life: 2500 })
    } else {
      toast.add({
        severity: (r.items ?? 0) > 0 ? 'warn' : 'error',
        summary: (r.items ?? 0) > 0 ? 'Post partly refreshed' : 'Post not refreshed',
        detail: errors.join('\n'),
        life: 8000,
      })
    }
    return (r.items ?? 0) > 0
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Post not refreshed', detail: String(e), life: 8000 })
    return false
  }
}
