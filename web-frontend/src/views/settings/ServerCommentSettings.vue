<!--
  ServerCommentSettings.vue — 统一设置面板「服务器 → 评论抓取」页
  （docs/plan-2026-12-06-comment-capture.md §5.2；路由 /settings/server/comment）。

  与元数据巡检页的分工：那边补的是**元数据**（gdata 批量，25 条/请求），这边补的是
  **评论**（一个 gid 一个详情页），成本差一个数量级，所以开关默认关、节奏默认 7 天、
  且独立成页。页面只做三件事：
    ① 开关 + 节奏（settingsApi comment 段，600ms 防抖 PUT，失败回滚）；
    ② 到期候选量与上一轮结果（commentApi.getStatus，进页拉一次、跑完再拉）；
    ③ 手动全量刷新（commentApi.refresh → 轮询 jobsApi.getJob）。
-->
<template>
  <div class="comment-settings">
    <div class="comment-settings__column">
      <header class="comment-settings__header">
        <h1 class="comment-settings__title">评论抓取</h1>
        <span v-if="settings" class="comment-settings__status" role="status">
          {{ settings.enabled ? '已启用' : '已停用' }}
        </span>
      </header>

      <!-- ═══ 巡检 ═══════════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="巡检" />
        <PrefCard>
          <PrefRow
            icon="comment-dark"
            title="定期抓取评论"
            summary="按 gid 打详情页（hc=1）整组抓取评论落库；详情页此后从库里读，断网也有"
          >
            <AppSwitch
              :model-value="settings.enabled"
              aria-label="启用定期抓取评论"
              @update:model-value="toggleEnabled"
            />
          </PrefRow>
          <PrefRow
            icon="comment-dark"
            title="间隔"
            summary="评论变化慢，且每条要一次详情页请求——比元数据贵，默认 7 天"
          >
            <AppSelect
              :model-value="String(settings.refreshDays)"
              :options="INTERVAL_OPTIONS"
              @update:model-value="onIntervalChange"
            />
          </PrefRow>
        </PrefCard>
      </section>

      <!-- ═══ 现状 ═══════════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="现状" />
        <PrefCard>
          <PrefRow icon="comment-dark" title="到期条目" summary="超过刷新间隔、等待重抓的 gid 数">
            <span class="comment-settings__value" aria-label="到期条目">
              {{ status ? status.due : '—' }}
            </span>
          </PrefRow>
          <PrefRow icon="comment-dark" title="上一轮" summary="最近一次巡检的时间与结果">
            <span class="comment-settings__value comment-settings__value--wide">
              {{ lastScanText }}
            </span>
          </PrefRow>
          <PrefRow
            v-if="status?.lastResult"
            icon="comment-dark"
            title="结果摘要"
            summary="由服务端在巡检结束时写入"
          >
            <code class="comment-settings__mono">{{ status.lastResult }}</code>
          </PrefRow>
        </PrefCard>
      </section>

      <!-- ═══ 立即刷新 ═══════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="立即刷新" />
        <PrefCard>
          <PrefRow
            icon="comment-dark"
            title="全量刷新一次"
            summary="忽略节流，按下载 → 历史顺序把所有已知条目抓一遍"
          >
            <button
              type="button"
              class="comment-settings__action"
              :disabled="running"
              @click="refreshNow"
            >
              {{ running ? '刷新中…' : '立即刷新' }}
            </button>
          </PrefRow>

          <p v-if="jobProgress !== null" class="comment-settings__progress" role="status">
            {{ jobStage }} · {{ jobProgress }}%
          </p>
          <p v-if="runResult" class="comment-settings__progress" role="status">
            完成：{{ runResult }}
          </p>
        </PrefCard>
      </section>

      <p class="comment-settings__note">
        评论存在本地库，与站点评论 id 对齐后整组替换：上游删掉的评论本地也会消失，
        但**自己发的留言**（commentId &lt; 0）不参与替换，始终保留。
        缺 token 的条目无法请求详情页，计入 skipped。
      </p>
    </div>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="comment-settings__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { commentApi, type CommentRefreshStatus } from '@/api/comment'
import { jobsApi } from '@/api/jobs'
import { settingsApi, type CommentSettingsUpdate, type Settings } from '@/api/settings'
import {
  AppSelect,
  AppSwitch,
  PrefCard,
  PrefRow,
  SectionHeader,
} from '@/components/form'

/* ------------------------------ option lists ----------------------------- */

const INTERVAL_OPTIONS = [
  { value: '1', label: '1 天' },
  { value: '3', label: '3 天' },
  { value: '7', label: '7 天（推荐）' },
  { value: '30', label: '30 天' },
]

/* --------------------------------- state --------------------------------- */

const settings = reactive<Required<CommentSettingsUpdate>>({
  enabled: false,
  refreshDays: 7,
})
const status = ref<CommentRefreshStatus | null>(null)

const running = ref(false)
const jobProgress = ref<number | null>(null)
const jobStage = ref('刷新中')
const runResult = ref<string | null>(null)
let pollTimer: number | undefined

/* ------------------------------- persistence ----------------------------- */

let saveTimer: number | undefined
let pendingPayload: { comment: CommentSettingsUpdate } | null = null

/** 防抖 600ms PUT（与其余设置页同一节奏）。 */
function persist(): void {
  pendingPayload = {
    comment: {
      enabled: settings.enabled,
      refreshDays: settings.refreshDays,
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

async function save(payload: { comment: CommentSettingsUpdate }): Promise<void> {
  try {
    await settingsApi.update(payload)
  } catch (error) {
    console.error('[ServerCommentSettings] failed to persist', error)
    Object.assign(settings, payload.comment)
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
      console.error('[ServerCommentSettings] failed to persist on unmount', error)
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
  settings.refreshDays = Number(value)
  persist()
}

async function refreshNow(): Promise<void> {
  running.value = true
  runResult.value = null
  jobProgress.value = 0
  try {
    const submitted = await commentApi.refresh()
    pollJob(submitted.jobId)
  } catch (error) {
    running.value = false
    jobProgress.value = null
    console.error('[ServerCommentSettings] refresh submit failed', error)
    showSnack('已有一个刷新任务在跑')
  }
}

/** 轮询任务直到终态（ServerMetadataSettings.pollJob 同款）。 */
function pollJob(jobId: string): void {
  const tick = async (): Promise<void> => {
    try {
      const job = await jobsApi.getJob(jobId)
      if (job.state === 'COMPLETED' || job.state === 'FAILED') {
        running.value = false
        jobProgress.value = null
        if (job.state === 'FAILED') {
          showSnack(job.error ?? '刷新失败')
        } else {
          runResult.value = (job.result as string | null) ?? '已完成'
        }
        void loadStatus()
        return
      }
      jobStage.value = job.stage ?? '刷新中'
      jobProgress.value = Number.isFinite(job.percent) ? Math.round(job.percent) : 0
      pollTimer = window.setTimeout(() => void tick(), 1200)
    } catch (error) {
      console.error('[ServerCommentSettings] poll failed', error)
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
    // comment 段可能缺省（旧服务器）——保留下面的本地缺省。
    if (loaded.comment) {
      settings.enabled = loaded.comment.enabled
      settings.refreshDays = loaded.comment.refreshDays
    }
  } catch (error) {
    console.error('[ServerCommentSettings] failed to load settings', error)
    showSnack('无法加载服务器设置')
  }
}

async function loadStatus(): Promise<void> {
  try {
    status.value = await commentApi.getStatus()
  } catch (error) {
    // 状态卡失败不影响主流程。
    console.error('[ServerCommentSettings] failed to load status', error)
  }
}
</script>

<style scoped>
.comment-settings {
  min-height: 100%;
  background: var(--color-bg);
}

.comment-settings__column {
  max-width: 760px;
  margin: 0 auto;
  padding: 4px var(--keyline-margin) calc(56px + var(--safe-area-bottom));
}

.comment-settings__header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 16px 4px 4px;
}

.comment-settings__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.comment-settings__status {
  margin-left: auto;
  padding: 4px 12px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--color-accent) 14%, transparent);
  color: var(--text-color-theme-primary);
  font-size: clamp(11px, 12px, 14px);
  font-weight: 700;
  letter-spacing: 0.04em;
}

.comment-settings__value {
  min-width: 48px;
  text-align: right;
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--text-color-primary);
}

.comment-settings__value--wide {
  max-width: 320px;
  white-space: normal;
  text-align: right;
}

.comment-settings__mono {
  max-width: 360px;
  overflow-wrap: anywhere;
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
}

.comment-settings__action {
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

.comment-settings__action:hover:not(:disabled) {
  border-color: var(--color-primary);
}

.comment-settings__action:disabled {
  opacity: 0.38;
  cursor: default;
}

.comment-settings__progress {
  margin: 0;
  padding: 10px var(--keyline-margin, 16px);
  font-size: clamp(12px, 13px, 15px);
  font-variant-numeric: tabular-nums;
  color: var(--color-light-green-600, #7cb342);
}

.comment-settings__note {
  margin: 18px 4px 0;
  font-size: clamp(11px, 12px, 14px);
  line-height: 1.5;
  color: var(--text-color-secondary);
}

/* --------------------------------- snackbar ------------------------------- */

.comment-settings__snackbar {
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
