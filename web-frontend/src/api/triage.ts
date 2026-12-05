import client from './client'
import type {
  CandidateDto,
  CandidateListResponse,
  CandidateState,
  JobSubmitResponse,
} from './subscription'

/**
 * LLM 甄别 API（plan-2026-11-29 §3/§5，功能②）：
 *   GET  /api/v1/triage/inbox?state=&offset=&limit= → CandidateListResponse
 *   POST /api/v1/triage/decide/{gid}                → CandidateDto（改判后的行）
 *   POST /api/v1/triage/run                         → 202 { jobId }（LLM_TRIAGE Job）
 *   POST /api/v1/triage/test                        → { success, latencyMs, error }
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

/** POST /triage/test 响应（测试连接按钮）。 */
export interface TriageTestResult {
  success: boolean
  latencyMs?: number | null
  error?: string | null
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

  /** 手动触发一轮 LLM 甄别（202 提交；进度经 STOMP /topic/jobs/all）。 */
  async run(): Promise<JobSubmitResponse> {
    const { data } = await client.post<JobSubmitResponse>('/triage/run')
    return data
  },

  /** 测试 LLM 连接（服务器侧发起，用当前已存配置；永远 200，成败在体内）。 */
  async test(): Promise<TriageTestResult> {
    const { data } = await client.post<TriageTestResult>('/triage/test')
    return data
  },
}
