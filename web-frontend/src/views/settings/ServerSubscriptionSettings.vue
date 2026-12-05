<!--
  ServerSubscriptionSettings.vue — 设置面板「订阅规则」页（autoharvest 功能①，plan-2026-11-29 §5）。

  订阅规则 = 服务器周期拉取 EH 流（订阅标签/关键词/排行榜）→ 规则引擎布尔分流
  → LLM 甄别（功能②）→ 候选收件箱（功能③）。本页负责规则管理面：

    ① 规则列表：name/kind/enabled/lastRunAt/lastResult + 转化率徽标
       （GET /feedback/stats，RuleFeedbackStatsDto.conversionRate）。
    ② 添加/编辑规则对话框：name、kind 选择、按 kind 展开的 params 字段
       （SUB_TAG→标签名；KEYWORD→keyword/category 排除位/minRating/pageFrom/
       pageTo/sort；TORRENT/TOPLIST→基础流参数）、llmHint、label、enabled、
       intervalOverride。600ms 防抖提交（编辑态即时保存，同 AdminProcessing
       的 pendingPayload 模式），失败回滚 + snackbar。
    ③ 删除：确认对话框 → POST /subscription/delete/{id}（后端墓碑化，幂等）。
    ④ 立即刷新：POST /subscription/run/{id} → 202 {jobId} →
       useWebSocket subscribeJob(jobId) 跟踪 SUBSCRIPTION_REFRESH 进度
       （stage/percent/processed/total），完成/失败后刷新列表。

  数据层：规则 CRUD 走姊妹 api/subscription.ts（subscriptionApi）；
  列表信封漂移（{success,data} vs {rules,total}）与 params 双形态由
  api/subscriptionRules.ts 的宽容读取归一化（subscriptionRulesApi.list）。
  后端 save 请求体是字段平铺（keyword/category/minRating/...），本页的
  表单状态按后端 SubscriptionSaveRequest 字段集构造，不传 params 字符串。
-->
<template>
  <div class="sub-rules">
    <div class="sub-rules__column">
      <header class="sub-rules__header">
        <h1 class="sub-rules__title">订阅规则</h1>
        <span class="sub-rules__status" role="status">
          {{ rules.length ? `${enabledCount}/${rules.length} 启用` : '暂无规则' }}
        </span>
      </header>

      <p class="sub-rules__desc">
        服务器周期拉取 EH 流并按规则分流候选；watched tags 与 Android 端共用同一 EH 账号（见「EH 订阅标签」页）。
      </p>

      <!-- ═══ 规则列表 ═════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="规则列表" />
        <PrefCard>
          <p v-if="rules.length === 0" class="sub-rules__empty">还没有订阅规则，点击下方按钮添加</p>
          <div v-for="rule in rules" :key="rule.id" class="rule-row">
            <div class="rule-row__info">
              <div class="rule-row__head">
                <span class="rule-row__name">{{ rule.name }}</span>
                <span class="rule-row__badge rule-row__badge--kind">{{ kindLabel(rule.kind) }}</span>
                <span
                  class="rule-row__badge"
                  :class="rule.enabled ? 'rule-row__badge--on' : 'rule-row__badge--off'"
                >
                  {{ rule.enabled ? '启用' : '停用' }}
                </span>
                <span
                  v-if="conversionOf(rule.id) !== null"
                  class="rule-row__badge rule-row__badge--conv"
                  :title="`转化率 ${(conversionOf(rule.id)! * 100).toFixed(0)}%`"
                >
                  转化 {{ (conversionOf(rule.id)! * 100).toFixed(0) }}%
                </span>
              </div>
              <div class="rule-row__meta">
                <span>最近运行 {{ formatTime(rule.lastRunAt) }}</span>
                <span v-if="rule.intervalOverride" class="rule-row__meta-item">间隔覆盖 {{ rule.intervalOverride }} 分钟</span>
                <span v-if="rule.lastResult" class="rule-row__meta-item rule-row__result" :class="{ 'rule-row__result--error': isResultError(rule.lastResult) }">
                  {{ rule.lastResult }}
                </span>
              </div>
              <p v-if="runningRuleId === rule.id && jobProgress" class="rule-row__progress" role="status">
                {{ jobProgress.stage || '刷新中' }}
                <template v-if="jobProgress.total > 0">
                  · {{ jobProgress.processed }}/{{ jobProgress.total }}（{{ jobProgress.percent }}%）
                </template>
              </p>
            </div>
            <div class="rule-row__actions">
              <button
                type="button"
                class="rule-row__btn"
                :disabled="runningRuleId !== null"
                :aria-label="`立即刷新 ${rule.name}`"
                @click="runRule(rule)"
              >
                <AppIcon name="refresh-dark" size="20px" />
              </button>
              <button
                type="button"
                class="rule-row__btn"
                :aria-label="`编辑 ${rule.name}`"
                @click="openEdit(rule)"
              >
                <AppIcon name="pencil-dark" size="20px" />
              </button>
              <button
                type="button"
                class="rule-row__btn rule-row__btn--danger"
                :aria-label="`删除 ${rule.name}`"
                @click="askDelete(rule)"
              >
                <AppIcon name="delete-dark" size="20px" />
              </button>
            </div>
          </div>
        </PrefCard>
      </section>

      <!-- ═══ 操作 ═══════════════════════════════════════════════════ -->
      <section>
        <PrefCard>
          <div class="sub-rules__actions">
            <button type="button" class="btn-primary" @click="openCreate">添加规则</button>
          </div>
        </PrefCard>
      </section>
    </div>

    <!-- ═══ 添加/编辑对话框 ═══════════════════════════════════════════ -->
    <Transition name="dialog">
      <div v-if="dialogOpen" class="dialog-scrim" @click.self="closeDialog">
        <div class="dialog" role="dialog" aria-modal="true" :aria-label="dialogTitle">
          <h2 class="dialog__title">{{ dialogTitle }}</h2>

          <div class="dialog__form">
            <AppTextField
              v-model="draft.name"
              label="规则名称"
              placeholder="例如：东方 Project"
              :maxlength="256"
              :error-text="draftErrors.name"
              @update:model-value="draftErrors.name = ''"
            />
            <AppSelect
              :model-value="draft.kind"
              :options="KIND_OPTIONS"
              label="规则类型"
              @update:model-value="(v) => (draft.kind = normalizeKindValue(v))"
            />
            <AppTextField
              v-model="draft.llmHint"
              label="LLM 甄别提示（可选）"
              type="text"
              placeholder="给 LLM 的一句话判定依据，例如：只要官方中文版本"
              :maxlength="512"
            />

            <!-- 按 kind 展开的参数区 -->
            <div v-if="draft.kind === 0" class="dialog__params">
              <AppTextField
                v-model="draft.tagName"
                label="订阅标签名"
                placeholder="例如：original"
                :error-text="draftErrors.tagName"
                @update:model-value="draftErrors.tagName = ''"
              />
            </div>
            <template v-else-if="draft.kind === 1">
              <div class="dialog__params dialog__params--grid">
                <AppTextField
                  v-model="draft.keyword"
                  label="关键词"
                  placeholder="标题/日文标题包含"
                  :error-text="draftErrors.keyword"
                  @update:model-value="draftErrors.keyword = ''"
                />
                <AppTextField
                  :model-value="numericText(draft.minRating)"
                  label="最低评分"
                  type="number"
                  placeholder="0"
                  @update:model-value="(v) => onNumericInput('minRating', v)"
                />
              </div>
              <div class="dialog__params dialog__params--grid">
                <AppTextField
                  :model-value="numericText(draft.pageFrom)"
                  label="页码起点"
                  type="number"
                  placeholder="0"
                  @update:model-value="(v) => onNumericInput('pageFrom', v)"
                />
                <AppTextField
                  :model-value="numericText(draft.pageTo)"
                  label="页码终点"
                  type="number"
                  placeholder="0"
                  @update:model-value="(v) => onNumericInput('pageTo', v)"
                />
              </div>
              <AppSelect
                :model-value="draft.sort"
                :options="SORT_OPTIONS"
                label="排序"
                @update:model-value="(v) => (draft.sort = Number(v))"
              />
              <AppTextField
                v-model="draft.includeTagsText"
                label="必含标签（逗号分隔）"
                placeholder="例如：original,大帝国"
              />
              <AppTextField
                v-model="draft.excludeTagsText"
                label="排除标签（逗号分隔）"
                placeholder="例如：all-hentai"
              />
              <AppTextField
                :model-value="numericText(draft.excludeCategory)"
                label="排除分类位掩码"
                type="number"
                placeholder="0 = 不筛"
                @update:model-value="(v) => onNumericInput('excludeCategory', v)"
              />
              <div class="dialog__params dialog__params--grid">
                <AppTextField
                  v-model="draft.language"
                  label="语言（可选）"
                  placeholder="english / chinese"
                />
                <AppTextField
                  v-model="draft.uploader"
                  label="上传者（可选）"
                  placeholder="完全匹配，留空不筛"
                />
              </div>
              <AppTextField
                v-model="draft.titleRegex"
                label="标题正则（可选）"
                placeholder="例如：^\s*\[中文\]"
              />
              <p class="dialog__hint">
                语言/上传者/正则是服务器侧后置判定（不进 EH 查询串，命中才下载）；留空即不启用该谓词。
              </p>
            </template>
            <template v-else>
              <p class="dialog__hint">
                {{ draft.kind === 2 ? 'Torrent 类规则按 EH torrent 流拉取。' : '排行榜类规则按 EH top list 流拉取。' }}
              </p>
            </template>

            <div class="dialog__params dialog__params--grid">
              <AppTextField
                :model-value="numericText(draft.label)"
                label="下载标签（后端枚举值）"
                type="number"
                placeholder="0"
                @update:model-value="(v) => onNumericInput('label', v)"
              />
              <AppTextField
                :model-value="numericText(draft.intervalOverride)"
                label="刷新间隔覆盖（分钟，可留空）"
                type="number"
                placeholder="留空 = 跟随全局"
                @update:model-value="(v) => onNumericInput('intervalOverride', v)"
              />
            </div>
            <AppSwitch
              :model-value="draft.enabled"
              aria-label="启用规则"
              @update:model-value="(v) => (draft.enabled = v)"
            />
            <p class="dialog__hint">启用规则将在下一个调度周期参与自动刷新。</p>
          </div>

          <div class="dialog__actions">
            <button type="button" class="btn-text" @click="closeDialog">取消</button>
            <button type="button" class="btn-primary" :disabled="!canSubmit" @click="submitDialog">
              {{ dialogMode === 'create' ? '添加' : '保存' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- ═══ 删除确认对话框 ════════════════════════════════════════════ -->
    <Transition name="dialog">
      <div v-if="deleteTarget" class="dialog-scrim" @click.self="deleteTarget = null">
        <div class="dialog" role="dialog" aria-modal="true" aria-label="删除确认">
          <h2 class="dialog__title">删除规则</h2>
          <p class="dialog__body">确定删除「{{ deleteTarget.name }}」？该规则将从列表移除（服务器墓碑化，已产生的候选不受影响）。</p>
          <div class="dialog__actions">
            <button type="button" class="btn-text" @click="deleteTarget = null">取消</button>
            <button
              type="button"
              class="btn-primary btn-primary--danger"
              :disabled="deleting"
              @click="confirmDelete"
            >
              {{ deleting ? '删除中…' : '删除' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="sub-rules__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { subscriptionApi, type SubscriptionSaveRequest } from '@/api/subscription'
import {
  subscriptionRulesApi,
  feedbackStatsApi,
  RULE_KIND_LABELS,
  type RuleFeedbackStatsDto,
  type SubscriptionRuleKind,
  type SubscriptionRuleRow,
} from '@/api/subscriptionRules'
import { subscribeJob } from '@/composables/useWebSocket'
import type { JobWsEnvelope } from '@/composables/useWebSocket'
import AppIcon from '@/components/atoms/AppIcon.vue'
import {
  AppSelect,
  AppSwitch,
  AppTextField,
  PrefCard,
  SectionHeader,
} from '@/components/form'

/* ------------------------------ option lists ----------------------------- */

const KIND_OPTIONS: Array<{ value: SubscriptionRuleKind; label: string }> = [
  { value: 0, label: '订阅标签' },
  { value: 1, label: '关键词' },
  { value: 2, label: 'Torrent' },
  { value: 3, label: '排行榜' },
]

const SORT_OPTIONS: Array<{ value: number; label: string }> = [
  { value: 0, label: '默认' },
  { value: 1, label: '最新' },
  { value: 2, label: '下载数' },
  { value: 3, label: '评分' },
]

function kindLabel(kind: SubscriptionRuleKind): string {
  return RULE_KIND_LABELS[kind] ?? `类型 ${kind}`
}

function normalizeKindValue(value: string | number): SubscriptionRuleKind {
  const n = Number(value)
  return n === 0 || n === 1 || n === 2 || n === 3 ? (n as SubscriptionRuleKind) : 1
}

/* ------------------------------ numeric inputs --------------------------- */

/**
 * 数值输入的空态。AppTextField 的 v-model 是 `string`（透传原生 input 的
 * value），这里 `v-model.number` 会写入 number 或 ""——两者都收敛为
 * `number | null`：number 原样保留，"" / 非数字 → null（空 = 用后端缺省）。
 * 提交时再 `?? 0` 归零，见 buildPayload。
 */
function toNumberOrNull(value: unknown): number | null {
  if (typeof value === 'number') return Number.isFinite(value) ? value : null
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return null
    const parsed = Number(trimmed)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

/** 数值自动更正为不低于 0 的整数（空输入仍保持 null）。 */
function normalizeIntDraft(value: unknown): number | null {
  const parsed = toNumberOrNull(value)
  return parsed === null ? null : Math.max(0, Math.floor(parsed))
}

function onNumericInput(key: NumericDraftKey, value: unknown): void {
  draft[key] = normalizeIntDraft(value)
}

/** 数值草稿 → 输入框字符串（null → ''，让 placeholder 生效）。 */
function numericText(value: number | null): string {
  return value === null ? '' : String(value)
}

/* --------------------------------- state --------------------------------- */

const rules = ref<SubscriptionRuleRow[]>([])
const feedback = ref<Map<number, RuleFeedbackStatsDto>>(new Map())
const snack = ref('')
let snackTimer: number | undefined

const enabledCount = computed(() => rules.value.filter((r) => r.enabled).length)

function conversionOf(ruleId: number): number | null {
  const stat = feedback.value.get(ruleId)
  return stat ? stat.conversionRate : null
}

function formatTime(ts: number | null | undefined): string {
  if (!ts) return '从未'
  const d = new Date(ts)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** 后端 lastResult 语义：以 error/failed 开头的视为错误结果。 */
function isResultError(result: string | null | undefined): boolean {
  if (!result) return false
  const lower = result.toLowerCase()
  return lower.startsWith('error') || lower.startsWith('failed') || lower.includes('exception')
}

function showSnack(message: string): void {
  snack.value = message
  if (snackTimer) window.clearTimeout(snackTimer)
  snackTimer = window.setTimeout(() => {
    snack.value = ''
  }, 2600)
}

/* --------------------------------- load ---------------------------------- */

async function loadRules(): Promise<void> {
  try {
    rules.value = await subscriptionRulesApi.list()
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to load rules', error)
    rules.value = []
  }
}

async function loadFeedback(): Promise<void> {
  try {
    const stats = await feedbackStatsApi.stats()
    feedback.value = new Map(stats.map((s) => [s.ruleId, s]))
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to load feedback stats', error)
    feedback.value = new Map()
  }
}

onMounted(() => {
  void loadRules()
  void loadFeedback()
})

onBeforeUnmount(() => {
  if (snackTimer) window.clearTimeout(snackTimer)
  // detachJob 是订阅返回的解绑函数（null = 未订阅），卸载时可能仍为空。
  detachJob?.()
  detachJob = null
})

/* ------------------------------- run a rule ------------------------------- */

interface JobProgressState {
  stage: string
  percent: number
  processed: number
  total: number
}

const runningRuleId = ref<number | null>(null)
const jobProgress = ref<JobProgressState | null>(null)
let activeJobId: string | null = null
let detachJob: (() => void) | null = null

async function runRule(rule: SubscriptionRuleRow): Promise<void> {
  if (runningRuleId.value !== null) {
    showSnack('已有刷新任务进行中，请稍候')
    return
  }
  try {
    const { jobId } = await subscriptionApi.run(rule.id)
    activeJobId = jobId
    runningRuleId.value = rule.id
    jobProgress.value = { stage: '提交中', percent: 0, processed: 0, total: 0 }
    showSnack(`已提交「${rule.name}」刷新任务`)
    detachJob = subscribeJob(jobId, onJobEvent)
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to run rule', error)
    const code = (error as { response?: { data?: { error?: { code?: string } } } })?.response?.data?.error?.code
    if (code === 'SUBSCRIPTION_REFRESH_RUNNING') {
      showSnack('已有刷新任务进行中，请稍候')
    } else {
      showSnack('刷新任务提交失败')
    }
  }
}

function onJobEvent(event: JobWsEnvelope): void {
  const p = event.payload
  if (!p || p.jobId !== activeJobId) return
  switch (event.type) {
    case 'job.started':
      jobProgress.value = {
        stage: p.stage ?? '',
        percent: p.percent ?? 0,
        processed: p.processed ?? 0,
        total: p.total ?? 0,
      }
      break
    case 'job.progress':
      jobProgress.value = {
        stage: p.stage ?? jobProgress.value?.stage ?? '',
        percent: p.percent ?? jobProgress.value?.percent ?? 0,
        processed: p.processed ?? jobProgress.value?.processed ?? 0,
        total: p.total ?? jobProgress.value?.total ?? 0,
      }
      break
    case 'job.completed':
      jobProgress.value = null
      runningRuleId.value = null
      activeJobId = null
      detachJob?.()
      detachJob = null
      showSnack('刷新完成')
      void loadRules()
      break
    case 'job.failed':
      jobProgress.value = null
      runningRuleId.value = null
      activeJobId = null
      detachJob?.()
      detachJob = null
      showSnack(`刷新失败：${p.error ?? '未知错误'}`)
      void loadRules()
      break
  }
}

/* ----------------------------- dialog: create ----------------------------- */

const dialogOpen = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')

interface RuleDraft {
  id?: number
  name: string
  kind: SubscriptionRuleKind
  tagName: string
  keyword: string
  minRating: number | null
  pageFrom: number | null
  pageTo: number | null
  sort: number
  includeTagsText: string
  excludeTagsText: string
  excludeCategory: number | null
  language: string
  uploader: string
  titleRegex: string
  llmHint: string
  label: number | null
  intervalOverride: number | null
  enabled: boolean
}

/** RuleDraft 中走数值输入（v-model.number）的字段。 */
type NumericDraftKey = 'minRating' | 'pageFrom' | 'pageTo' | 'excludeCategory' | 'label' | 'intervalOverride'

const draftErrors = reactive<{ name: string; keyword: string; tagName: string }>({
  name: '',
  keyword: '',
  tagName: '',
})

function emptyDraft(): RuleDraft {
  return {
    name: '',
    kind: 1,
    tagName: '',
    keyword: '',
    minRating: null,
    pageFrom: null,
    pageTo: null,
    sort: 0,
    includeTagsText: '',
    excludeTagsText: '',
    excludeCategory: null,
    language: '',
    uploader: '',
    titleRegex: '',
    llmHint: '',
    label: null,
    intervalOverride: null,
    enabled: true,
  }
}

const draft = reactive<RuleDraft>(emptyDraft())

const dialogTitle = computed(() => (dialogMode.value === 'create' ? '添加规则' : '编辑规则'))

const canSubmit = computed(() => {
  if (!draft.name.trim()) return false
  if (draft.kind === 0 && !draft.tagName.trim()) return false
  if (draft.kind === 1 && !draft.keyword.trim()) return false
  return true
})

function openCreate(): void {
  Object.assign(draft, emptyDraft())
  draftErrors.name = ''
  draftErrors.keyword = ''
  draftErrors.tagName = ''
  dialogMode.value = 'create'
  dialogOpen.value = true
}

function openEdit(rule: SubscriptionRuleRow): void {
  Object.assign(draft, emptyDraft())
  draft.id = rule.id
  draft.name = rule.name
  draft.kind = rule.kind
  draft.llmHint = rule.llmHint ?? ''
  draft.enabled = rule.enabled
  if (typeof rule.label === 'number') draft.label = rule.label
  if (typeof rule.intervalOverride === 'number') draft.intervalOverride = rule.intervalOverride
  const p = rule.params
  if (p.keyword) draft.keyword = p.keyword
  if (typeof p.minRating === 'number' && p.minRating > 0) draft.minRating = p.minRating
  if (typeof p.pageFrom === 'number' && p.pageFrom !== 0) draft.pageFrom = p.pageFrom
  if (typeof p.pageTo === 'number' && p.pageTo !== 0) draft.pageTo = p.pageTo
  if (typeof p.sort === 'number') draft.sort = p.sort
  if (Array.isArray(p.includeTags) && p.includeTags.length) draft.includeTagsText = p.includeTags.join(', ')
  if (Array.isArray(p.excludeTags) && p.excludeTags.length) draft.excludeTagsText = p.excludeTags.join(', ')
  if (typeof p.language === 'string') draft.language = p.language
  if (typeof p.uploader === 'string') draft.uploader = p.uploader
  if (typeof p.titleRegex === 'string') draft.titleRegex = p.titleRegex
  if (typeof p.category === 'number' && p.category !== 0) draft.excludeCategory = p.category  // SUB_TAG 规则：标签名写入 keyword（后端 params.keyword 即拉取流键）。
  if (rule.kind === 0 && p.keyword) draft.tagName = p.keyword
  draftErrors.name = ''
  draftErrors.keyword = ''
  draftErrors.tagName = ''
  dialogMode.value = 'edit'
  dialogOpen.value = true
}

function closeDialog(): void {
  dialogOpen.value = false
}

/* ------------------------------- save flow -------------------------------- */

/** 保存防抖（600ms，同 AdminProcessing 的 pendingPayload 模式）。 */
let saveTimer: number | undefined
let pendingSave: (() => Promise<void>) | null = null

function scheduleSave(fn: () => Promise<void>): void {
  pendingSave = fn
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    saveTimer = undefined
    const fn = pendingSave
    pendingSave = null
    if (fn) void fn()
  }, 600)
}

function flushPendingSave(): void {
  if (saveTimer) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
  const fn = pendingSave
  pendingSave = null
  if (fn) void fn()
}

function buildPayload(): SubscriptionSaveRequest | null {
  const name = draft.name.trim()
  if (!name) return null
  const includeTags = splitTags(draft.includeTagsText)
  const excludeTags = splitTags(draft.excludeTagsText)
  const keyword = draft.kind === 0 ? draft.tagName.trim() : draft.keyword.trim()
  if (draft.kind === 0 && !keyword) return null
  if (draft.kind === 1 && !keyword) return null
  // 数值字段在表单里可为空（null）：除 intervalOverride（后端 Int? = 跟随全局）
  // 外，其余后端字段是非空 Int，空态归 0（= 不筛）。
  return {
    id: draft.id,
    name,
    kind: draft.kind,
    keyword,
    category: draft.excludeCategory ?? 0,
    advanceSearch: 0,
    minRating: draft.minRating ?? 0,
    pageFrom: draft.pageFrom ?? 0,
    pageTo: draft.pageTo ?? 0,
    sort: draft.sort,
    language: draft.language.trim() || null,
    uploader: draft.uploader.trim() || null,
    includeTags,
    excludeTags,
    titleRegex: draft.titleRegex.trim() || null,
    llmHint: draft.llmHint.trim() || null,
    enabled: draft.enabled,
    label: draft.label ?? 0,
    intervalOverride: draft.intervalOverride,
  }
}

function splitTags(text: string): string[] {
  return text
    .split(/[,，]/)
    .map((t) => t.trim())
    .filter(Boolean)
}

async function submitDialog(): Promise<void> {
  const payload = buildPayload()
  if (!payload) {
    if (!draft.name.trim()) draftErrors.name = '名称不能为空'
    else if (draft.kind === 0) draftErrors.tagName = '标签名不能为空'
    else if (draft.kind === 1) draftErrors.keyword = '关键词不能为空'
    return
  }
  // 编辑态：即时保存（防抖）；新建态：立即提交（避免用户等待感）。
  if (dialogMode.value === 'edit') {
    scheduleSave(async () => {
      await saveRule(payload)
    })
    closeDialog()
  } else {
    await saveRule(payload)
  }
}

async function saveRule(payload: SubscriptionSaveRequest): Promise<void> {
  // 回滚快照（同 AdminFilterSlots 模式：失败还原 + snackbar）。
  const snapshot = [...rules.value]
  try {
    await subscriptionApi.save(payload)
    await Promise.all([loadRules(), loadFeedback()])
    showSnack('规则已保存')
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to save rule', error)
    rules.value = snapshot
    const code = (error as { response?: { data?: { error?: { code?: string; message?: string } } } })?.response?.data?.error
    if (code?.code === 'RULE_NAME_EXISTS') {
      showSnack('规则名已存在')
    } else if (code?.message) {
      showSnack(`保存失败：${code.message}`)
    } else {
      showSnack('保存失败，已还原')
    }
  }
}

/* ------------------------------- delete flow ------------------------------ */

const deleteTarget = ref<SubscriptionRuleRow | null>(null)
const deleting = ref(false)

function askDelete(rule: SubscriptionRuleRow): void {
  deleteTarget.value = rule
}

async function confirmDelete(): Promise<void> {
  const target = deleteTarget.value
  if (!target || deleting.value) return
  deleting.value = true
  try {
    await subscriptionApi.delete(target.id)
    await Promise.all([loadRules(), loadFeedback()])
    showSnack(`已删除「${target.name}」`)
    deleteTarget.value = null
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to delete rule', error)
    showSnack('删除失败，请重试')
  } finally {
    deleting.value = false
  }
}

onBeforeUnmount(() => {
  flushPendingSave()
})
</script>

<style scoped>
/* Scene shell — content column lives inside SettingsLayout. */
.sub-rules {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--color-bg);
}

.sub-rules__column {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.sub-rules__header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 20px var(--keyline-margin) 0;
}

.sub-rules__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.sub-rules__status {
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.sub-rules__desc {
  margin: 6px var(--keyline-margin) 0;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.sub-rules__empty {
  margin: 0;
  padding: 28px var(--keyline-margin, 16px);
  text-align: center;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
}

.sub-rules__actions {
  display: flex;
  justify-content: flex-end;
  padding: 16px var(--keyline-margin, 16px);
}

/* --------------------------------- rule row ------------------------------- */

.rule-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 14px var(--keyline-margin, 16px);
  border-bottom: 1px solid var(--color-divider);
}

.rule-row:last-child {
  border-bottom: none;
}

.rule-row__info {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.rule-row__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.rule-row__name {
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.rule-row__badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: var(--card-radius);
  font-size: var(--text-super-small, 12px);
  background: var(--color-surface);
  color: var(--text-color-secondary);
}

.rule-row__badge--on {
  background: color-mix(in srgb, var(--color-primary) 14%, transparent);
  color: var(--color-primary-dark);
}

.rule-row__badge--off {
  opacity: 0.6;
}

.rule-row__badge--conv {
  background: color-mix(in srgb, var(--color-accent) 16%, transparent);
  color: var(--color-accent);
  font-weight: 700;
}

.rule-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.rule-row__result {
  overflow-wrap: anywhere;
}

.rule-row__result--error {
  color: var(--color-error);
}

.rule-row__progress {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--color-primary-dark);
}

.rule-row__actions {
  flex: 0 0 auto;
  display: flex;
  gap: 2px;
}

.rule-row__btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  padding: 0;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--drawable-color-secondary);
  cursor: pointer;
  transition: background-color 150ms var(--ease-decelerate-quart);
}

.rule-row__btn:hover:not(:disabled) {
  background: var(--color-surface);
}

.rule-row__btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.rule-row__btn--danger {
  color: var(--color-error);
}

/* --------------------------------- dialog --------------------------------- */

.dialog-scrim {
  position: fixed;
  inset: 0;
  z-index: 200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: var(--black-overlay);
}

.dialog {
  width: min(560px, 100%);
  max-height: calc(100dvh - 48px);
  overflow-y: auto;
  padding: 20px 20px 12px;
  border-radius: var(--card-radius);
  background: var(--color-background-floating);
  box-shadow: 0 8px 24px var(--shadow-color);
}

.dialog__title {
  margin: 0 0 12px;
  font-size: clamp(16px, 18px, 22px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.dialog__body {
  margin: 0 0 16px;
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.dialog__form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.dialog__params {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px;
  border-radius: var(--field-radius, var(--card-radius));
  background: var(--color-surface);
}

.dialog__params--grid {
  flex-direction: row;
  flex-wrap: wrap;
}

.dialog__params--grid > * {
  flex: 1 1 200px;
  min-width: 0;
}

.dialog__hint {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.dialog__actions {
  display: flex;
  justify-content: flex-end;
  gap: 4px;
  margin-top: 16px;
  padding-top: 8px;
  border-top: 1px solid var(--color-divider);
}

/* --------------------------------- buttons -------------------------------- */

.btn-primary {
  padding: 9px 22px;
  border: none;
  border-radius: var(--card-radius);
  background: var(--color-primary);
  color: var(--color-white);
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  letter-spacing: 0.02em;
  cursor: pointer;
  box-shadow: 0 1px 3px var(--shadow-color);
  transition:
    background-color 150ms var(--ease-decelerate-quart),
    transform 120ms var(--ease-decelerate-quart);
}

.btn-primary:hover:not(:disabled) {
  background: var(--color-primary-dark);
}

.btn-primary:active:not(:disabled) {
  transform: scale(0.97);
}

.btn-primary:disabled {
  opacity: 0.5;
  cursor: default;
}

.btn-primary--danger {
  background: var(--color-error);
}

.btn-primary--danger:hover:not(:disabled) {
  background: color-mix(in srgb, var(--color-error) 85%, black);
}

.btn-text {
  padding: 9px 16px;
  border: none;
  border-radius: var(--card-radius);
  background: transparent;
  color: var(--text-color-secondary);
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  cursor: pointer;
  transition: background-color 150ms var(--ease-decelerate-quart);
}

.btn-text:hover {
  background: var(--color-surface);
}

/* --------------------------------- snackbar -------------------------------- */

.sub-rules__snackbar {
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

/* --------------------------------- transitions ---------------------------- */

.dialog-enter-active,
.dialog-leave-active {
  transition: opacity var(--duration-scene-opacity) var(--ease-decelerate-quart);
}

.dialog-enter-active .dialog,
.dialog-leave-active .dialog {
  transition:
    transform var(--duration-scene-translate) var(--ease-decelerate-quint),
    opacity var(--duration-scene-opacity) var(--ease-decelerate-quart);
}

.dialog-enter-from,
.dialog-leave-to {
  opacity: 0;
}

.dialog-enter-from .dialog,
.dialog-leave-to .dialog {
  transform: translateY(12px) scale(0.98);
  opacity: 0;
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
  .dialog-enter-active,
  .dialog-leave-active,
  .dialog-enter-active .dialog,
  .dialog-leave-active .dialog,
  .snack-enter-active,
  .snack-leave-active {
    transition: none;
  }
}
</style>
