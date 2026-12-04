import { defineStore } from 'pinia'
import { ref } from 'vue'

/**
 * The Posts table's view state (page, page size, sort, filters, scroll position), kept while the app is open so
 * going to a post and back returns to the same place. Reset when the selected account changes.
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

  return { accountId, page, size, sort, sortField, dir, type, range, cacheFilter, scrollY }
})
