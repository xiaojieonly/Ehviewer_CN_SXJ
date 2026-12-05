<!--
  ServerAiSettings.vue — 统一设置面板「服务器 → AI 配置」页
  （autoharvest plan-2026-11-29 §3.1/§5；路由 /settings/server/ai）。

  复用 AdminProcessing 的偏好分组模式（SectionHeader/PrefCard/PrefRow、600ms
  防抖 PUT /settings、失败回滚 + snackbar、unmount 冲刷）：

    ① LLM 甄别（llm.enabled / systemPrompt / baseUrl / model / apiKey /
       dailyCallBudget / confidenceThreshold / autoDownloadPolicy）
       → 持久化走 PUT /settings 的 llm 段（完整段防抖提交）；
    ② 测试连接 → POST /api/v1/triage/test（服务器用当前已存配置发起），
       展示 { success, latencyMs, error }。

  apiKey 遵守 D1：服务端加密存储（enc:v1:），GET 永不回明文（只回 apiKeySet）
  ——本地只持有 apiKeyDraft，永不回填已存值；随下一次持久化附带 apiKey，
  留空提交 = 后端保留旧值。
-->
<template>
  <div class="ai-settings">
    <div class="ai-settings__column">
      <header class="ai-settings__header">
        <h1 class="ai-settings__title">AI 配置</h1>
        <span v-if="llm" class="ai-settings__status" role="status">
          {{ llm.enabled ? '已启用' : '已停用' }}
        </span>
      </header>

      <!-- ═══ LLM 甄别 ═══════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="LLM 甄别" />
        <PrefCard>
          <PrefRow icon="file-find-primary" title="启用 LLM 自动下载" summary="开启后对订阅候选做 LLM 甄别并按策略处理">
            <AppSwitch
              :model-value="llm.enabled"
              aria-label="启用 LLM 自动下载"
              @update:model-value="toggleEnabled"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="服务地址" summary="OpenAI 兼容端点 Base URL">
            <AppTextField
              class="ai-settings__field"
              v-model="baseUrlDraft"
              type="url"
              placeholder="https://api.openai.com/v1"
              aria-label="服务地址"
              @update:model-value="onBaseUrlInput"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="模型" summary="如 gpt-4o-mini / deepseek-chat">
            <AppTextField
              class="ai-settings__field"
              v-model="modelDraft"
              placeholder="gpt-4o-mini"
              aria-label="模型"
              @update:model-value="onModelInput"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="API Key" summary="留空保留已存 Key">
            <AppTextField
              class="ai-settings__field"
              :model-value="apiKeyDraft"
              type="password"
              autocomplete="new-password"
              :placeholder="llm.apiKeySet ? '已配置——留空保留' : '未配置'"
              aria-label="API Key"
              @update:model-value="onApiKeyInput"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="系统提示词" summary="甄别指令（决定 LLM 的判定口径）">
            <AppTextField
              class="ai-settings__field"
              v-model="systemPromptDraft"
              placeholder="留空使用默认提示词"
              aria-label="系统提示词"
              @update:model-value="onSystemPromptInput"
            />
          </PrefRow>          <PrefRow icon="file-find-primary" title="每日调用预算" summary="每日 LLM 调用次数上限，0 = 不限制">
            <span class="ai-settings__value" aria-hidden="true">
              {{ llm.dailyCallBudget ?? 0 }}
            </span>
            <input
              v-model.number="budgetDraft"
              type="number"
              min="0"
              step="1"
              class="ai-settings__number"
              aria-label="每日调用预算"
              @change="commitBudget"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="置信度阈值" summary="LLM 置信度低于该值不进自动接受档">
            <span class="ai-settings__value" aria-hidden="true">
              {{ Math.round((llm.confidenceThreshold ?? 0.7) * 100) }}%
            </span>
            <input
              v-model.number="thresholdDraft"
              type="range"
              min="0"
              max="1"
              step="0.01"
              class="ai-settings__slider"
              aria-label="置信度阈值"
              @change="commitThreshold"
            />
          </PrefRow>
          <PrefRow icon="file-find-primary" title="自动下载策略" summary="甄别通过后的下载动作">
            <AppSelect
              :model-value="llm.autoDownloadPolicy ?? 'suggest'"
              :options="POLICY_OPTIONS"
              @update:model-value="onPolicyChange"
            />
          </PrefRow>
        </PrefCard>
      </section>

      <!-- ═══ 连接 ═══════════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="连接" />
        <PrefCard>
          <PrefRow
            icon="file-find-primary"
            title="测试连接"
            summary="用当前已存配置向服务器发起一次 LLM 调用测试"
          >
            <button
              type="button"
              class="ai-settings__action"
              :disabled="testing"
              @click="runConnectionTest"
            >
              {{ testing ? '测试中…' : '测试连接' }}
            </button>
          </PrefRow>
          <p
            v-if="testResult"
            class="ai-settings__test-result"
            :class="{ 'ai-settings__test-result--fail': !testResult.success }"
            role="status"
          >
            <template v-if="testResult.success">
              连接成功 · 延迟 {{ testResult.latencyMs ?? '—' }} ms
            </template>
            <template v-else>
              连接失败{{ testResult.error ? `：${testResult.error}` : '' }}
            </template>
          </p>
        </PrefCard>
      </section>

      <!-- ═══ 说明 ═════════════════════════════════════════════════════ -->
      <p class="ai-settings__note">
        API Key 服务器端加密存储，界面永不回显已存值。关闭总开关后 LLM 甄别
        暂停，订阅规则引擎照常运行。
      </p>
    </div>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="ai-settings__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import {
  settingsApi,
  type AutoDownloadPolicy,
  type LlmSettings,
  type LlmSettingsUpdate,
} from '@/api/settings'
import { triageApi, type TriageTestResult } from '@/api/triage'
import {
  AppSelect,
  AppSwitch,
  AppTextField,
  PrefCard,
  PrefRow,
  SectionHeader,
} from '@/components/form'

/* ------------------------------ option lists ----------------------------- */

/** 自动下载策略（后端 llm.auto_download_policy，plan §3.2）。 */
const POLICY_OPTIONS: Array<{ value: AutoDownloadPolicy; label: string }> = [
  { value: 'suggest', label: '仅建议（手动确认）' },
  { value: 'auto_high_confidence', label: '高置信度自动下载' },
  { value: 'always_auto', label: '全部自动下载' },
]

/* --------------------------- llm settings state -------------------------- */

const DEFAULT_LLM: LlmSettings = {
  enabled: false,
  baseUrl: '',
  model: '',
  apiKeySet: false,
  systemPrompt: '',
  dailyCallBudget: 0,
  confidenceThreshold: 0.7,
  autoDownloadPolicy: 'suggest',
}

const llm = reactive<LlmSettings>({ ...DEFAULT_LLM })

/** 文本/数值草稿——文本框即时写回 llm 段并防抖持久化。 */
const baseUrlDraft = ref('')
const modelDraft = ref('')
const systemPromptDraft = ref('')

/**
 * API Key 草稿——D1：GET 永不回明文，因此本地只持有输入值，
 * 永不回填已存 Key；随下一次持久化附带提交，成功后清空。
 */
const apiKeyDraft = ref('')

/** 数值控件草稿（change 提交后持久化）。 */
const budgetDraft = ref(DEFAULT_LLM.dailyCallBudget ?? 0)
const thresholdDraft = ref(DEFAULT_LLM.confidenceThreshold ?? 0.7)

/* -------------------------------- persistence ---------------------------- */

let saveTimer: number | undefined
let pendingPayload: { llm: LlmSettingsUpdate } | null = null

/**
 * 始终提交完整的 llm 段——后端会一次性写入全部字段。
 * apiKey 不进 llm reactive（写形状才有的字段，回写会污染读形状），只在
 * payload 生成时按草稿非空附带（留空 = 后端保留旧值，D1）。
 */
function persistLlm(): void {
  const apiKey = apiKeyDraft.value.trim()
  pendingPayload = {
    llm: { ...llm, ...(apiKey ? { apiKey } : {}) },
  }
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    saveTimer = undefined
    const payload = pendingPayload
    pendingPayload = null
    if (payload) void saveLlm(payload)
  }, 600)
}

async function saveLlm(payload: { llm: LlmSettingsUpdate }): Promise<void> {
  try {
    await settingsApi.update(payload)
    if (payload.llm.apiKey) {
      // 乐观置位：占位文案切换为「已配置——留空保留」，并清空草稿。
      llm.apiKeySet = true
      apiKeyDraft.value = ''
    }
  } catch (error) {
    console.error('[ServerAiSettings] failed to persist LLM settings', error)
    // llm 段整体回滚；apiKey 是写入专用字段（读形状没有），回滚前去掉。
    const { apiKey: _apiKey, ...rollback } = payload.llm
    Object.assign(llm, rollback)
    showSnack('无法在服务器上保存设置')
  }
}

/** 卸载前冲刷待提交的防抖保存，避免导航时丢失编辑。 */
function flushPendingSave(): void {
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = undefined
  const payload = pendingPayload
  pendingPayload = null
  if (payload) {
    settingsApi.update(payload).catch((error) => {
      console.error('[ServerAiSettings] failed to persist LLM settings on unmount', error)
    })
  }
}

onBeforeUnmount(() => {
  flushPendingSave()
  if (snackTimer) window.clearTimeout(snackTimer)
})

/* -------------------------------- handlers -------------------------------- */

function syncDrafts(): void {
  baseUrlDraft.value = llm.baseUrl ?? ''
  modelDraft.value = llm.model ?? ''
  systemPromptDraft.value = llm.systemPrompt ?? ''
  budgetDraft.value = llm.dailyCallBudget ?? 0
  thresholdDraft.value = llm.confidenceThreshold ?? 0.7
}

function toggleEnabled(): void {
  llm.enabled = !llm.enabled
  persistLlm()
}

function onBaseUrlInput(value: string): void {
  llm.baseUrl = value
  persistLlm()
}

function onModelInput(value: string): void {
  llm.model = value
  persistLlm()
}

function onApiKeyInput(value: string): void {
  apiKeyDraft.value = value
  persistLlm()
}

function onSystemPromptInput(value: string): void {
  llm.systemPrompt = value
  persistLlm()
}

function commitBudget(): void {
  const parsed = Math.max(0, Math.floor(budgetDraft.value))
  if (Number.isNaN(parsed)) return
  budgetDraft.value = parsed
  llm.dailyCallBudget = parsed
  persistLlm()
}

function commitThreshold(): void {
  const parsed = Math.min(1, Math.max(0, thresholdDraft.value))
  if (Number.isNaN(parsed)) return
  thresholdDraft.value = parsed
  llm.confidenceThreshold = parsed
  persistLlm()
}

function onPolicyChange(value: string | number): void {
  llm.autoDownloadPolicy = value as AutoDownloadPolicy
  persistLlm()
}

/* ------------------------------ connection test ---------------------------- */

const testing = ref(false)
const testResult = ref<TriageTestResult | null>(null)

async function runConnectionTest(): Promise<void> {
  testing.value = true
  try {
    testResult.value = await triageApi.test()
  } catch (error) {
    console.error('[ServerAiSettings] connection test failed', error)
    testResult.value = { success: false, error: '服务器不可达' }
  } finally {
    testing.value = false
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
  void loadSettings()
})

async function loadSettings(): Promise<void> {
  try {
    const settings = await settingsApi.get()
    // llm 段可能缺省（旧服务器）——按 DEFAULT_LLM 兜底，字段级 undefined
    // 由 DEFAULT_LLM 补齐；apiKeySet 等只读标志保留服务器值。
    Object.assign(llm, DEFAULT_LLM, settings.llm ?? {})
    syncDrafts()
  } catch (error) {
    console.error('[ServerAiSettings] failed to load settings', error)
    showSnack('无法加载服务器设置')
  }
}
</script>

<style scoped>
.ai-settings {
  min-height: 100%;
  background: var(--color-bg);
}

.ai-settings__column {
  max-width: 760px;
  margin: 0 auto;
  padding: 4px var(--keyline-margin) calc(56px + var(--safe-area-bottom));
}

/* ---------------------------------- header --------------------------------- */

.ai-settings__header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 16px 4px 4px;
}

.ai-settings__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.ai-settings__status {
  margin-left: auto;
  padding: 4px 12px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--color-accent) 14%, transparent);
  color: var(--text-color-theme-primary);
  font-size: clamp(11px, 12px, 14px);
  font-weight: 700;
  letter-spacing: 0.04em;
}

/* ----------------------------- automation fields --------------------------- */

.ai-settings__field {
  width: 240px;
  max-width: 100%;
}

.ai-settings__value {
  min-width: 28px;
  text-align: right;
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--text-color-primary);
}

.ai-settings__number {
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

.ai-settings__number:focus {
  border-color: var(--color-primary);
  outline: none;
}

/* --------------------------------- slider --------------------------------- */

.ai-settings__slider {
  flex: 0 0 200px;
  max-width: 100%;
  accent-color: var(--color-primary);
  cursor: pointer;
}

.ai-settings__slider:disabled {
  opacity: 0.5;
  cursor: default;
}

/* ------------------------------ connection test ---------------------------- */

.ai-settings__action {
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

.ai-settings__action:hover:not(:disabled) {
  border-color: var(--color-primary);
}

.ai-settings__action:disabled {
  opacity: 0.38;
  cursor: default;
}

.ai-settings__test-result {
  margin: 0;
  padding: 10px var(--keyline-margin, 16px);
  font-size: clamp(12px, 13px, 15px);
  font-variant-numeric: tabular-nums;
  color: var(--color-light-green-600, #7cb342);
}

.ai-settings__test-result--fail {
  color: var(--color-error, #b00020);
}

/* ---------------------------------- note ----------------------------------- */

.ai-settings__note {
  margin: 18px 4px 0;
  font-size: clamp(11px, 12px, 14px);
  line-height: 1.5;
  color: var(--text-color-secondary);
}

/* --------------------------------- snackbar -------------------------------- */

.ai-settings__snackbar {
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
