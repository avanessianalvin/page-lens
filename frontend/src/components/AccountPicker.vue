<script setup lang="ts">
import { onMounted, ref } from 'vue'
import Select from 'primevue/select'
import { useAccountsStore } from '@/stores/accounts'

const store = useAccountsStore()
onMounted(() => {
  if (store.items.length === 0) store.load()
})

function account(id?: number | null) {
  return store.items.find((a) => a.account?.id === id)?.account
}

/** Profile picture URLs are signed Meta CDN links that expire; a broken one falls back to the initial. */
const broken = ref(new Set<string>())
function picture(url?: string | null) {
  return url && !broken.value.has(url) ? url : null
}
</script>

<template>
  <Select :model-value="store.selectedId" :options="store.items.map((a) => a.account)" option-label="username"
    option-value="id" placeholder="Account" aria-label="Account" @update:model-value="store.select">
    <template #value="{ value }">
      <span class="pl-picker-item">
        <img v-if="picture(account(value)?.profilePictureUrl)" :src="picture(account(value)?.profilePictureUrl)!"
          alt="" class="pl-picker-avatar" @error="broken.add(account(value)!.profilePictureUrl!)" />
        <span v-else class="pl-picker-avatar pl-picker-initial">{{ (account(value)?.username ?? '?').charAt(0).toUpperCase() }}</span>
        @{{ account(value)?.username ?? '…' }}
      </span>
    </template>
    <template #option="{ option }">
      <span class="pl-picker-item">
        <img v-if="picture(option.profilePictureUrl)" :src="picture(option.profilePictureUrl)!" alt=""
          class="pl-picker-avatar" @error="broken.add(option.profilePictureUrl)" />
        <span v-else class="pl-picker-avatar pl-picker-initial">{{ (option.username ?? '?').charAt(0).toUpperCase() }}</span>
        @{{ option.username }}
      </span>
    </template>
  </Select>
</template>

<style scoped>
.pl-picker-item {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
}
.pl-picker-avatar {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  object-fit: cover;
  flex: none;
}
.pl-picker-initial {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 0.75rem;
  font-weight: 600;
  background: var(--p-content-hover-background);
  color: var(--p-text-muted-color);
}
</style>
