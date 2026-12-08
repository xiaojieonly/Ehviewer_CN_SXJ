import client from './client'
import type { RuleExpr } from '@/utils/ruleExpr'

/**
 * subscriptionRules.ts — autoharvest 功能① 的管理面 API 层（plan-2026-11-29 §5 契约）。
 *
 * 与姊妹模块的分工（避免重复导出）：
 *   - api/subscription.ts（agent-frontend 所有）：规则 CRUD（list/save/delete/run）+
 *     候选收件箱 candidates —— 订阅规则 CRUD 由那边负责，本文件不再导出。
 *   - 本文件：EH watched tags（/subscription/watched*，watched-tag 姊妹的后端端点，
 *     前端由本管理面消费）+ 规则反馈统计（/feedback/stats，feedback 姊妹的后端端点，
 *     前端由本管理面消费）+ 规则列表的宽容读取（后端实际返回 {success,data}，
 *     与委派契约 {rules,total} 不同——见 {@link subscriptionRulesApi.list}）。
 *
 * 宽容读取原则：后端响应形状在并行开发中可能漂移（{success,data} vs {rules,total}、
 * params 对象 vs JSON 字符串、label Int vs String），本文件全部做容错解析，
 * 视图层只消费归一化后的形状。
 */

/** 订阅规则种类（后端 SubscriptionRuleKind 序号）。 */
export type SubscriptionRuleKind = 0 | 1 | 2 | 3

/** 规则种类展示标签（中文硬编码，无 i18n——项目约定）。 */
export const RULE_KIND_LABELS: Record<SubscriptionRuleKind, string> = {
  0: '订阅标签',
  1: '关键词',
  2: 'Torrent',
  3: '排行榜',
}

/**
 * 规则参数（后端 SubscriptionRuleParams 的字段集；全部可缺省）。
 * 后端以对象下发（JSON 反序列化），但容错接受 JSON 字符串形态。
 */
export interface RuleParams {
  keyword?: string | null
  /** 排除位掩码（前端语义：候选 category 落在位上即拒；0=不筛）。 */
  category?: number | null
  advanceSearch?: number | null
  minRating?: number | null
  pageFrom?: number | null
  pageTo?: number | null
  /** 排序（后端 sort 语义：0..3）。 */
  sort?: number | null
  language?: string | null
  uploader?: string | null
  includeTags?: string[] | null
  excludeTags?: string[] | null
  titleRegex?: string | null
  /** 资料不全（AMBIGUOUS）时：DOWNLOAD（缺省）| SKIP。 */
  ambiguousPolicy?: string | null
  /**
   * 可选布尔表达式；非 null 时**取代**上面全部扁平谓词。
   *
   * 由用户在对话框里手写 JSON（{@link import('@/utils/ruleExpr').RuleExpr}），
   * 表单不拆解它——所以本接口只声明类型，读写一律原样透传。
   */
  expr?: RuleExpr | null
}

/**
 * 订阅规则 DTO（管理面视图消费形状）。
 *
 * ⚠️ 后端真实形状（SubscriptionDto.kt）：params 是对象、label 是 Int、
 * 响应信封是 {success, data}；委派契约（前端订阅 API）：params 是 JSON 字符串、
 * label 是 String|null。本接口是两者的并集容错：视图用 `normalizeRule` 归一化后
 * 再渲染，不直接信任后端字段类型。
 */
export interface SubscriptionRuleRow {
  id: number
  name: string
  kind: SubscriptionRuleKind
  /** 归一化后的参数对象。 */
  params: RuleParams
  llmHint?: string | null
  enabled: boolean
  /** 下载标签（后端 Int 枚举；契约是 String|null——保留两态，视图只展示）。 */
  label?: number | string | null
  /** 刷新间隔覆盖（分钟；null = 跟随全局周期）。 */
  intervalOverride?: number | null
  lastRunAt?: number | null
  lastResult?: string | null
  /** 增量刷新游标（服务器维护，只读回显）。 */
  cursor?: string | null
  time?: number | null
  lastModified?: number | null
}

/** 规则保存请求体（管理面提交形状；字段名与后端 SubscriptionSaveRequest 对齐）。 */
export interface SubscriptionRuleSavePayload {
  /** 新建缺省；编辑携带。 */
  id?: number
  name: string
  kind: SubscriptionRuleKind
  /** 类型参数（后端以字段平铺在 save 请求体，非 params 字符串）。 */
  keyword?: string | null
  category?: number
  advanceSearch?: number
  minRating?: number
  pageFrom?: number
  pageTo?: number
  sort?: number
  language?: string | null
  uploader?: string | null
  includeTags?: string[]
  excludeTags?: string[]
  titleRegex?: string | null
  llmHint?: string | null
  enabled: boolean
  label?: number
  intervalOverride?: number | null
}

/** 202 Job 提交响应（统一 Job 模式）。 */
export interface SubscriptionRunResponse {
  jobId: string
}

// ---------------------------------------------------------------------------
// 规则列表（宽容读取 {success,data} / {rules,total} 两种信封）
// ---------------------------------------------------------------------------

interface RawRuleEnvelope {
  success?: boolean
  data?: unknown
  rules?: unknown
  total?: unknown
}

/** 宽容解析一条原始规则（信封漂移 / params 双形态 / label 双形态）。 */
function parseRule(raw: unknown): SubscriptionRuleRow | null {
  if (typeof raw !== 'object' || raw === null) return null
  const r = raw as Record<string, unknown>
  const id = typeof r.id === 'number' ? r.id : Number(r.id)
  if (!Number.isFinite(id)) return null
  const kind = normalizeKind(r.kind)
  if (kind === null) return null
  const label = typeof r.label === 'number' || typeof r.label === 'string' ? r.label : null
  return {
    id,
    name: typeof r.name === 'string' ? r.name : String(r.name ?? ''),
    kind,
    params: normalizeParams(r.params),
    llmHint: typeof r.llmHint === 'string' ? r.llmHint : null,
    enabled: r.enabled === true,
    label,
    intervalOverride: typeof r.intervalOverride === 'number' ? r.intervalOverride : null,
    lastRunAt: typeof r.lastRunAt === 'number' ? r.lastRunAt : null,
    lastResult: typeof r.lastResult === 'string' ? r.lastResult : null,
    cursor: typeof r.cursor === 'string' ? r.cursor : null,
    time: typeof r.time === 'number' ? r.time : null,
    lastModified: typeof r.lastModified === 'number' ? r.lastModified : null,
  }
}

function normalizeKind(raw: unknown): SubscriptionRuleKind | null {
  const n = typeof raw === 'number' ? raw : Number(raw)
  if (n === 0 || n === 1 || n === 2 || n === 3) return n
  return null
}

/** params 容错：对象直接用；JSON 字符串解析；失败回空对象。 */
function normalizeParams(raw: unknown): RuleParams {
  if (typeof raw === 'string') {
    try {
      const parsed = JSON.parse(raw) as unknown
      if (typeof parsed === 'object' && parsed !== null) return parsed as RuleParams
    } catch {
      // 损坏 JSON：回落空参数（与后端 toDto 的 runCatching 回落一致）
    }
    return {}
  }
  if (typeof raw === 'object' && raw !== null) return raw as RuleParams
  return {}
}

/** 订阅规则管理 API（列表宽容读取；CRUD 走姊妹 api/subscription.ts）。 */
export const subscriptionRulesApi = {
  /**
   * 规则列表。后端实际返回 {success, data:[...]}（SubscriptionController.list），
   * 委派契约是 {rules, total}——两种信封都接受，返回归一化行数组。
   */
  async list(): Promise<SubscriptionRuleRow[]> {
    const { data } = await client.get<RawRuleEnvelope>('/subscription/list')
    const rawList = Array.isArray(data) ? data : Array.isArray(data.rules) ? data.rules : Array.isArray(data.data) ? data.data : []
    const rows: SubscriptionRuleRow[] = []
    for (const item of rawList) {
      const row = parseRule(item)
      if (row) rows.push(row)
    }
    return rows
  },
}

// ---------------------------------------------------------------------------
// EH watched tags（/subscription/watched*）
// ---------------------------------------------------------------------------

/** EH watched tag DTO（后端 WatchedTagDto）。 */
export interface WatchedTagDto {
  name: string
  tagName: string
  watched: boolean
  hidden: boolean
  color: string
  tagWeight?: number | null
}

interface WatchedTagListResponse {
  tags?: unknown
  data?: unknown
  success?: boolean
}

/** watched tag 容错解析。 */
function parseWatchedTag(raw: unknown): WatchedTagDto | null {
  if (typeof raw !== 'object' || raw === null) return null
  const t = raw as Record<string, unknown>
  const name = typeof t.name === 'string' ? t.name : typeof t.tagName === 'string' ? t.tagName : ''
  if (!name) return null
  return {
    name,
    tagName: typeof t.tagName === 'string' ? t.tagName : name,
    watched: t.watched !== false,
    hidden: t.hidden === true,
    color: typeof t.color === 'string' ? t.color : '',
    tagWeight: typeof t.tagWeight === 'number' ? t.tagWeight : null,
  }
}

/** EH watched tags API（服务器代管共享 EH 账号的 watched tags——Android 同一份状态）。 */
export const watchedApi = {
  /** watched tag 列表。 */
  async list(): Promise<WatchedTagDto[]> {
    const { data } = await client.get<WatchedTagListResponse>('/subscription/watched')
    const rawList = Array.isArray(data) ? data : Array.isArray(data.tags) ? data.tags : Array.isArray(data.data) ? data.data : []
    const rows: WatchedTagDto[] = []
    for (const item of rawList) {
      const row = parseWatchedTag(item)
      if (row) rows.push(row)
    }
    return rows
  },

  /** 添加 watched tag（watch/hidden 缺省 true/false，与后端语义一致）。 */
  async add(name: string, watch = true, hidden = false): Promise<boolean> {
    const { data } = await client.post('/subscription/watched/add', { name, watch, hidden })
    return data !== false
  },

  /** 删除 watched tag。 */
  async delete(name: string): Promise<boolean> {
    const { data } = await client.post('/subscription/watched/delete', { name })
    return data !== false
  },
}

// ---------------------------------------------------------------------------
// 规则反馈统计（/feedback/stats）
// ---------------------------------------------------------------------------

/** 单规则反馈统计（后端 RuleFeedbackStatsDto）。 */
export interface RuleFeedbackStatsDto {
  ruleId: number
  ruleName?: string | null
  /** LLM 判定接受数。 */
  acceptCount: number
  /** 已处理（用户行动）数。 */
  actedOnCount: number
  /** 忽略数。 */
  ignoredCount: number
  /** 转化率（0–1；服务器计算口径）。 */
  conversionRate: number
}

/**
 * 规则反馈统计 API。
 *
 * ⚠️ 姊妹 api/feedback.ts 已导出同名 feedbackApi.stats()——本文件刻意不重复
 * 导出同名符号（避免双份导出漂移），视图直接 import '@/api/feedback' 的
 * feedbackApi。此处只保留类型与本地归一化助手，供本管理面消费。
 */
export const feedbackStatsApi = {
  /** 规则反馈统计（全部规则；宽容读取 {stats} / {data} 两种信封）。 */
  async stats(): Promise<RuleFeedbackStatsDto[]> {
    const { data } = await client.get<{ stats?: unknown; data?: unknown }>('/feedback/stats')
    const rawList = Array.isArray(data) ? data : Array.isArray(data.stats) ? data.stats : Array.isArray(data.data) ? data.data : []
    const rows: RuleFeedbackStatsDto[] = []
    for (const item of rawList) {
      if (typeof item !== 'object' || item === null) continue
      const s = item as Record<string, unknown>
      const ruleId = typeof s.ruleId === 'number' ? s.ruleId : Number(s.ruleId)
      if (!Number.isFinite(ruleId)) continue
      rows.push({
        ruleId,
        ruleName: typeof s.ruleName === 'string' ? s.ruleName : null,
        acceptCount: typeof s.acceptCount === 'number' ? s.acceptCount : 0,
        actedOnCount: typeof s.actedOnCount === 'number' ? s.actedOnCount : 0,
        ignoredCount: typeof s.ignoredCount === 'number' ? s.ignoredCount : 0,
        conversionRate: typeof s.conversionRate === 'number' ? s.conversionRate : 0,
      })
    }
    return rows
  },
}
