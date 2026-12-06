<!--
  SubscriptionInboxView.vue — 订阅规则的候选记录（autoharvest plan-2026-11-29 §5）。

  2026-12 起收件箱**不再是中转站**：规则命中的作品由 SubscriptionRefreshService
  直接落下载目录（含 AMBIGUOUS——判定仍记 PENDING 留给后续 LLM 精判，行已经
  在下载里了）。本页因此退化为「规则看到了什么」的可查账本，由「订阅规则」
  页头部的「候选记录」链接进入；路由 /subscription-inbox 保留以兼容旧书签。

  候选画廊流（规则命中 / LLM 甄别 / 手动添加），三段：

    ① 状态过滤（AppSegmented：待处理 / 已接受 / 已忽略）+ 刷新；
    ② 候选列表（分页 20/页）：封面（站点资源走 /api/v1/image/proxy 代理）、
       标题+日文标题、标签、判定徽标（verdict + confidence + source）、
       LLM 理由（rationale）、行操作——一键下载 / 收藏 / 忽略 / 手动判定；
    ③ 实时进度：useWebSocket().subscribeJobs 监听 SUBSCRIPTION_REFRESH /
       LLM_TRIAGE 两类 Job 的 started/progress/completed/failed——进行中
       显示进度条，job.completed 后静默重拉列表。

  字段名对齐后端契约（CandidateDto：gid/token/title/titleJpn/simpleTags/
  category/rating/pages/source/verdict/confidence/rationale/model/costTokens/
  createdAt/actedOn；thumb 为前端侧扩展假设——契约枚举未列，缺失时渲染占位）。
-->
<template>
  <div class="inbox">
    <div class="inbox__column">
      <header class="inbox__header">
        <h1 class="inbox__title">候选记录</h1>
        <button
          type="button"
          class="inbox__refresh"
          aria-label="刷新列表"
          :disabled="loading"
          @click="refresh(true)"
        >
          <AppIcon name="refresh-dark" size="18px" />
        </button>
      </header>

      <!-- 状态过滤 + 甄别触发 -->
      <div class="inbox__toolbar">
        <AppSegmented
          :model-value="state"
          :options="STATE_OPTIONS"
          aria-label="候选状态过滤"
          @update:model-value="onStateChange"
        />
        <button
          type="button"
          class="inbox__action"
          :disabled="triageRunning"
          @click="runTriage"
        >
          {{ triageRunning ? '甄别中…' : '立即甄别' }}
        </button>
      </div>

      <!-- 进行中 Job 进度条 -->
      <div v-if="activeJob" class="inbox__job" role="status">
        <div class="inbox__job-head">
          <span class="inbox__job-label">{{ jobLabel }}</span>
          <span class="inbox__job-percent" v-if="activeJob.percent !== undefined">
            {{ Math.round(activeJob.percent) }}%
          </span>
        </div>
        <div class="inbox__job-track">
          <div
            class="inbox__job-fill"
            :style="{ width: `${Math.min(100, Math.max(0, activeJob.percent ?? 0))}%` }"
          />
        </div>
        <p v-if="activeJob.stage" class="inbox__job-stage">{{ activeJob.stage }}</p>
        <p v-if="activeJob.error" class="inbox__job-error" role="alert">{{ activeJob.error }}</p>
      </div>

      <!-- 错误条 -->
      <p v-if="error" class="inbox__error" role="alert">{{ error }}</p>

      <!-- 候选列表 -->
      <div v-if="loading && items.length === 0" class="inbox__empty">加载中…</div>
      <div v-else-if="items.length === 0" class="inbox__empty">暂无候选记录</div>

      <ul v-else class="inbox__list">
        <li v-for="item in items" :key="`${item.gid}-${item.token}`" class="inbox__item">
          <!-- 封面（站点资源经代理；失败退化为占位图标） -->
          <button type="button" class="inbox__thumb" @click="openGallery(item)">
            <img
              v-if="thumbSrc(item) && !thumbFailed[item.gid]"
              :src="thumbSrc(item)"
              :alt="item.title ?? ''"
              loading="lazy"
              @error="thumbFailed[item.gid] = true"
            />
            <AppIcon v-else name="archive-hh-primary" size="28px" />
          </button>

          <div class="inbox__body">
            <div class="inbox__title-row">
              <button type="button" class="inbox__title" @click="openGallery(item)">
                {{ item.title || `画廊 #${item.gid}` }}
              </button>
              <span
                v-if="item.verdict"
                class="inbox__badge"
                :class="verdictBadgeClass(item.verdict)"
              >
                {{ verdictLabel(item.verdict) }}
                <template v-if="item.confidence !== null && item.confidence !== undefined">
                  {{ Math.round(item.confidence * 100) }}%
                </template>
              </span>
              <span v-if="item.source" class="inbox__badge inbox__badge--muted">
                {{ sourceLabel(item.source) }}
              </span>
            </div>

            <p v-if="item.titleJpn" class="inbox__subtitle">{{ item.titleJpn }}</p>

            <div v-if="item.simpleTags?.length" class="inbox__tags">
              <span v-for="tag in item.simpleTags.slice(0, 8)" :key="tag" class="inbox__tag">
                {{ tag }}
              </span>
            </div>

            <p v-if="item.rationale" class="inbox__rationale">{{ item.rationale }}</p>

            <div class="inbox__meta">
              <span v-if="item.pages">共 {{ item.pages }} 页</span>
              <span v-if="item.createdAt">{{ formatTime(item.createdAt) }}</span>
            </div>

            <div class="inbox__actions">
              <button
                type="button"
                class="inbox__action inbox__action--primary"
                :disabled="busyGids.has(item.gid)"
                @click="downloadCandidate(item)"
              >
                加入下载
              </button>
              <button
                type="button"
                class="inbox__action"
                :disabled="busyGids.has(item.gid)"
                @click="favoriteCandidate(item)"
              >
                收藏
              </button>
              <button
                type="button"
                class="inbox__action inbox__action--danger"
                :disabled="busyGids.has(item.gid) || item.verdict === 'REJECT'"
                @click="decideCandidate(item, 'reject')"
              >
                忽略
              </button>
              <button
                type="button"
                class="inbox__action"
                :disabled="busyGids.has(item.gid)"
                @click="decideCandidate(item, 'accept')"
              >
                接受
              </button>
            </div>
          </div>
        </li>
      </ul>

      <!-- 分页条 -->
      <nav
        v-if="pageCount > 1"
        class="inbox__pagination"
        aria-label="候选分页"
      >
        <button
          type="button"
          class="inbox__page-btn"
          aria-label="上一页"
          :disabled="page <= 0"
          @click="goPage(-1)"
        >
          上一页
        </button>
        <span class="inbox__page-info">
          第 {{ page + 1 }} / {{ pageCount }} 页 · {{ total }} 条
        </span>
        <button
          type="button"
          class="inbox__page-btn"
          aria-label="下一页"
          :disabled="page >= pageCount - 1"
          @click="goPage(1)"
        >
          下一页
        </button>
      </nav>
    </div>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="inbox__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppIcon from '@/components/atoms/AppIcon.vue'
import { AppSegmented } from '@/components/form'
import { type CandidateDto, type CandidateState, subscriptionApi } from '@/api/subscription'
import { triageApi } from '@/api/triage'
import { favoriteApi } from '@/api/favorite'
import { downloadApi } from '@/api/download'
import { subscribeJobs, type JobWsEnvelope, type JobWsPayload } from '@/composables/useWebSocket'
import { rewriteSiteAssetUrl } from '@/utils/siteAsset'

/* ------------------------------ constants -------------------------------- */

const PAGE_SIZE = 20

const STATE_OPTIONS: Array<{ value: CandidateState; label: string }> = [
  { value: 'pending', label: '待处理' },
  { value: 'accepted', label: '已接受' },
  { value: 'rejected', label: '已忽略' },
  { value: 'skip', label: '跳过' },
]

const VERDICT_LABELS: Record<string, string> = {
  ACCEPT: '接受',
  REJECT: '拒绝',
  SKIP: '跳过',
  PENDING: '待定',
}

const SOURCE_LABELS: Record<string, string> = {
  rule: '规则',
  llm: 'LLM',
  manual: '手动',
}

const JOB_TYPE_LABELS: Record<string, string> = {
  SUBSCRIPTION_REFRESH: '订阅刷新',
  LLM_TRIAGE: 'LLM 甄别',
}

/** 收件箱关心的 Job 类型（其余类型忽略）。 */
const INBOX_JOB_TYPES = new Set<string>(['SUBSCRIPTION_REFRESH', 'LLM_TRIAGE'])

function verdictLabel(verdict: string): string {
  return VERDICT_LABELS[verdict] ?? verdict
}

function verdictBadgeClass(verdict: string): string {
  return `inbox__badge--${verdict.toLowerCase()}`
}

function sourceLabel(source: string): string {
  return SOURCE_LABELS[source] ?? source
}

/** epoch millis → 本地时间；0/空显示「—」。 */
function formatTime(ts: number): string {
  if (!ts) return '—'
  return new Date(ts).toLocaleString('zh-CN', { hour12: false })
}

/* --------------------------------- state ---------------------------------- */

const router = useRouter()

const state = ref<CandidateState>('pending')
const items = ref<CandidateDto[]>([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const error = ref<string | null>(null)

const thumbFailed = reactive<Record<number, boolean>>({})
const busyGids = ref(new Set<number>())

const pageCount = computed(() => Math.max(1, Math.ceil(total.value / PAGE_SIZE)))

/* ------------------------------ data loading ------------------------------ */

async function refresh(resetPage = false): Promise<void> {
  if (resetPage) page.value = 0
  loading.value = true
  error.value = null
  try {
    const res = await subscriptionApi.candidates(state.value, page.value, PAGE_SIZE)
    items.value = res.data ?? []
    total.value = res.total ?? 0
  } catch (err) {
    console.error('[SubscriptionInbox] failed to load candidates', err)
    error.value = '加载候选列表失败'
  } finally {
    loading.value = false
  }
}

function onStateChange(value: string | number): void {
  state.value = value as CandidateState
  page.value = 0
  void refresh()
}

function goPage(delta: number): void {
  const next = page.value + delta
  if (next < 0 || next > pageCount.value - 1) return
  page.value = next
  void refresh()
}

/* ------------------------------ thumb proxy ------------------------------- */

/** 封面 src：站点资源 → 代理（&w=240 ≈ 3x 密度）；非站点 URL 原样；空 → ''。 */
function thumbSrc(item: CandidateDto): string {
  const raw = item.thumb
  if (!raw) return ''
  const rewritten = rewriteSiteAssetUrl(raw)
  if (!rewritten) return ''
  return `${rewritten}&w=240`
}

/* ------------------------------ row actions ------------------------------- */

function openGallery(item: CandidateDto): void {
  void router.push({ name: 'GalleryDetail', params: { gid: String(item.gid) }, query: { token: item.token } })
}

/**
 * 加入下载：downloadApi.add（后端 addDownload 幂等——活行返回 false 不重复添加）。
 * 规则命中时下载已经自动落了，这里主要给「手动添加/以前漏掉的」补一脚。
 */
async function downloadCandidate(item: CandidateDto): Promise<void> {
  if (busyGids.value.has(item.gid)) return
  busyGids.value.add(item.gid)
  try {
    const added = await downloadApi.add(item.gid, item.token, item.title ?? null, item.thumb ?? null)
    // add 成功后不立即 start——服务器排队即够，避免并发风暴。
    showSnack(added ? '已加入下载队列' : '已经在下载里了')
    void refresh()
  } catch (err) {
    console.error('[SubscriptionInbox] failed to queue download', err)
    showSnack('加入下载队列失败')
  } finally {
    busyGids.value.delete(item.gid)
  }
}

/** 收藏：favoriteApi.addFavorite。 */
async function favoriteCandidate(item: CandidateDto): Promise<void> {
  if (busyGids.value.has(item.gid)) return
  busyGids.value.add(item.gid)
  try {
    await favoriteApi.addFavorite(item.gid, item.token)
    showSnack('已收藏')
  } catch (err) {
    console.error('[SubscriptionInbox] failed to favorite', err)
    showSnack('收藏失败')
  } finally {
    busyGids.value.delete(item.gid)
  }
}

/** 手动判定覆写（triage/decide）。 */
async function decideCandidate(item: CandidateDto, verdict: 'accept' | 'reject'): Promise<void> {
  if (busyGids.value.has(item.gid)) return
  busyGids.value.add(item.gid)
  try {
    await triageApi.decide(item.gid, { verdict })
    showSnack(verdict === 'accept' ? '已标记接受' : '已忽略')
    void refresh()
  } catch (err) {
    console.error('[SubscriptionInbox] failed to decide', err)
    showSnack('操作失败')
  } finally {
    busyGids.value.delete(item.gid)
  }
}

/* ------------------------------ triage trigger ---------------------------- */

const triageRunning = ref(false)

async function runTriage(): Promise<void> {
  if (triageRunning.value) return
  triageRunning.value = true
  try {
    await triageApi.run()
    showSnack('已提交甄别任务')
  } catch (err) {
    console.error('[SubscriptionInbox] failed to run triage', err)
    showSnack('提交甄别任务失败')
  } finally {
    triageRunning.value = false
  }
}

/* ------------------------------ WS job progress ---------------------------- */

const activeJob = ref<JobWsPayload | null>(null)
let unsubscribeJobs: (() => void) | null = null

const jobLabel = computed(() => {
  if (!activeJob.value) return ''
  return JOB_TYPE_LABELS[activeJob.value.type] ?? activeJob.value.type
})

function onJobEvent(event: JobWsEnvelope): void {
  const payload = event.payload
  if (!payload || !INBOX_JOB_TYPES.has(payload.type)) return

  switch (event.type) {
    case 'job.started':
      activeJob.value = { ...payload }
      break
    case 'job.progress':
      if (activeJob.value?.jobId === payload.jobId) {
        activeJob.value = { ...activeJob.value, ...payload }
      }
      break
    case 'job.completed':
    case 'job.failed':
      if (activeJob.value?.jobId === payload.jobId) {
        activeJob.value = null
        // 静默重拉列表（不重置分页）。
        void refresh()
      }
      break
  }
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
  void refresh()
  // App.vue 壳已持有 WS 连接；这里只挂订阅（模块级 subscribeJobs 不需要
  // useWebSocket() 实例——registry 在 CONNECTED 回调里统一 resubscribe）。
  unsubscribeJobs = subscribeJobs(onJobEvent)
})

onBeforeUnmount(() => {
  unsubscribeJobs?.()
  unsubscribeJobs = null
  if (snackTimer) window.clearTimeout(snackTimer)
})
</script>

<style scoped>
.inbox {
  min-height: 100%;
  background: var(--color-bg);
}

.inbox__column {
  max-width: 860px;
  margin: 0 auto;
  padding: 4px var(--keyline-margin) calc(56px + var(--safe-area-bottom));
}

/* ---------------------------------- header --------------------------------- */

.inbox__header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 16px 4px 4px;
}

.inbox__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.inbox__refresh {
  margin-left: auto;
  padding: 6px;
  border: 1px solid var(--color-outline, var(--color-divider));
  border-radius: 50%;
  background: transparent;
  color: var(--text-color-primary);
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}

.inbox__refresh:disabled {
  opacity: 0.38;
  cursor: default;
}

/* --------------------------------- toolbar --------------------------------- */

.inbox__toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  padding: 12px 4px;
}

/* ------------------------------ job progress ------------------------------- */

.inbox__job {
  margin: 0 4px 12px;
  padding: 12px 16px;
  border-radius: var(--card-radius);
  background: color-mix(in srgb, var(--color-accent) 8%, transparent);
}

.inbox__job-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.inbox__job-label {
  font-size: clamp(12px, 13px, 15px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.inbox__job-percent {
  margin-left: auto;
  font-size: clamp(11px, 12px, 14px);
  font-variant-numeric: tabular-nums;
  color: var(--text-color-secondary);
}

.inbox__job-track {
  margin-top: 6px;
  height: 4px;
  border-radius: 2px;
  background: color-mix(in srgb, var(--text-color-secondary) 18%, transparent);
  overflow: hidden;
}

.inbox__job-fill {
  height: 100%;
  border-radius: 2px;
  background: var(--color-primary);
  transition: width 300ms var(--ease-decelerate-quart);
}

.inbox__job-stage {
  margin: 6px 0 0;
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
}

.inbox__job-error {
  margin: 6px 0 0;
  font-size: clamp(11px, 12px, 14px);
  color: var(--color-error, #b00020);
}

/* ---------------------------------- error ---------------------------------- */

.inbox__error {
  margin: 8px 4px;
  font-size: clamp(12px, 13px, 15px);
  color: var(--color-error, #b00020);
}

/* ---------------------------------- list ----------------------------------- */

.inbox__empty {
  padding: 40px 16px;
  text-align: center;
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-secondary);
}

.inbox__list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.inbox__item {
  display: flex;
  gap: 12px;
  padding: 12px 16px;
  border-radius: var(--card-radius);
  background: var(--color-background-floating, var(--color-bg));
  box-shadow: 0 1px 3px var(--shadow-color);
}

.inbox__thumb {
  flex: 0 0 80px;
  width: 80px;
  height: 120px;
  border: none;
  border-radius: var(--field-radius, 4px);
  background: color-mix(in srgb, var(--text-color-secondary) 10%, transparent);
  overflow: hidden;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 0;
}

.inbox__thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.inbox__body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.inbox__title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 8px;
}

.inbox__title {
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  border: none;
  background: transparent;
  padding: 0;
  font-size: clamp(13px, 14px, 16px);
  font-weight: 600;
  color: var(--text-color-primary);
  cursor: pointer;
  text-align: left;
}

.inbox__title:hover {
  color: var(--color-primary);
}

.inbox__subtitle {
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
}

.inbox__badge {
  flex: 0 0 auto;
  padding: 2px 8px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--color-accent) 12%, transparent);
  color: var(--text-color-theme-primary);
  font-size: clamp(10px, 11px, 13px);
  font-weight: 700;
  letter-spacing: 0.02em;
}

.inbox__badge--muted {
  background: color-mix(in srgb, var(--text-color-secondary) 14%, transparent);
  color: var(--text-color-secondary);
}

.inbox__badge--accept {
  background: color-mix(in srgb, var(--color-light-green-600, #7cb342) 16%, transparent);
  color: var(--color-light-green-600, #7cb342);
}

.inbox__badge--reject {
  background: color-mix(in srgb, var(--color-error, #b00020) 12%, transparent);
  color: var(--color-error, #b00020);
}

.inbox__badge--skip,
.inbox__badge--pending {
  background: color-mix(in srgb, var(--text-color-secondary) 14%, transparent);
  color: var(--text-color-secondary);
}

.inbox__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.inbox__tag {
  padding: 1px 6px;
  border-radius: 3px;
  background: color-mix(in srgb, var(--text-color-secondary) 8%, transparent);
  font-size: clamp(10px, 11px, 13px);
  color: var(--text-color-secondary);
}

.inbox__rationale {
  margin: 0;
  font-size: clamp(11px, 12px, 14px);
  line-height: 1.4;
  color: var(--text-color-secondary);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.inbox__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
  font-variant-numeric: tabular-nums;
}

/* --------------------------------- actions --------------------------------- */

.inbox__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 4px;
}

.inbox__action {
  padding: 4px 12px;
  border: 1px solid var(--color-outline, var(--color-divider));
  border-radius: var(--field-radius, 4px);
  background: transparent;
  color: var(--text-color-primary);
  font-size: clamp(11px, 12px, 14px);
  font-weight: 700;
  cursor: pointer;
  transition: border-color 150ms var(--ease-decelerate-quart);
}

.inbox__action:hover:not(:disabled) {
  border-color: var(--color-primary);
}

.inbox__action:disabled {
  opacity: 0.38;
  cursor: default;
}

.inbox__action--primary {
  border-color: var(--color-primary);
  color: var(--color-primary);
}

.inbox__action--danger {
  border-color: color-mix(in srgb, var(--color-error, #b00020) 45%, transparent);
  color: var(--color-error, #b00020);
}

/* -------------------------------- pagination ------------------------------- */

.inbox__pagination {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 16px 4px;
}

.inbox__page-btn {
  padding: 4px 12px;
  border: 1px solid var(--color-outline, var(--color-divider));
  border-radius: var(--field-radius, 4px);
  background: transparent;
  color: var(--text-color-primary);
  font-size: clamp(11px, 12px, 14px);
  cursor: pointer;
}

.inbox__page-btn:disabled {
  opacity: 0.38;
  cursor: default;
}

.inbox__page-info {
  font-size: clamp(11px, 12px, 14px);
  color: var(--text-color-secondary);
  font-variant-numeric: tabular-nums;
}

/* --------------------------------- snackbar -------------------------------- */

.inbox__snackbar {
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
  transition:
    opacity var(--duration-scene-opacity) var(--ease-decelerate-quart),
    translate var(--duration-scene-translate) var(--ease-decelerate-quint);
}

.snack-enter-from,
.snack-leave-to {
  opacity: 0;
  translate: -50% 12px;
}

@media (prefers-reduced-motion: reduce) {
  .snack-enter-active,
  .snack-leave-active {
    transition: none;
  }
}
</style>
