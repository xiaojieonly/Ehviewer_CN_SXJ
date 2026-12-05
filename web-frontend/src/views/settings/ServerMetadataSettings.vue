<!--
  ServerMetadataSettings.vue — 统一设置面板「服务器 → 元数据巡检」页
  （docs/plan-2026-12-06-metadata-repair.md §5.2；路由 /settings/server/metadata）。

  页面只做三件事：
    ① 开关 + 节奏（settingsApi metadata 段，600ms 防抖 PUT，失败回滚）；
    ② 候选量与上一轮结果（metadataApi.getStatus，进页拉一次、跑完再拉）；
    ③ 两段式巡检：先 dry-run 抽样预览（metadataApi.preview，默认 100 条），
       再按实际统计确认提交真实巡检（metadataApi.repair → 轮询 jobsApi.getJob）。

  dry-run 与真实巡检共用同一套 worker——预览看到的就是「跑全量会改多少」的
  同口径量级，不是另写一套估算逻辑。

  **评论并在这页**（2026-12-06）：评论是元数据的一部分，同一次详情页就能拿全，
  不走第二套排程。页面里只有它的重抓窗口（commentRefreshDays）与到期量。
-->
<template>
  <div class="metadata-settings">
    <div class="metadata-settings__column">
      <header class="metadata-settings__header">
        <h1 class="metadata-settings__title">元数据巡检</h1>
        <span v-if="settings" class="metadata-settings__status" role="status">
          {{ settings.enabled ? '已启用' : '已停用' }}
        </span>
      </header>

      <!-- ═══ 巡检 ═══════════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="巡检" />
        <PrefCard>
          <PrefRow
            icon="magnify-dark"
            title="定期巡检"
            summary="按 gdata 批量补全历史条目缺失的译名/上传者/页数/标签；已有值不覆盖"
          >
            <AppSwitch
              :model-value="settings.enabled"
              aria-label="启用定期巡检"
              @update:model-value="toggleEnabled"
            />
          </PrefRow>
          <PrefRow
            icon="magnify-dark"
            title="间隔"
            summary="7 天足矣——元数据几乎不变，更密只是白打上游"
          >
            <AppSelect
              :model-value="String(settings.intervalMinutes)"
              :options="INTERVAL_OPTIONS"
              @update:model-value="onIntervalChange"
            />
          </PrefRow>
          <PrefRow
            icon="magnify-dark"
            title="回看窗口"
            summary="只扫最近改过的行（天）；0 = 全库。接住刚写完才落库的行"
          >
            <input
              v-model.number="lookbackDraft"
              type="number"
              min="0"
              max="365"
              step="1"
              class="metadata-settings__number"
              aria-label="回看窗口（天）"
              @change="commitLookback"
            />
          </PrefRow>
          <PrefRow
            icon="comment-dark"
            title="评论重抓窗口"
            summary="评论也是元数据，搭这趟巡检一起抓；它要逐条打详情页，所以间隔单独更稀"
          >
            <input
              v-model.number="commentDraft"
              type="number"
              min="1"
              max="365"
              step="1"
              class="metadata-settings__number"
              aria-label="评论重抓窗口（天）"
              @change="commitCommentWindow"
            />
          </PrefRow>
        </PrefCard>
      </section>

      <!-- ═══ 现状 ═══════════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="现状" />
        <PrefCard>
          <PrefRow icon="magnify-dark" title="待补条目" summary="按回看窗口统计的候选行数（下载库 / 历史库）">
            <span class="metadata-settings__value" aria-label="待补条目">
              {{ status ? status.downloadCandidates : '—' }} / {{ status ? status.historyCandidates : '—' }}
            </span>
          </PrefRow>
          <PrefRow icon="comment-dark" title="待重抓评论" summary="评论窗口到期的条目数——它们会改走详情页，是最贵的部分">
            <span class="metadata-settings__value" aria-label="待重抓评论">
              {{ status ? status.commentCandidates : '—' }}
            </span>
          </PrefRow>
          <PrefRow icon="magnify-dark" title="上一轮" summary="最近一次巡检的时间与结果">
            <span class="metadata-settings__value metadata-settings__value--wide">
              {{ lastScanText }}
            </span>
          </PrefRow>
          <PrefRow v-if="status?.lastResult" icon="magnify-dark" title="结果摘要" summary="由服务端在巡检结束时写入">
            <code class="metadata-settings__mono">{{ status.lastResult }}</code>
          </PrefRow>
        </PrefCard>
      </section>

      <!-- ═══ 立即巡检 ═══════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="立即巡检" />
        <PrefCard>
          <PrefRow
            icon="magnify-dark"
            title="第一段：抽样预览"
            summary="同步 dry-run 100 条，只读不写库——先看看量级"
          >
            <button
              type="button"
              class="metadata-settings__action"
              :disabled="previewing || running"
              @click="runPreview"
            >
              {{ previewing ? '预演中…' : '预演（dry-run）' }}
            </button>
          </PrefRow>

          <template v-if="preview">
            <PrefRow icon="magnify-dark" title="预览结果" summary="按该比例放大即为全量规模">
              <span class="metadata-settings__value metadata-settings__value--wide">
                查 {{ preview.rowsExamined }} 条，可补 {{ preview.rowsChanged }} 条 ·
                {{ fieldSummary(preview) || '无字段差异' }}
              </span>
            </PrefRow>
            <PrefRow icon="magnify-dark" title="第二段：确认应用" summary="真实写库；可重复执行（幂等，只补空位）">
              <button
                type="button"
                class="metadata-settings__action metadata-settings__action--primary"
                :disabled="running"
                @click="applyRepair"
              >
                {{ running ? '巡检中…' : '确认应用' }}
              </button>
            </PrefRow>
          </template>

          <p v-if="jobProgress !== null" class="metadata-settings__progress" role="status">
            {{ jobStage }} · {{ jobProgress }}%
          </p>
          <p v-if="runResult" class="metadata-settings__progress" role="status">
            完成：查 {{ runResult.rowsExamined }} 条，补 {{ runResult.rowsChanged }} 条，请求
            {{ runResult.requests }} 次{{ runResult.blocked ? '（熔断中，已跳过）' : '' }}
          </p>
        </PrefCard>
      </section>

      <p class="metadata-settings__note">
        巡检只补空位：译名为空、上传者为空、页数为 0、标签为空或被判断为与标题重复时才写入；
        打码标题（#gid）会被真实标题替换。缺 token 的行无法请求 API，计入 skipped。
        评论按自己的窗口到期；到期行改走详情页（hc=1），一趟把字段和评论都拿全。
      </p>
    </div>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="metadata-settings__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { metadataApi, type MetadataRepairStats, type MetadataScope } from '@/api/metadata'
import { jobsApi } from '@/api/jobs'
import { settingsApi, type MetadataSettingsUpdate, type Settings } from '@/api/settings'
import {
  AppSelect,
  AppSwitch,
  PrefCard,
  PrefRow,
  SectionHeader,
} from '@/components/form'

/* ------------------------------ option lists ----------------------------- */

const INTERVAL_OPTIONS = [
  { value: String(6 * 60), label: '6 小时' },
  { value: String(24 * 60), label: '1 天' },
  { value: String(2 * 24 * 60), label: '2 天' },
  { value: String(7 * 24 * 60), label: '7 天（推荐）' },
  { value: String(30 * 24 * 60), label: '30 天' },
]

/** 评论重抓窗口：以天为单位（下限 1），比字段巡检稀一档。 */
const COMMENT_MIN_DAYS = 1
const COMMENT_MAX_DAYS = 365

const SCOPE: MetadataScope = 'all'

/* --------------------------------- state --------------------------------- */

const settings = reactive<Required<MetadataSettingsUpdate>>({
  enabled: false,
  intervalMinutes: 7 * 24 * 60,
  lookbackDays: 7,
  commentRefreshDays: 7,
})
const lookbackDraft = ref(7)
const commentDraft = ref(7)
const status = ref<Awaited<ReturnType<typeof metadataApi.getStatus>> | null>(null)

const previewing = ref(false)
const preview = ref<MetadataRepairStats | null>(null)
const running = ref(false)
const jobProgress = ref<number | null>(null)
const jobStage = ref('巡检中')
const runResult = ref<MetadataRepairStats | null>(null)
let pollTimer: number | undefined

/* ------------------------------- persistence ----------------------------- */

let saveTimer: number | undefined
let pendingPayload: { metadata: MetadataSettingsUpdate } | null = null

/** 防抖 600ms PUT（与其余设置页同一节奏）。 */
function persist(): void {
  pendingPayload = {
    metadata: {
      enabled: settings.enabled,
      intervalMinutes: settings.intervalMinutes,
      lookbackDays: settings.lookbackDays,
      commentRefreshDays: settings.commentRefreshDays,
    },
  }
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    saveTimer = undefined
    const payload = pendingPayload
    pendingPayload = null
    if (payload) void save(payload)
  }, 600)
}

async function save(payload: { metadata: MetadataSettingsUpdate }): Promise<void> {
  try {
    await settingsApi.update(payload)
  } catch (error) {
    console.error('[ServerMetadataSettings] failed to persist', error)
    Object.assign(settings, payload.metadata)
    showSnack('无法在服务器上保存设置')
  }
}

/** 卸载前冲刷待提交的防抖保存。 */
function flushPendingSave(): void {
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = undefined
  const payload = pendingPayload
  pendingPayload = null
  if (payload) {
    settingsApi.update(payload).catch((error) => {
      console.error('[ServerMetadataSettings] failed to persist on unmount', error)
    })
  }
}

onBeforeUnmount(() => {
  flushPendingSave()
  if (snackTimer) window.clearTimeout(snackTimer)
  if (pollTimer) window.clearTimeout(pollTimer)
})

/* -------------------------------- handlers ------------------------------- */

function toggleEnabled(): void {
  settings.enabled = !settings.enabled
  persist()
}

function onIntervalChange(value: string | number): void {
  settings.intervalMinutes = Number(value)
  persist()
}

function commitLookback(): void {
  const parsed = Math.min(365, Math.max(0, Math.floor(lookbackDraft.value || 0)))
  lookbackDraft.value = parsed
  settings.lookbackDays = parsed
  persist()
}

function commitCommentWindow(): void {
  const parsed = Math.min(
    COMMENT_MAX_DAYS,
    Math.max(COMMENT_MIN_DAYS, Math.floor(commentDraft.value || COMMENT_MIN_DAYS)),
  )
  commentDraft.value = parsed
  settings.commentRefreshDays = parsed
  persist()
}

async function runPreview(): Promise<void> {
  previewing.value = true
  runResult.value = null
  try {
    preview.value = await metadataApi.preview(SCOPE, settings.lookbackDays || undefined)
  } catch (error) {
    console.error('[ServerMetadataSettings] preview failed', error)
    showSnack('预演失败——服务器不可达或 EH 熔断中')
  } finally {
    previewing.value = false
  }
}

async function applyRepair(): Promise<void> {
  running.value = true
  runResult.value = null
  jobProgress.value = 0
  try {
    const submitted = await metadataApi.repair({
      scope: SCOPE,
      sinceDays: settings.lookbackDays,
    })
    pollJob(submitted.jobId)
  } catch (error) {
    running.value = false
    jobProgress.value = null
    console.error('[ServerMetadataSettings] repair submit failed', error)
    showSnack('已有一个巡检任务在跑')
  }
}

/** 轮询任务直到终态（AdminIntegrity.reverify 同款）。 */
function pollJob(jobId: string): void {
  const tick = async (): Promise<void> => {
    try {
      const job = await jobsApi.getJob(jobId)
      if (job.state === 'COMPLETED' || job.state === 'FAILED') {
        running.value = false
        jobProgress.value = null
        if (job.state === 'FAILED') {
          showSnack(job.error ?? '巡检失败')
        } else {
          runResult.value = (job.result as MetadataRepairStats | null) ?? null
          preview.value = null
        }
        void loadStatus()
        return
      }
      jobStage.value = job.stage ?? '巡检中'
      jobProgress.value = Number.isFinite(job.percent) ? Math.round(job.percent) : 0
      pollTimer = window.setTimeout(() => void tick(), 1200)
    } catch (error) {
      console.error('[ServerMetadataSettings] poll failed', error)
      running.value = false
      jobProgress.value = null
    }
  }
  void tick()
}

/* --------------------------------- display -------------------------------- */

const lastScanText = computed(() => {
  if (!status.value?.lastScan) return '从未执行'
  return new Date(status.value.lastScan).toLocaleString()
})

function fieldSummary(stats: MetadataRepairStats): string {
  return Object.entries(stats.fields)
    .map(([field, count]) => `${field} ${count}`)
    .join(' / ')
}

/* --------------------------------- chrome --------------------------------- */

const snack = ref('')
let snackTimer: number | undefined

function showSnack(message: string): void {
  snack.value = message
  if (snackTimer) window.clearTimeout(snackTimer)
  snackTimer = window.setTimeout(() => {
    snack.value = ''
  }, 2600)
}

/* ---------------------------------- boot ---------------------------------- */

onMounted(() => {
  void loadSettings()
  void loadStatus()
})

async function loadSettings(): Promise<void> {
  try {
    const loaded: Settings = await settingsApi.get()
    // metadata 段可能缺省（旧服务器）——保留下面的本地缺省。
    if (loaded.metadata) {
      settings.enabled = loaded.metadata.enabled
      settings.intervalMinutes = loaded.metadata.intervalMinutes
      settings.lookbackDays = loaded.metadata.lookbackDays
      lookbackDraft.value = loaded.metadata.lookbackDays
      settings.commentRefreshDays = loaded.metadata.commentRefreshDays
      commentDraft.value = loaded.metadata.commentRefreshDays
    }
  } catch (error) {
    console.error('[ServerMetadataSettings] failed to load settings', error)
    showSnack('无法加载服务器设置')
  }
}

async function loadStatus(): Promise<void> {
  try {
    status.value = await metadataApi.getStatus()
  } catch (error) {
    // 状态卡失败不影响主流程。
    console.error('[ServerMetadataSettings] failed to load status', error)
  }
}
</script>

<style scoped>
.metadata-settings {
  min-height: 100%;
  background: var(--color-bg);
}

.metadata-settings__column {
  max-width: 760px;
  margin: 0 auto;
  padding: 4px var(--keyline-margin) calc(56px + var(--safe-area-bottom));
}

.metadata-settings__header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 16px 4px 4px;
}

.metadata-settings__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.metadata-settings__status {
  margin-left: auto;
  padding: 4px 12px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--color-accent) 14%, transparent);
  color: var(--text-color-theme-primary);
  font-size: clamp(11px, 12px, 14px);
  font-weight: 700;
  letter-spacing: 0.04em;
}

.metadata-settings__value {
  min-width: 48px;
  text-align: right;
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--text-color-primary);
}

.metadata-settings__value--wide {
  max-width: 320px;
  white-space: normal;
  text-align: right;
}

.metadata-settings__mono {
  max-width: 360px;
  overflow-wrap: anywhere;
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
}

.metadata-settings__number {
  width: 96px;
  max-width: 100%;
  padding: 6px 10px;
  border: 1px solid var(--color-outline, var(--color-divider));
  border-radius: var(--field-radius, 4px);
  background: transparent;
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-primary);
  caret-color: var(--color-accent);
}

.metadata-settings__number:focus {
  border-color: var(--color-primary);
  outline: none;
}

.metadata-settings__action {
  margin-left: auto;
  padding: 6px 16px;
  border: 1px solid var(--color-outline, var(--color-divider));
  border-radius: var(--field-radius, 4px);
  background: transparent;
  color: var(--text-color-primary);
  font-size: clamp(12px, 13px, 15px);
  font-weight: 700;
  cursor: pointer;
  transition: border-color 150ms var(--ease-decelerate-quart);
}

.metadata-settings__action:hover:not(:disabled) {
  border-color: var(--color-primary);
}

.metadata-settings__action:disabled {
  opacity: 0.38;
  cursor: default;
}

.metadata-settings__action--primary {
  border-color: var(--color-primary);
  color: var(--text-color-theme-primary);
}

.metadata-settings__progress {
  margin: 0;
  padding: 10px var(--keyline-margin, 16px);
  font-size: clamp(12px, 13px, 15px);
  font-variant-numeric: tabular-nums;
  color: var(--color-light-green-600, #7cb342);
}

.metadata-settings__note {
  margin: 18px 4px 0;
  font-size: clamp(11px, 12px, 14px);
  line-height: 1.5;
  color: var(--text-color-secondary);
}

/* --------------------------------- snackbar ------------------------------- */

.metadata-settings__snackbar {
  position: fixed;
  left: 50%;
  bottom: calc(24px + var(--safe-area-bottom));
  translate: -50% 0;
  z-index: 300;
  max-width: min(480px, calc(100vw - 32px));
  padding: 12px 20px;
  border-radius: var(--card-radius);
  background: var(--gallery-slider-background);
  color: var(--color-white);
  font-size: clamp(13px, 14px, 16px);
  box-shadow: 0 4px 12px var(--shadow-color);
}

.snack-enter-active,
.snack-leave-active {
  transition: opacity 200ms var(--ease-decelerate-quart);
}

.snack-enter-from,
.snack-leave-to {
  opacity: 0;
}
</style>
