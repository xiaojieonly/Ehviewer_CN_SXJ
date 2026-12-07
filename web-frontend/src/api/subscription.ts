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
  /** 资料不全（AMBIGUOUS）时：DOWNLOAD（缺省）| SKIP。 */
  ambiguousPolicy?: string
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
  /** 资料不全（AMBIGUOUS）时：DOWNLOAD（缺省）| SKIP。 */
  ambiguousPolicy?: string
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

/**
 * 标签补全候选（后端 TagSuggestionDto）。
 *
 * 后端下发的是拆开的 [namespace]/[tag]，这里在容错解析时拼成前端唯一消费的
 * [value]（`namespace:tag`，无命名空间则裸名）——视图只需要一个可提交的串。
 * [translated] 是中文译名，只有本地词库命中才非空，只用于显示、不进 [value]。
 */
export interface TagSuggestion {
  /** 提交给规则的形态：`female:yuri` 或裸名。 */
  value: string
  /** 命名空间（无则空串）。 */
  namespace: string
  /** 去命名空间的标签名。 */
  tag: string
  /** 中文译名（无则空串），只做展示。 */
  translated: string
  /** 列表 key（站点标签 id；重复标签名也不会撞）。 */
  key: string
}

/**
 * 拉黑类型 = Android `SiteFilter.MODE_*`，与后端 `BlockedFilterDto.type` 同值。
 *
 * 0=标题（子串） 1=上传者（精确） 2=标签（裸名跨命名空间） 3=标签命名空间。
 */
export type BlockedFilterType = 0 | 1 | 2 | 3

/** 手机端拉黑项（后端 BlockedFilterDto）。
 *
 * 与 Android 的 `Filter` 表同一份数据：手机端拉黑经 sync 上行，WebUI 右键菜单
 * 写入的也落这张表并随之回显到手机。订阅刷新会按这些条目做最高优先级硬拒——
 * 被拉黑的上传者/标签，规则再符合也不会自动下载。
 */
export interface BlockedFilterDto {
  id: number
  /** Android SiteFilter.MODE_*：0=标题 1=上传者 2=标签 3=标签命名空间。 */
  type: number
  text: string
  enabled: boolean
}

/** 清理清单里的单条下载引用（后端 BlockedDownloadRefDto）。 */
export interface BlockedDownloadRef {
  id: number
  gid: number
  title: string | null
  /** 0=空闲 1=排队 2=下载中 3=完成 4=失败（Android DownloadInfo.STATE_*）。 */
  state: number
  /** 加入下载列表的时刻（epoch 毫秒）。 */
  time?: number
  done?: number
  total?: number
}

/**
 * 一个被拉黑上传者名下的下载行（后端 BlockedUploaderGroupDto）。
 *
 * `total` 是命中总条数，`downloads` 明细可能被服务端截断到每上传者 50 条——
 * 界面上显示的数字必须取 `total`。
 */
export interface BlockedUploaderGroup {
  uploader: string
  total: number
  /** state 1/2：将被取消（停止下载，文件留盘）。 */
  downloading: number
  /** state 3/4：将被删除（墓碑 + 移入回收站，可恢复）。 */
  finished: number
  downloads: BlockedDownloadRef[]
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

  /**
   * 标签补全。后端先查本地词库（不打站点），查不到才回退站点 tagsuggest。
   *
   * 两边都空、或者后端报错，这里一律回空数组——补全只是输入辅助，不该阻断手打。
   */
  async tagSuggest(query: string): Promise<TagSuggestion[]> {
    const needle = query.trim()
    if (!needle) return []
    try {
      const { data } = await client.get<{ success?: boolean; data?: unknown }>(
        '/subscription/tag-suggest',
        { params: { q: needle } },
      )
      const raw = Array.isArray(data?.data) ? data.data : []
      const rows: TagSuggestion[] = []
      for (const item of raw) {
        if (typeof item !== 'object' || item === null) continue
        const s = item as Record<string, unknown>
        const tag = typeof s.tag === 'string' ? s.tag.trim() : ''
        if (!tag) continue
        const namespace = typeof s.namespace === 'string' ? s.namespace.trim() : ''
        const value = namespace ? `${namespace}:${tag}` : tag
        rows.push({
          value,
          namespace,
          tag,
          translated: typeof s.translated === 'string' ? s.translated.trim() : '',
          key: typeof s.id === 'string' && s.id ? s.id : value,
        })
      }
      return rows
    } catch (error) {
      console.warn('[subscriptionApi] tag suggest failed', error)
      return []
    }
  },

  /**
   * 手机端拉黑清单（只读）。失败回空数组——这区只是展示，不该阻断规则管理。
   */
  async blocks(): Promise<BlockedFilterDto[]> {
    try {
      const { data } = await client.get<{ success?: boolean; data?: BlockedFilterDto[] }>(
        '/subscription/blocks',
      )
      return data.data ?? []
    } catch (error) {
      console.warn('[subscriptionApi] blocks failed', error)
      return []
    }
  },

  /**
   * 新增一条拉黑（WebUI 右键菜单 → 与手机端「Block the uploader / Block the tag」
   * 等价）。写的是同一张 `filter` 表，所以会随 sync 回显到手机。
   */
  async addBlock(type: BlockedFilterType, text: string): Promise<boolean> {
    try {
      await client.post('/subscription/blocks/add', { type, text })
      return true
    } catch (error) {
      console.warn('[subscriptionApi] addBlock failed', error)
      return false
    }
  },

  /** 撤销一条拉黑（墓碑化，与手机端删除同语义）。 */
  async removeBlock(type: BlockedFilterType, text: string): Promise<boolean> {
    try {
      const { data } = await client.post<{ removed?: boolean }>('/subscription/blocks/delete', {
        type,
        text,
      })
      return data.removed === true
    } catch (error) {
      console.warn('[subscriptionApi] removeBlock failed', error)
      return false
    }
  },

  /**
   * 拉黑上传者后：名下仍存在的下载行（按上传者分组）。
   *
   * 只返回**确实有命中**的上传者。清单由服务端按需计算，因此手机端拉黑同样
   * 会出现在这里——不需要前端知道「这次拉黑是新是旧」。
   */
  async pendingCleanup(): Promise<BlockedUploaderGroup[]> {
    try {
      const { data } = await client.get<{ data?: BlockedUploaderGroup[] }>(
        '/subscription/blocks/pending-cleanup',
      )
      return data.data ?? []
    } catch (error) {
      console.warn('[subscriptionApi] pendingCleanup failed', error)
      return []
    }
  },

  /**
   * 执行清理。
   *
   * 优先按**具体条目**（管理页勾选后提交 [downloadIds]）；传 [uploaders] 表示
   * 按上传者整组处理；两者都不传 = 处理全部命中项。
   *
   * 失败时返回 `null` 而不是零值结果：清理是破坏性操作，把网络错误伪装成
   * 「已处理 0 项」会让用户以为执行过了，从而不再重试。
   */
  async applyCleanup(target?: {
    uploaders?: string[]
    downloadIds?: number[]
  }): Promise<{ cancelled: number; deleted: number; uploaders: number } | null> {
    try {
      const body: { uploaders?: string[]; downloadIds?: number[] } = {}
      if (target?.downloadIds?.length) body.downloadIds = target.downloadIds
      else if (target?.uploaders?.length) body.uploaders = target.uploaders
      const { data } = await client.post<{
        cancelled?: number
        deleted?: number
        uploaders?: number
      }>('/subscription/blocks/pending-cleanup/apply', body)
      return {
        cancelled: data.cancelled ?? 0,
        deleted: data.deleted ?? 0,
        uploaders: data.uploaders ?? 0,
      }
    } catch (error) {
      console.warn('[subscriptionApi] applyCleanup failed', error)
      return null
    }
  },

  /**
   * 手动刷新本地标签词库，回导入条数（0 = 源没变或拉取失败，旧库保留）。
   */
  async refreshTagDictionary(): Promise<number> {
    const { data } = await client.post<{ imported?: number }>('/subscription/tag-dictionary/refresh')
    return typeof data?.imported === 'number' ? data.imported : 0
  },
}
