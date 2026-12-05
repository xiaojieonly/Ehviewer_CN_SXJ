import client from './client'

/**
 * 订阅规则 API（plan-2026-11-29 §5 契约，autoharvest 功能①）：
 *   GET  /api/v1/subscription/list                  → { rules, total }
 *   POST /api/v1/subscription/save                  （规则保存请求体）
 *   POST /api/v1/subscription/delete/{id}
 *   POST /api/v1/subscription/run/{id}              → 202 { jobId }（SUBSCRIPTION_REFRESH Job）
 *   GET  /api/v1/subscription/candidates?state=     → 分页 CandidateDto
 */

/** 订阅规则类型（后端 SubscriptionRule.kind 序号）。 */
export type SubscriptionKind = 0 | 1 | 2 | 3

/** 规则参数对象（后端 SubscriptionRuleParams；save 时字段平铺在请求体上）。 */
export interface SubscriptionRuleParams {
  keyword?: string | null
  /** 排除位掩码（候选 category 落在位上即拒；0=不筛）。 */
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
}

/** 订阅规则 DTO（后端 SubscriptionRuleDto）。 */
export interface SubscriptionRuleDto {
  id: number
  name: string
  /** 0=SUB_TAG, 1=KEYWORD, 2=TORRENT, 3=TOPLIST。 */
  kind: SubscriptionKind
  /** 类型参数——后端以**对象**下发（不是 JSON 字符串）。 */
  params: SubscriptionRuleParams
  /** LLM 甄别提示词片段（可空）。 */
  llmHint?: string | null
  enabled: boolean
  /** 下载标签（后端 DownloadLabel 枚举值）。 */
  label?: number | null
  /** 刷新间隔覆盖（分钟；null = 跟随全局周期）。 */
  intervalOverride?: number | null
  lastRunAt?: number | null
  lastResult?: string | null
  /** 增量刷新游标（服务器维护，只读回显）。 */
  cursor?: string | null
  time?: number | null
  lastModified?: number | null
}

/**
 * 规则保存请求体（新建 id 缺省/0，编辑携带 id）。
 * 后端 SubscriptionSaveRequest 是字段平铺（keyword/category/... 直接作为请求体
 * 字段，不是 params JSON 字符串），label 为 Int 枚举，intervalOverride 为可空分钟数。
 */
export interface SubscriptionSaveRequest {
  id?: number
  name: string
  kind: SubscriptionKind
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

/** 候选画廊（后端 CandidateDto；收件箱与 /subscription/candidates 共用）。 */
export interface CandidateDto {
  gid: number
  token: string
  title?: string | null
  titleJpn?: string | null
  /**
   * 封面缩略图 URL。契约枚举未列出 thumb，但收件箱要展示封面——作为前端侧
   * 扩展假设：缺失时渲染占位图标（旧服务器不下发 → undefined）。
   */
  thumb?: string | null
  simpleTags: string[]
  category: number
  rating?: number | null
  pages?: number | null
  /** 候选来源：rule=规则命中 / llm=LLM 甄别 / manual=手动添加。 */
  source?: string | null
  /** LLM 判定结果。 */
  verdict?: string | null
  confidence?: number | null
  rationale?: string | null
  model?: string | null
  costTokens?: number | null
  createdAt?: number | null
  actedOn?: number | null
}

/** GET /subscription/list 响应。 */
export interface SubscriptionListResponse {
  rules: SubscriptionRuleDto[]
  total: number
}

/** 202 Job 提交响应（统一 Job 模式，JobSubmitResponse）。 */
export interface JobSubmitResponse {
  jobId: string
}

/**
 * 候选列表的 state 过滤参数。后端把值 uppercase 后直接当 verdict 过滤，
 * 故 skip（模型输出不可用时的服务端兜底档）同样可取。
 */
export type CandidateState = 'pending' | 'accepted' | 'rejected' | 'skip'

/** 候选分页响应（后端 CandidateListResponse：{success,data,total}）。 */
export interface CandidateListResponse {
  success?: boolean
  data: CandidateDto[]
  total: number
}

export const subscriptionApi = {
  /** 规则列表。后端信封 {success, data:[...]}。 */
  async list(): Promise<SubscriptionRuleDto[]> {
    const { data } = await client.get<{ success?: boolean; data?: SubscriptionRuleDto[] }>(
      '/subscription/list',
    )
    return data.data ?? []
  },

  /** 保存规则（新建或更新，按 id 有无区分）。 */
  async save(request: SubscriptionSaveRequest): Promise<SubscriptionRuleDto> {
    const { data } = await client.post<SubscriptionRuleDto>('/subscription/save', request)
    return data
  },

  /** 删除规则。 */
  async delete(id: number): Promise<SubscriptionRuleDto> {
    const { data } = await client.post<SubscriptionRuleDto>(`/subscription/delete/${id}`)
    return data
  },

  /** 手动触发一次规则刷新（202 提交；进度经 STOMP /topic/jobs/all）。 */
  async run(id: number): Promise<JobSubmitResponse> {
    const { data } = await client.post<JobSubmitResponse>(`/subscription/run/${id}`)
    return data
  },

  /**
   * 候选列表（state 过滤）。
   *
   * 后端分页参数是 **offset/limit**（不是 page/pageSize），且 offset 以「条」为
   * 单位——本方法对外仍暴露页码，在此换算，调用方无需知情。
   */
  async candidates(state: CandidateState, page = 0, pageSize = 20): Promise<CandidateListResponse> {
    const { data } = await client.get<CandidateListResponse>('/subscription/candidates', {
      params: { state, offset: String(page * pageSize), limit: String(pageSize) },
    })
    return data
  },
}
