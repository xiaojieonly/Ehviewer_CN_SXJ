import client from './client'

export interface DownloadSettings {
  path: string
  downloadDelay: number
  downloadTimeout: number
  maxConcurrentGalleries: number
  maxConcurrentImages: number
}

export interface CacheSettings {
  path: string
  sizeMb: number
  /** 内存池上限（MB，64–32768，Wave 3a 热键 cache.memory_pool_mb）；保存即热生效，
   *  服务端有效上限再受 JVM 堆约束 min(配置值, 最大堆/2) 钳制。 */
  memoryPoolMb: number
}

export interface SmbSettings {
  enabled: boolean
}

export interface SecuritySettings {
  requireAuth: boolean
  sessionTimeout: number
}

export interface ProcessingSettings {
  enabled: boolean
  defaultType: string
  outputFormat: string
  outputQuality: number
  /** EntryPoint（图像处理副武器）端点；token 永不回传，只报 entrypointTokenSet。 */
  entrypointUrl: string
  /** True when an EntryPoint API token is stored server-side (GET only). */
  entrypointTokenSet?: boolean
  /** Write-only: GET never echoes the token; omitting it on PUT keeps the stored value (D1). */
  entrypointToken?: string
  /** 下载完成后自动处理。 */
  automationEnabled: boolean
  /** 定期补跑未处理页。 */
  periodicEnabled: boolean
  periodicIntervalMinutes: number
  /** 增强图留存清理总开关：关闭时服务端清理轮一个文件都不删。 */
  enhancedRetentionEnabled: boolean
  /** 增强图磁盘限额（MB，512–102400；服务端对脏值同样钳制）。 */
  enhancedMaxSizeMb: number
}

export interface ProxySettings {
  enabled: boolean
  type: string
  host: string
  port: number
  username: string
  /** Backend echoes "" here — never the stored value; omit on PUT to keep the stored password. */
  password: string
  /** True when a proxy password is stored server-side (GET only). */
  proxyPasswordSet?: boolean
}

/** LLM 自动下载策略（后端 llm.auto_download_policy）。 */
export type AutoDownloadPolicy = 'suggest' | 'auto_high_confidence' | 'always_auto'

/**
 * LLM 甄别配置（autoharvest plan-2026-11-29 §3/§5；GET /settings 的 llm 段）。
 * apiKey 遵守 D1：服务端加密存储（enc:v1:），GET 永不回明文——只报 apiKeySet。
 *
 * 字段全部可选：Settings 里 llm 为 `llm?: LlmSettings`，旧服务器不下发该段时
 * 视图直接按缺省渲染；PUT 提交时后端只覆盖下发字段。
 */
export interface LlmSettings {
  /** 总开关：关闭后 LLM 甄别不运行（规则引擎照常）。 */
  enabled: boolean
  /** OpenAI 兼容端点 Base URL（如 https://api.openai.com/v1）。 */
  baseUrl: string
  /** 模型名（如 gpt-4o-mini）。 */
  model: string
  /** True when an API key is stored server-side (GET only). */
  apiKeySet?: boolean
  /** 系统提示词（甄别指令，可多行）。 */
  systemPrompt?: string
  /** 每日调用预算（次；预算器门控，0 = 不限制）。 */
  dailyCallBudget?: number
  /** LLM 置信度阈值（0–1；低于该值不进自动接受档）。 */
  confidenceThreshold?: number
  /** 自动下载策略：suggest=只建议 / auto_high_confidence=高置信自动 / always_auto=全量自动。 */
  autoDownloadPolicy?: AutoDownloadPolicy
}

/** LLM 配置更新请求体（PUT /settings 的 llm 段；apiKey 留空 = 保留旧值）。 */
export interface LlmSettingsUpdate {
  enabled?: boolean
  baseUrl?: string
  model?: string
  /** Write-only: GET never echoes the key; omitting it on PUT keeps the stored value (D1). */
  apiKey?: string
  systemPrompt?: string
  dailyCallBudget?: number
  confidenceThreshold?: number
  autoDownloadPolicy?: AutoDownloadPolicy
}

export interface Settings {
  download: DownloadSettings
  cache: CacheSettings
  smb: SmbSettings
  security: SecuritySettings
  processing: ProcessingSettings
  proxy: ProxySettings
  /** LLM 甄别配置（autoharvest §5；旧服务器不下发时调用方需容错）。 */
  llm?: LlmSettings
  /** 存量元数据巡检（plan-2026-12-06；旧服务器不下发时调用方需容错）。 */
  metadata?: MetadataSettings
}

/** 存量元数据巡检配置（GET /settings 的 metadata 段）。 */
export interface MetadataSettings {
  enabled: boolean
  /** 巡检间隔（分钟；下限 360，默认 10080 = 7 天）。 */
  intervalMinutes: number
  /** 增量回看天数。 */
  lookbackDays: number
  /**
   * 评论重抓窗口（天；下限 1，默认 7）。评论是元数据的一部分——跟着上面那组
   * 开关与水位走，只有重抓节奏单独可调：它要逐条打详情页，比 gdata 贵一个数量级。
   */
  commentRefreshDays: number
}

/** 巡检配置更新请求体（PUT /settings 的 metadata 段；缺省字段保留旧值）。 */
export interface MetadataSettingsUpdate {
  enabled?: boolean
  intervalMinutes?: number
  lookbackDays?: number
  /** 评论重抓窗口（天）。 */
  commentRefreshDays?: number
}

/** 评论配置并入 metadata 段后，这两个别名只剩读旧代码时顺眼。 */
export type CommentSettings = MetadataSettings
export type CommentSettingsUpdate = MetadataSettingsUpdate

/**
 * PUT /settings 请求体：按段整体提交的可选补丁。
 * llm 段用写入形状 {@link LlmSettingsUpdate}——apiKey 只存在于写入侧，
 * 因此不能复用读形状 LlmSettings（否则调用方必须伪造一个 apiKey 字段）。
 */
export type SettingsUpdate = Partial<Omit<Settings, 'llm' | 'metadata'>> & {
  llm?: LlmSettingsUpdate
  metadata?: MetadataSettingsUpdate
}

export const settingsApi = {
  async get(): Promise<Settings> {
    const { data } = await client.get('/settings')
    return data
  },

  async update(settings: SettingsUpdate): Promise<boolean> {
    const { data } = await client.put('/settings', settings)
    return data
  },
}
