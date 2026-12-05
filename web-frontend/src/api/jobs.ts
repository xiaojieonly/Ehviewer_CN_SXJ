import client from './client'

/**
 * 统一后台任务（Job）共享类型（plan-2026-08-06 A1/A2）。
 *
 * 契约：`POST .../async` 类端点返回 202 `{jobId, state}`（Job 子集），随后经
 * STOMP `/topic/jobs/all`（+`/topic/jobs/{jobId}`）推送进度，跨刷新可用
 * `getJob` / `getActiveJob` 恢复。
 */

/**
 * Job 业务类型（A1）。autoharvest 扩展（plan-2026-11-29 §5）：
 *   REVERIFY           — 整本复验（文件完整性 Wave 3，后端已有）
 *   SUBSCRIPTION_REFRESH — 订阅规则刷新（功能①）
 *   LLM_TRIAGE         — LLM 内容甄别（功能②）
 *   METADATA_REPAIR    — 存量元数据巡检（plan-2026-12-06）
 *   COMMENT_REFRESH    — 评论抓取巡检（plan-2026-12-06-comment-capture）
 */
export type JobType =
  | 'IMPORT'
  | 'EXPORT'
  | 'RESTORE'
  | 'CACHE_CLEAR'
  | 'REVERIFY'
  | 'SUBSCRIPTION_REFRESH'
  | 'LLM_TRIAGE'
  | 'METADATA_REPAIR'
  | 'COMMENT_REFRESH'

/** Job 生命周期状态（A1）。 */
export type JobState = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED'

/** Job JSON schema（A1）。 */
export interface Job {
  jobId: string
  type: JobType
  state: JobState
  stage: string | null
  /** 0~100（total=0 时恒为 0，worker 端计算）。 */
  percent: number
  processed: number
  total: number
  startedAt: number | null
  completedAt: number | null
  error: string | null
  /** 按 type 结构化的终态结果（A1：IMPORT/EXPORT/RESTORE/CACHE_CLEAR 各不同）。 */
  result: unknown
}

export const jobsApi = {
  /** GET /api/v1/jobs/{jobId} — 未知 jobId 404 抛错，调用方 catch 处理。 */
  async getJob(jobId: string): Promise<Job> {
    const { data } = await client.get<Job>(`/jobs/${jobId}`)
    return data
  },

  /** GET /api/v1/jobs/active?type= — 无活跃任务返回 404 抛错，调用方 catch 视为无活跃。 */
  async getActiveJob(type: JobType): Promise<Job> {
    const { data } = await client.get<Job>('/jobs/active', { params: { type } })
    return data
  },
}
