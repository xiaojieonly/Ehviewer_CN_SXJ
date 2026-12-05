import client from './client'

/**
 * 评论 API。
 *
 * 评论**是元数据的一部分**：它跟着元数据巡检一起抓（同一次详情页 `?hc=1` 就把字段
 * 与评论一并拿回），所以这里没有 `/status`、`/refresh` —— 巡检面统一在
 * {@link ./metadata}，配置面统一在 `PUT /settings` 的 `metadata` 段
 * （其中的 `commentRefreshDays` 只调评论重抓窗口）。
 *
 * 本模块只剩评论区自身的三个动作：读、写、投票。`list` 读的是服务端落库的
 * 站点评论（`gallery_comment` 表），本地留言也写同一张表、以负 id 标记。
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
}
