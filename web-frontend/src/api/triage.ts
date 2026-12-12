import client from './client'
import type {
  CandidateDto,
  CandidateListResponse,
  CandidateState,
} from './subscription'

/**
 * 候选记录 API（规则引擎判定 + 人工改判；内置 LLM 甄别已于 2026-12-12 废弃）：
 *   GET  /api/v1/triage/inbox?state=&offset=&limit= → CandidateListResponse
 *   POST /api/v1/triage/decide/{gid}                → CandidateDto（改判后的行）
 *
 * 外部 Agent 通过平台 AI API 读取/决策候选，见 docs/logging-ai-api-design.md。
 *
 * 与 /subscription/candidates 的区别：state 是**严格**枚举（未知值 400
 * STATE_INVALID 而非静默当 all），且多一档 skip（模型输出不可用时的服务端兜底）。
 */

/** 收件箱 state 过滤（含 all / skip，均为后端接受值）。 */
export type TriageState = CandidateState | 'all'

/** 人工判定覆写请求体：只有 ACCEPT/REJECT（SKIP/PENDING 不是人工口径）。 */
export interface TriageDecideRequest {
  verdict: 'accept' | 'reject'
  /** 可选覆写理由（≤512，落 rationale）。 */
  reason?: string
}

export const triageApi = {
  /** 甄别收件箱（默认 state=all）。 */
  async inbox(state: TriageState = 'all', offset = 0, limit = 100): Promise<CandidateListResponse> {
    const { data } = await client.get<CandidateListResponse>('/triage/inbox', {
      params: { state, offset, limit },
    })
    return data
  },

  /** 人工判定覆写（金标准信号：落 source=manual，重置 actedOn）。 */
  async decide(gid: number, request: TriageDecideRequest): Promise<CandidateDto> {
    const { data } = await client.post<CandidateDto>(`/triage/decide/${gid}`, request)
    return data
  },
}
