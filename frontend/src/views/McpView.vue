<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import Button from 'primevue/button'
import Checkbox from 'primevue/checkbox'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import InputNumber from 'primevue/inputnumber'
import Message from 'primevue/message'
import Select from 'primevue/select'
import Tag from 'primevue/tag'
import ToggleSwitch from 'primevue/toggleswitch'
import { useToast } from 'primevue/usetoast'
import { api, call, type Schemas } from '@/api/client'
import { useAccountsStore } from '@/stores/accounts'
import { formatDateTime, formatNumber } from '@/format'

/** The server always sends these fields; the generated schema marks every field optional. */
type Tool = Required<Pick<Schemas['McpToolRow'], 'name' | 'title' | 'group' | 'access' | 'summary' | 'enabled' |
  'locked' | 'calls30d' | 'errors30d'>> & Schemas['McpToolRow']
type Settings = Required<Schemas['McpSettings']>
type Group = Tool['group']

const toast = useToast()
const accounts = useAccountsStore()

const overview = ref<Schemas['McpOverview'] | null>(null)
const settings = ref<Settings | null>(null)
const limits = ref({ syncNowPerDay: 5, maxPostsPerAnswer: 100 })
const saving = ref(false)

const GROUPS: { key: Group; title: string; intro: string }[] = [
  {
    key: 'DB_READ', title: 'Read from the PageLens database',
    intro: 'Answer from synced data only. They never contact Instagram and cost no API budget.',
  },
  {
    key: 'INSTAGRAM_READ', title: 'Read from Instagram (sync)',
    intro: 'Start or stop a sync: Instagram data is read and saved to the database. Nothing is posted or changed on '
      + 'Instagram, but a sync spends API budget. The config switch is PAGELENS_MCP_SYNC_TOOL (on by default).',
  },
  {
    key: 'INSTAGRAM_WRITE', title: 'Write to Instagram',
    intro: 'Reply, hide and publish on Instagram, always with a dry run first. They exist only when both '
      + 'PAGELENS_WRITE_ACTIONS_ENABLED and PAGELENS_MCP_WRITE_TOOLS are true; this page can switch them off, never on.',
  },
]
const ACCESS: Record<Tool['access'], { label: string; severity: string }> = {
  DB_READ: { label: 'Reads DB', severity: 'secondary' },
  INSTAGRAM_READ: { label: 'Reads Instagram', severity: 'info' },
  INSTAGRAM_WRITE: { label: 'Writes Instagram', severity: 'danger' },
}

const tools = computed(() => (overview.value?.tools ?? []) as Tool[])
function toolsOf(g: Group) {
  return tools.value.filter((t) => t.group === g)
}
const runtime = computed(() => overview.value?.runtime ?? {})

async function load() {
  try {
    overview.value = await call(api.GET('/api/mcp'))
    settings.value = overview.value.settings as Settings
    limits.value = { syncNowPerDay: settings.value.syncNowPerDay, maxPostsPerAnswer: settings.value.maxPostsPerAnswer }
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Could not load MCP settings', detail: String(e), life: 6000 })
  }
}

/** Saves a change (the server keeps the fields not sent) and reloads, so counts and switches stay true. */
async function save(patch: Schemas['McpSettingsRequest'], done?: string) {
  saving.value = true
  const { error, response } = await api.PUT('/api/mcp/settings', { body: patch })
  saving.value = false
  if (response.ok) {
    if (done) toast.add({ severity: 'success', summary: done, detail: 'Applies to Claude\'s next tool call.', life: 3000 })
  } else {
    toast.add({ severity: 'error', summary: 'Not saved', detail: (error as { detail?: string } | undefined)?.detail, life: 8000 })
  }
  await load()
}

function setTool(t: Tool, on: boolean) {
  if (!settings.value) return
  const off = new Set(settings.value.disabledTools)
  if (on) off.delete(t.name)
  else off.add(t.name)
  save({ disabledTools: [...off] })
}

function setGroup(g: Group, on: boolean) {
  if (!settings.value) return
  const off = new Set(settings.value.disabledTools)
  toolsOf(g).forEach((t) => (on ? off.delete(t.name) : off.add(t.name)))
  save({ disabledTools: [...off] }, on ? 'Group switched on' : 'Group switched off')
}

function visible(id?: number) {
  return id != null && !(settings.value?.hiddenAccounts ?? []).includes(id)
}

function setVisible(id: number | undefined, on: boolean) {
  if (id == null || !settings.value) return
  const hidden = new Set(settings.value.hiddenAccounts)
  if (on) hidden.delete(id)
  else hidden.add(id)
  save({ hiddenAccounts: [...hidden] })
}

const limitsChanged = computed(() => settings.value != null
  && (limits.value.syncNowPerDay !== settings.value.syncNowPerDay
    || limits.value.maxPostsPerAnswer !== settings.value.maxPostsPerAnswer))

function saveLimits() {
  save({ ...limits.value }, 'Limits saved')
}

function resetLimits() {
  const d = overview.value?.defaults
  save({ syncNowPerDay: d?.syncNowPerDay, maxPostsPerAnswer: d?.maxPostsPerAnswer }, 'Limits reset')
}

// ------------------------------------------------------------------ activity log

const PAGE = 100
const activity = ref<Schemas['McpCall'][]>([])
const activityLoading = ref(false)
const moreActivity = ref(false)
const toolFilter = ref<string | null>(null)
const outcomeFilter = ref<string | null>(null)
const OUTCOMES = [
  { label: 'ok', value: 'ok' },
  { label: 'invalid input', value: 'invalid' },
  { label: 'error', value: 'error' },
  { label: 'tool off', value: 'disabled' },
  { label: 'paused', value: 'paused' },
  { label: 'hidden account', value: 'hidden_account' },
  { label: 'daily limit', value: 'limit' },
]
const OUTCOME_SEVERITY: Record<string, string> = {
  ok: 'success', invalid: 'warn', error: 'danger', disabled: 'secondary', paused: 'secondary',
  hidden_account: 'secondary', limit: 'warn',
}

async function loadActivity(older = false) {
  activityLoading.value = true
  try {
    const before = older ? activity.value[activity.value.length - 1]?.createdAt : undefined
    const rows = await call(api.GET('/api/mcp/activity', {
      params: { query: { tool: toolFilter.value ?? undefined, outcome: outcomeFilter.value ?? undefined, before, limit: PAGE } },
    }))
    activity.value = older ? [...activity.value, ...rows] : rows
    moreActivity.value = rows.length === PAGE
  } catch (e) {
    toast.add({ severity: 'error', summary: 'Could not load MCP activity', detail: String(e), life: 6000 })
  } finally {
    activityLoading.value = false
  }
}

onMounted(() => {
  if (accounts.items.length === 0) accounts.load()
  load()
  loadActivity()
})
</script>

<template>
  <main class="pl-page">
    <h1>MCP</h1>
    <p class="pl-muted pl-intro">
      What Claude can do through the PageLens MCP server, and what it did. Changes apply to Claude's next tool call,
      without restarting Claude Desktop. A switched-off tool answers Claude with "turned off by the owner".
    </p>

    <template v-if="overview && settings">
      <section class="pl-card">
        <div class="pl-head">
          <h2>Status</h2>
          <label class="pl-switch">
            <ToggleSwitch :model-value="settings.paused" :disabled="saving"
              @update:model-value="(v: boolean) => save({ paused: v }, v ? 'All MCP tools paused' : 'MCP tools resumed')" />
            Pause all tools
          </label>
        </div>
        <Message v-if="settings.paused" severity="warn" :closable="false" size="small">
          Paused: every tool refuses, whatever its own switch says.
        </Message>
        <dl class="pl-dl">
          <dt>MCP server</dt>
          <dd v-if="runtime.startedAt">Last started {{ formatDateTime(runtime.startedAt) }}
            <span class="pl-muted">· version {{ runtime.version }}</span></dd>
          <dd v-else class="pl-muted">Hasn't started since this page was added. Claude Desktop starts it; restart Claude
            Desktop once so this page learns which tools the config allows.</dd>
          <dt>Config</dt>
          <dd>
            <Tag :value="runtime.syncToolEnabled === false ? 'Sync tools off' : 'Sync tools allowed'"
              :severity="runtime.syncToolEnabled === false ? 'secondary' : 'info'" />
            <Tag :value="runtime.writeToolsEnabled ? 'Write tools allowed' : 'Write tools off'"
              :severity="runtime.writeToolsEnabled ? 'danger' : 'secondary'" />
          </dd>
          <dt>Last tool call</dt>
          <dd>{{ overview.lastCallAt ? formatDateTime(overview.lastCallAt) : 'none in the last 30 days' }}</dd>
        </dl>
      </section>

      <div class="pl-two">
        <section class="pl-card">
          <h2>Accounts Claude can see</h2>
          <p class="pl-muted pl-small">
            A hidden account is left out of <code>list_accounts</code>, and its posts, comments and sync runs look
            like they don't exist.
          </p>
          <div v-for="a in accounts.items" :key="a.account?.id" class="pl-account">
            <Checkbox :input-id="`mcp-acc-${a.account?.id}`" binary :model-value="visible(a.account?.id)"
              :disabled="saving" @update:model-value="(v: boolean) => setVisible(a.account?.id, v)" />
            <label :for="`mcp-acc-${a.account?.id}`">@{{ a.account?.username }}</label>
            <Tag v-if="!visible(a.account?.id)" value="Hidden from Claude" severity="secondary" />
          </div>
          <p v-if="accounts.items.length === 0" class="pl-muted">No accounts connected.</p>
        </section>

        <section class="pl-card">
          <h2>Limits</h2>
          <div class="pl-form">
            <label>Syncs Claude may start per day
              <InputNumber v-model="limits.syncNowPerDay" :min="1" :max="100" size="small" show-buttons />
              <span class="pl-muted pl-small">{{ overview.syncsStartedToday }} started today</span>
            </label>
            <label>Max. posts per answer
              <InputNumber v-model="limits.maxPostsPerAnswer" :min="1" :max="100" size="small" show-buttons />
              <span class="pl-muted pl-small">list_posts, top/bottom posts, follows per post</span>
            </label>
          </div>
          <p class="pl-muted pl-small">
            Fewer posts per answer keeps Claude's context small; Claude is told when an answer was cut. Days follow
            your time zone. To stop syncs completely, switch off <code>sync_now</code> below.
          </p>
          <div class="pl-toolbar">
            <Button label="Save" icon="pi pi-check" size="small" :disabled="!limitsChanged" :loading="saving"
              @click="saveLimits" />
            <Button label="Reset to defaults" size="small" text @click="resetLimits" />
          </div>
        </section>
      </div>

      <section v-for="g in GROUPS" :key="g.key" class="pl-card">
        <div class="pl-head">
          <h2>{{ g.title }} <span class="pl-muted pl-small">{{ toolsOf(g.key).length }} tools</span></h2>
          <div>
            <Button label="All on" size="small" text :disabled="saving" @click="setGroup(g.key, true)" />
            <Button label="All off" size="small" text severity="secondary" :disabled="saving" @click="setGroup(g.key, false)" />
          </div>
        </div>
        <p class="pl-muted pl-small">{{ g.intro }}</p>
        <DataTable :value="toolsOf(g.key)" data-key="name" size="small" class="pl-tools">
          <Column header="On" style="width: 4rem">
            <template #body="{ data }">
              <ToggleSwitch :model-value="data.enabled" :disabled="saving" :aria-label="`Allow ${data.name}`"
                @update:model-value="(v: boolean) => setTool(data, v)" />
            </template>
          </Column>
          <Column header="Tool" style="width: 15rem">
            <template #body="{ data }">
              <code>{{ data.name }}</code>
              <div class="pl-muted pl-small">{{ data.title }}</div>
            </template>
          </Column>
          <Column header="What it does">
            <template #body="{ data }">
              {{ data.summary }}
              <div v-if="data.locked" class="pl-small pl-locked"><i class="pi pi-lock" /> {{ data.lockReason }}</div>
            </template>
          </Column>
          <Column header="Access" style="width: 9rem">
            <template #body="{ data }">
              <Tag :value="ACCESS[data.access as Tool['access']].label" :severity="ACCESS[data.access as Tool['access']].severity" />
            </template>
          </Column>
          <Column header="Calls (30 d)" class="pl-num" style="width: 7rem">
            <template #body="{ data }">{{ formatNumber(data.calls30d) }}</template>
          </Column>
          <Column header="Refused / failed" class="pl-num" style="width: 8rem">
            <template #body="{ data }">
              <span :class="{ 'pl-muted': !data.errors30d }">{{ formatNumber(data.errors30d) }}</span>
            </template>
          </Column>
          <Column header="Last used" style="width: 10rem">
            <template #body="{ data }">
              <span class="pl-small">{{ data.lastCalledAt ? formatDateTime(data.lastCalledAt) : '—' }}</span>
            </template>
          </Column>
        </DataTable>
      </section>
    </template>

    <section class="pl-card">
      <div class="pl-head">
        <h2>Activity</h2>
        <div class="pl-toolbar pl-flush">
          <Select v-model="toolFilter" :options="tools.map((t) => t.name)" placeholder="All tools" show-clear size="small"
            @change="loadActivity()" />
          <Select v-model="outcomeFilter" :options="OUTCOMES" option-label="label" option-value="value"
            placeholder="Any outcome" show-clear size="small" @change="loadActivity()" />
          <Button icon="pi pi-refresh" size="small" text aria-label="Refresh" :loading="activityLoading"
            @click="loadActivity()" />
        </div>
      </div>
      <p class="pl-muted pl-small">
        Every tool call Claude made, newest first, kept for 90 days. Arguments show ids and options only: reply text,
        captions and URLs are never stored.
      </p>
      <DataTable :value="activity" data-key="id" size="small" :loading="activityLoading" striped-rows>
        <Column header="Time" style="width: 11rem">
          <template #body="{ data }"><span class="pl-small">{{ formatDateTime(data.createdAt) }}</span></template>
        </Column>
        <Column header="Tool" style="width: 13rem"><template #body="{ data }"><code>{{ data.tool }}</code></template></Column>
        <Column header="Outcome" style="width: 9rem">
          <template #body="{ data }">
            <Tag :value="OUTCOMES.find((o) => o.value === data.outcome)?.label ?? data.outcome"
              :severity="OUTCOME_SEVERITY[data.outcome] ?? 'secondary'" />
          </template>
        </Column>
        <Column header="Arguments"><template #body="{ data }"><code class="pl-small">{{ data.args }}</code></template></Column>
        <Column header="Detail"><template #body="{ data }"><span class="pl-small">{{ data.detail }}</span></template></Column>
        <Column header="Time taken" class="pl-num" style="width: 7rem">
          <template #body="{ data }"><span class="pl-small">{{ data.durationMs != null ? `${data.durationMs} ms` : '—' }}</span></template>
        </Column>
        <Column header="Answer size" class="pl-num" style="width: 7rem">
          <template #body="{ data }">
            <span class="pl-small" v-tooltip.left="'Characters of text sent to Claude (images not counted)'">
              {{ data.resultChars != null ? formatNumber(data.resultChars) : '—' }}</span>
          </template>
        </Column>
        <template #empty><span class="pl-muted">No tool calls yet. They appear here once Claude uses PageLens.</span></template>
      </DataTable>
      <div v-if="moreActivity" class="pl-toolbar pl-more">
        <Button label="Load older" size="small" text :loading="activityLoading" @click="loadActivity(true)" />
      </div>
    </section>
  </main>
</template>

<style scoped>
.pl-intro {
  max-width: 60rem;
  margin: -0.5rem 0 1rem;
}
.pl-card {
  margin-bottom: 1rem;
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
code {
  font-size: 0.8rem;
}
.pl-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 1rem;
  flex-wrap: wrap;
}
.pl-switch {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
  font-size: 0.9rem;
}
.pl-dl {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: 0.4rem 1.25rem;
  margin: 0.5rem 0 0;
}
.pl-dl dt {
  color: var(--p-text-muted-color);
}
.pl-dl dd {
  margin: 0;
  display: flex;
  gap: 0.5rem;
  align-items: center;
  flex-wrap: wrap;
}
.pl-two {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 1rem;
  margin-bottom: 1rem;
}
.pl-two .pl-card {
  margin-bottom: 0;
}
.pl-account {
  display: flex;
  align-items: center;
  gap: 0.6rem;
  padding: 0.3rem 0;
}
.pl-form {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 0.75rem 1rem;
}
.pl-form label {
  display: flex;
  flex-direction: column;
  gap: 0.3rem;
  font-size: 0.85rem;
}
.pl-locked {
  margin-top: 0.25rem;
  color: var(--p-text-muted-color);
}
.pl-flush {
  margin-bottom: 0;
}
.pl-more {
  justify-content: center;
  margin: 0.5rem 0 0;
}
</style>
