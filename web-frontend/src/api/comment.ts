import client from './client'
import type { JobState } from './jobs'

/**
 * 评论 API。
 *
 * 两条来源，别混：
 * - `listComments` / `postComment` / `voteComment` 是**详情页评论区**用的老接口，
 *   现在 `list` 读的是服务端落库的站点评论（`gallery_comment` 表），本地留言也写同一张表；
 * - `getStatus` / `refresh` 是**评论抓取巡检**（docs/plan-2026-12-06-comment-capture.md §5）
 *   的运维面，设置页用。
 *
 * 评论只能一个 gid 打一次详情页（`?hc=1`），比 gdata 贵一个数量级，所以巡检默认关、
 * 默认 7 天，且开关/节奏走 PUT /api/v1/settings 的 comment 段。
 */

export interface CommentItem {
  id: number
  uploader: string
  comment: string
  time: string
  score: number
}

export interface CommentListResponse {
  comments: CommentItem[]
}

/** 202 提交回执（Job 子集，与其余异步端点同形）。 */
export interface CommentJobSubmitResponse {
  jobId: string
  state: JobState
}

/** GET /comment/status 快照。 */
export interface CommentRefreshStatus {
  enabled: boolean
  refreshDays: number
  /** 上一轮巡检开始（ms epoch）；从未跑过为 0。 */
  lastScan: number
  /** 上一轮结果摘要（人读）；从未跑过为 null。 */
  lastResult: string | null
  /** 当前到期候选量。 */
  due: number
}

export const commentApi = {
  async listComments(gid: number): Promise<CommentListResponse> {
    const { data } = await client.get<CommentListResponse>(`/comment/list/${gid}`)
    return data
  },

  async postComment(gid: number, comment: string): Promise<{ success: boolean }> {
    const { data } = await client.post('/comment/post', { gid, comment })
    return data
  },

  async voteComment(gid: number, commentId: number, vote: number): Promise<{ success: boolean }> {
    const { data } = await client.post('/comment/vote', { gid, commentId, vote })
    return data
  },

  async getStatus(): Promise<CommentRefreshStatus> {
    const { data } = await client.get<CommentRefreshStatus>('/comment/status')
    return data
  },

  /** 手动全量刷新（409 COMMENT_REFRESH_RUNNING = 已有任务在跑）。 */
  async refresh(): Promise<CommentJobSubmitResponse> {
    const { data } = await client.post<CommentJobSubmitResponse>('/comment/refresh')
    return data
  },
}
