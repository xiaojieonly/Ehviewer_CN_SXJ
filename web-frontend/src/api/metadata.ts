import client from './client'
import type { JobState } from './jobs'

/**
 * 存量元数据巡检 API（docs/plan-2026-12-06-metadata-repair.md §5）：
 *   GET  /api/v1/metadata/status                     → 开关/节奏/水位 + 候选量（状态卡）
 *   GET  /api/v1/metadata/preview?scope=&sinceDays=  → 同步 dry-run 抽样（可选，页面不再用）
 *   POST /api/v1/metadata/repair                     → 202 JobSubmitResponse（轮询 /jobs/{jobId}）
 *
 * **评论并在这条通道里**：评论是元数据的一种，同一次详情页就能拿全，没有独立排程器。
 * 差异只在候选窗口——`commentRefreshDays` 单独节流（见设置 metadata 段）。
 *
 * 开关与节奏不在这里，走 PUT /api/v1/settings 的 metadata 段（与其余设置同一条管线）。
 * scope：downloads | history | all。
 */

/** 202 提交回执（Job 子集，与其余异步端点同形）。 */
export interface MetadataJobSubmitResponse {
  jobId: string
  state: JobState
}

/** 巡检范围。 */
export type MetadataScope = 'downloads' | 'history' | 'all'

/** GET /metadata/status 快照。 */
export interface MetadataStatus {
  enabled: boolean
  intervalMinutes: number
  lookbackDays: number
  /** 上一轮巡检开始（ms epoch）；从未跑过为 null。 */
  lastScan: number | null
  /** 上一轮结果摘要（人读）；从未跑过为 null。 */
  lastResult: string | null
  /** 当前候选量（下载库 / 历史库，按回看窗口）。 */
  downloadCandidates: number
  historyCandidates: number
  /**
   * 评论：是元数据的一部分，没有独立开关，只有自己的重抓窗口与到期量。
   * 到期量单列，因为评论撞在同一个巡检里、是最贵的那部分。
   */
  commentRefreshDays: number
  commentCandidates: number
}

/** 一次巡检统计（预览响应与 Job.result 同形）。 */
export interface MetadataRepairStats {
  rowsExamined: number
  rowsChanged: number
  /** 字段名 → 实际补全条数。 */
  fields: Record<string, number>
  missingToken: number
  notFound: number
  keyRejected: number
  requests: number
  blocked: boolean
  dryRun: boolean
}

/** POST /metadata/repair 请求体。 */
export interface MetadataRepairRequest {
  scope?: MetadataScope
  /** >0 = 只补最近 N 天改过的行。 */
  sinceDays?: number
  dryRun?: boolean
  limit?: number
}

export const metadataApi = {
  async getStatus(): Promise<MetadataStatus> {
    const { data } = await client.get<MetadataStatus>('/metadata/status')
    return data
  },

  /** dry-run 抽样：不写库、不推进水位。页面已改走全量，保留供脚本/排查用。 */
  async preview(scope: MetadataScope = 'all', sinceDays?: number, limit = 100): Promise<MetadataRepairStats> {
    const { data } = await client.get<MetadataRepairStats>('/metadata/preview', {
      params: { scope, sinceDays, limit },
    })
    return data
  },

  /** 提交巡检任务（409 METADATA_REPAIR_RUNNING = 已有任务在跑）。 */
  async repair(body: MetadataRepairRequest): Promise<MetadataJobSubmitResponse> {
    const { data } = await client.post<MetadataJobSubmitResponse>('/metadata/repair', body)
    return data
  },
}
