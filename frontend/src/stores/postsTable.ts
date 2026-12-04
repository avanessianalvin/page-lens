import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api, call, type Schemas } from '@/api/client'

function isoDay(d?: Date | null) {
  if (!d) return undefined
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/**
 * The Posts table's view state (page, page size, sort, filters, scroll position), kept while the app is open so
 * going to a post and back returns to the same place. Reset when the selected account changes. Also the ids of the
 * page on screen, so Post detail can step to the previous or next post in the table's order.
 */
export const usePostsTableStore = defineStore('postsTable', () => {
  const accountId = ref<number | null>(null)
  const page = ref(0)
  const size = ref(25)
  /** API sort key and the DataTable column field it came from. */
  const sort = ref('posted_at')
  const sortField = ref<string | undefined>('postedAt')
  const dir = ref<'asc' | 'desc'>('desc')
  const type = ref<string | null>(null)
  const range = ref<Date[] | null>(null)
  const cacheFilter = ref<string | null>(null)
  const scrollY = ref(0)
  /** Post ids of the loaded page, in table order, and the number of posts matching the filters. */
  const ids = ref<number[]>([])
  const total = ref(0)

  /** One page of the table with the current sort and filters; remembers its ids. */
  async function fetchPage(p: number): Promise<Schemas['PagePost']> {
    const res = await call(api.GET('/api/accounts/{id}/posts', {
      params: {
        path: { id: accountId.value! },
        query: {
          page: p, size: size.value, sort: sort.value, dir: dir.value, type: type.value ?? undefined,
          cache: cacheFilter.value ?? undefined,
          from: isoDay(range.value?.[0]), to: isoDay(range.value?.[1] ?? range.value?.[0]),
        },
      },
    }))
    ids.value = (res.items ?? []).map((r) => r.id!)
    total.value = res.total ?? 0
    return res
  }

  /** Position of a post in the whole table (0-based), or null if it isn't on the loaded page. */
  function position(postId: number): number | null {
    const i = ids.value.indexOf(postId)
    return i < 0 ? null : page.value * size.value + i
  }

  /**
   * The post before (step -1) or after (step 1) a post in table order, loading the neighbouring page when needed
   * (the table then opens on that page). Null at either end, or if the post isn't on the loaded page.
   */
  async function neighbor(postId: number, step: -1 | 1): Promise<number | null> {
    const i = ids.value.indexOf(postId)
    if (i < 0 || accountId.value == null) return null
    const j = i + step
    if (j >= 0 && j < ids.value.length) return ids.value[j]!
    const p = page.value + step
    if (p < 0 || p * size.value >= total.value) return null
    await fetchPage(p)
    page.value = p
    scrollY.value = 0
    return step === 1 ? (ids.value[0] ?? null) : (ids.value[ids.value.length - 1] ?? null)
  }

  return {
    accountId, page, size, sort, sortField, dir, type, range, cacheFilter, scrollY, ids, total,
    fetchPage, position, neighbor,
  }
})
