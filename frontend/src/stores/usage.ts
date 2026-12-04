import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api, call, type Schemas } from '@/api/client'

/** Meta API usage per account (newest usage header PageLens recorded in the last 24 h). */
export const useUsageStore = defineStore('usage', () => {
  const items = ref<Schemas['AccountUsage'][]>([])

  async function load() {
    try {
      items.value = await call(api.GET('/api/usage'))
    } catch {
      // the bar shows "—"; usage is informational only
    }
  }

  function forAccount(id?: number | null) {
    return items.value.find((u) => u.accountId === id)
  }

  return { items, load, forAccount }
})
