import client from './client'

/**
 * 规则反馈闭环 API（plan-2026-11-29 §4/§5 契约，功能③）：
 *   GET /api/v1/feedback/stats → { stats: RuleFeedbackStatsDto[] }
 *
 * 每规则转化统计（接受/已处理/忽略 + 转化率）驱动反馈闭环降级。
 */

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
  /** 转化率（0–1；accept / actedOn 口径，服务器计算）。 */
  conversionRate: number
}

/** GET /feedback/stats 响应信封。 */
export interface FeedbackStatsResponse {
  stats: RuleFeedbackStatsDto[]
}

export const feedbackApi = {
  /** 规则反馈统计（全部规则）。 */
  async stats(): Promise<RuleFeedbackStatsDto[]> {
    const { data } = await client.get<FeedbackStatsResponse>('/feedback/stats')
    return data.stats ?? []
  },
}
