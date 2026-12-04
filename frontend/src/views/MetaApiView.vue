<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import IconField from 'primevue/iconfield'
import InputIcon from 'primevue/inputicon'
import InputText from 'primevue/inputtext'
import Message from 'primevue/message'
import Select from 'primevue/select'
import SelectButton from 'primevue/selectbutton'
import Tag from 'primevue/tag'
import { useToast } from 'primevue/usetoast'
import { api, call, type Schemas } from '@/api/client'
import { formatDateTime, formatNumber } from '@/format'

/** The catalog always sends these fields; the generated schema marks every field optional. */
type Endpoint = Schemas['MetaEndpoint'] & Required<Pick<Schemas['MetaEndpoint'],
  'group' | 'method' | 'path' | 'status' | 'login' | 'summary' | 'docs'>>
type Stats = Omit<Schemas['MetaEndpointStats'], 'endpoint'> & {
  endpoint: Endpoint
  calls: number
  errors: number
  sharedWith: number
}

const toast = useToast()
const catalog = ref<Schemas['MetaApiCatalog'] | null>(null)
const loading = ref(true)

const query = ref('')
const status = ref<'ALL' | 'USED' | 'AVAILABLE'>('ALL')
const login = ref<'ALL' | 'FACEBOOK' | 'INSTAGRAM'>('ALL')
const expanded = ref(new Set<string>())

const STATUS_OPTIONS = [
  { label: 'All', value: 'ALL' },
  { label: 'Used', value: 'USED' },
  { label: 'Not implemented', value: 'AVAILABLE' },
]
const LOGIN_OPTIONS = [
  { label: 'Both login setups', value: 'ALL' },
  { label: 'Facebook Login', value: 'FACEBOOK' },
  { label: 'Instagram Login', value: 'INSTAGRAM' },
]
const LOGIN_LABEL: Record<string, string> = { BOTH: 'Both logins', FACEBOOK: 'Facebook Login', INSTAGRAM: 'Instagram Login' }

onMounted(async () => {
  try {
    catalog.value = await call(api.GET('/api/meta-api'))
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Could not load the API list', detail: String(e), life: 5000 })
  } finally {
    loading.value = false
  }
})

function keyOf(e: Endpoint) {
  return `${e.method} ${e.path} ${e.login}`
}

function toggle(e: Endpoint) {
  const k = keyOf(e)
  const next = new Set(expanded.value)
  if (next.has(k)) next.delete(k)
  else next.add(k)
  expanded.value = next
}

const entries = computed(() => (catalog.value?.entries ?? []) as Stats[])
const usedCount = computed(() => entries.value.filter((s) => s.endpoint.status === 'USED').length)
const availableCount = computed(() => entries.value.length - usedCount.value)
/** Rows sharing one path report the same count, so each path is added once. */
const totalCalls = computed(() => {
  const byPath = new Map<string, number>()
  for (const s of entries.value) {
    if (s.endpoint.logPath) byPath.set(`${s.endpoint.method} ${s.endpoint.logPath}`, s.calls)
  }
  return [...byPath.values()].reduce((a, b) => a + b, 0)
})

const filtered = computed(() => {
  const q = query.value.trim().toLowerCase()
  return entries.value.filter((s) => {
    const e = s.endpoint
    if (status.value !== 'ALL' && e.status !== status.value) return false
    if (login.value !== 'ALL' && e.login !== 'BOTH' && e.login !== login.value) return false
    if (!q) return true
    return [e.path, e.summary, e.group, e.usedBy, e.idea, e.notes, e.method, ...(e.permissions ?? [])]
      .some((t) => t?.toLowerCase().includes(q))
  })
})

const groups = computed(() => {
  const out = new Map<string, Stats[]>()
  for (const s of filtered.value) {
    const list = out.get(s.endpoint.group) ?? []
    list.push(s)
    out.set(s.endpoint.group, list)
  }
  return [...out.entries()].map(([name, items]) => ({
    name,
    items,
    used: items.filter((s) => s.endpoint.status === 'USED').length,
  }))
})

function methodSeverity(m: string) {
  return m === 'GET' ? 'info' : m === 'POST' ? 'success' : 'danger'
}

function docsUrl(e: Endpoint) {
  return (catalog.value?.docsBase ?? '') + e.docs
}

function hostOf(e: Endpoint) {
  if (e.host) return e.host
  if (e.login === 'INSTAGRAM') return 'graph.instagram.com'
  if (e.login === 'BOTH') return 'graph.facebook.com · graph.instagram.com'
  return 'graph.facebook.com'
}
</script>

<template>
  <main class="pl-page">
    <h1>Meta API</h1>
    <p class="pl-muted pl-intro">
      The Instagram Graph API endpoints PageLens calls, and those Meta offers with Facebook Login (Unified Login) that
      PageLens does not use yet. Graph API {{ catalog?.apiVersion ?? '…' }}. Call counts come from PageLens's own API
      log for the last {{ catalog?.statsDays ?? 30 }} days.
    </p>

    <section class="pl-grid pl-kpis">
      <div class="pl-card pl-stat">
        <div class="label">Used</div>
        <div class="value">{{ usedCount }}</div>
      </div>
      <div class="pl-card pl-stat">
        <div class="label">Not implemented</div>
        <div class="value">{{ availableCount }}</div>
      </div>
      <div class="pl-card pl-stat">
        <div class="label">Calls, last {{ catalog?.statsDays ?? 30 }} days</div>
        <div class="value">{{ formatNumber(totalCalls) }}</div>
      </div>
    </section>

    <div class="pl-toolbar">
      <IconField>
        <InputIcon class="pi pi-search" />
        <InputText v-model="query" placeholder="Search path, feature, permission…" aria-label="Search" />
      </IconField>
      <SelectButton v-model="status" :options="STATUS_OPTIONS" option-label="label" option-value="value"
        :allow-empty="false" aria-label="Status" />
      <Select v-model="login" :options="LOGIN_OPTIONS" option-label="label" option-value="value" aria-label="Login setup" />
    </div>

    <p v-if="loading" class="pl-muted">Loading…</p>
    <p v-else-if="groups.length === 0" class="pl-muted">No endpoint matches.</p>

    <section v-for="g in groups" :key="g.name" class="pl-card pl-api-group">
      <h2>{{ g.name }} <span class="pl-muted pl-small">{{ g.used }} used · {{ g.items.length - g.used }} not implemented</span></h2>

      <div v-for="s in g.items" :key="keyOf(s.endpoint)" class="pl-api-op"
        :class="{ 'pl-api-available': s.endpoint.status === 'AVAILABLE' }">
        <button type="button" class="pl-api-head" :aria-expanded="expanded.has(keyOf(s.endpoint))" @click="toggle(s.endpoint)">
          <i class="pi pl-api-chevron" :class="expanded.has(keyOf(s.endpoint)) ? 'pi-chevron-down' : 'pi-chevron-right'" />
          <Tag :value="s.endpoint.method" :severity="methodSeverity(s.endpoint.method)" class="pl-api-method" />
          <code class="pl-api-path">{{ s.endpoint.path }}</code>
          <span class="pl-api-summary-text pl-muted">{{ s.endpoint.summary }}</span>
          <span v-if="s.endpoint.status === 'USED'" v-tooltip.left="s.sharedWith
            ? `Counted by path: ${s.endpoint.method} ${s.endpoint.logPath} also serves ${s.sharedWith} other row(s)`
            : 'Calls in the API log'" class="pl-api-calls pl-small">
            {{ formatNumber(s.calls) }}{{ s.sharedWith ? '*' : '' }} calls<span v-if="s.errors" class="pl-api-errors"> · {{ formatNumber(s.errors) }} failed</span>
          </span>
          <Tag v-if="s.endpoint.status === 'USED'" value="Used" severity="success" />
          <Tag v-else value="Not implemented" severity="secondary" />
        </button>

        <div v-if="expanded.has(keyOf(s.endpoint))" class="pl-api-body">
          <dl class="pl-dl">
            <dt>Host</dt><dd><code>{{ hostOf(s.endpoint) }}</code></dd>
            <dt>Login</dt><dd>{{ LOGIN_LABEL[s.endpoint.login] ?? s.endpoint.login }}</dd>
            <template v-if="s.endpoint.permissions?.length">
              <dt>Permissions</dt>
              <dd class="pl-api-perms"><Tag v-for="p in s.endpoint.permissions" :key="p" :value="p" severity="secondary" /></dd>
            </template>
            <template v-if="s.endpoint.usedBy"><dt>Used by</dt><dd>{{ s.endpoint.usedBy }}</dd></template>
            <template v-if="s.endpoint.status === 'USED'">
              <dt>Last call</dt><dd>{{ s.lastCalledAt ? formatDateTime(s.lastCalledAt) : `none in ${catalog?.statsDays} days` }}</dd>
            </template>
            <template v-if="s.endpoint.idea"><dt>Could be used for</dt><dd>{{ s.endpoint.idea }}</dd></template>
            <template v-if="s.endpoint.notes"><dt>Notes</dt><dd>{{ s.endpoint.notes }}</dd></template>
            <dt>Docs</dt>
            <dd><a :href="docsUrl(s.endpoint)" target="_blank" rel="noopener">{{ s.endpoint.docs }} <i class="pi pi-external-link pl-small" /></a></dd>
          </dl>

          <Message v-if="s.endpoint.inferred" severity="warn" :closable="false" size="small" class="pl-api-note">
            Taken from Meta's documentation index only: the method and permissions are not confirmed against the
            reference page. Check it before building this.
          </Message>

          <DataTable v-if="s.endpoint.params?.length" :value="s.endpoint.params" size="small" striped-rows class="pl-api-params">
            <Column header="Parameter">
              <template #body="{ data }"><code>{{ data.name }}</code><span v-if="data.required" class="pl-api-required" title="required">*</span></template>
            </Column>
            <Column field="in" header="In" />
            <Column field="description" header="Description" />
          </DataTable>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
.pl-intro {
  max-width: 60rem;
  margin: -0.5rem 0 1rem;
}
.pl-kpis {
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  margin-bottom: var(--pl-gap);
}
.pl-card.pl-api-group {
  margin-bottom: 1rem;
  padding-bottom: 0.5rem;
}
h2 {
  font-size: 1.05rem;
  margin: 0 0 0.5rem;
}
h2 .pl-small {
  font-weight: 400;
  margin-left: 0.4rem;
}
.pl-small {
  font-size: 0.8rem;
}
.pl-api-op {
  border-top: 1px solid var(--p-content-border-color);
}
.pl-api-head {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  width: 100%;
  padding: 0.5rem 0.25rem;
  background: none;
  border: 0;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.pl-api-head:hover {
  background: var(--p-content-hover-background);
}
.pl-api-chevron {
  font-size: 0.75rem;
  color: var(--p-text-muted-color);
}
.pl-api-method {
  min-width: 4rem;
  justify-content: center;
}
.pl-api-path {
  font-size: 0.9rem;
  white-space: nowrap;
}
.pl-api-available .pl-api-path {
  color: var(--p-text-muted-color);
}
.pl-api-summary-text {
  flex: 1;
  min-width: 0;
  font-size: 0.9rem;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pl-api-calls {
  flex: none;
  font-variant-numeric: tabular-nums;
}
.pl-api-errors {
  color: var(--p-red-500);
}
.pl-api-body {
  padding: 0.25rem 0 1rem 1.75rem;
}
.pl-dl {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: 0.4rem 1.25rem;
  margin: 0.5rem 0;
}
.pl-dl dt {
  color: var(--p-text-muted-color);
}
.pl-dl dd {
  margin: 0;
}
.pl-api-perms {
  display: flex;
  flex-wrap: wrap;
  gap: 0.3rem;
}
.pl-api-note,
.pl-api-params {
  margin-top: 0.75rem;
}
.pl-api-required {
  color: var(--p-red-500);
  margin-left: 0.15rem;
}
</style>
