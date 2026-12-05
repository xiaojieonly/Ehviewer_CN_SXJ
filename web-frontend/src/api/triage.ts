import client from './client'
import type { CandidateDto, JobSubmitResponse } from './subscription'

/**
 * LLM 甄别 API（plan-2026-11-29 §5 契约，功能②）：
 *   GET  /api/v1/triage/inbox?state=   → 收件箱（同 CandidateDto 形状）
 *   POST /api/v1/triage/decide/{gid}   → 人工判定覆写
 *   POST /api/v1/triage/run            → 202 { jobId }（LLM_TRIAGE Job）
 *   POST /api/v1/triage/test           → { success, latencyMs, error }（连接测试）
 */

/** 收件箱 state 过滤（同候选列表语义）。 */
export type TriageState = 'pending' | 'accepted' | 'rejected'

/** 人工判定覆写请求体。 */
export interface TriageDecideRequest {
  verdict: 'accept' | 'reject'
  /** 可选覆写理由（进反馈闭环）。 */
  reason?: string
}

/** POST /triage/test 响应（测试连接按钮）。 */
export interface TriageTestResult {
  success: boolean
  latencyMs?: number | null
  error?: string | null
}

export const triageApi = {
  /** 甄别收件箱。 */
  async inbox(state?: TriageState): Promise<CandidateDto[]> {
    const params: Record<string, string> = {}
    if (state) params.state = state
    const { data } = await client.get('/triage/inbox', { params })
    // 后端可能下发裸数组或 { candidates } 信封——两者容错。
    if (Array.isArray(data)) return data
    return (data as { candidates?: CandidateDto[] }).candidates ?? []
  },

  /** 人工判定覆写（覆盖 LLM 判定，进反馈闭环）。 */
  async decide(gid: number, request: TriageDecideRequest): Promise<boolean> {
    const { data } = await client.post(`/triage/decide/${gid}`, request)
    return data
  },

  /** 手动触发一轮 LLM 甄别（202 提交；进度经 STOMP /topic/jobs/all）。 */
  async run(): Promise<JobSubmitResponse> {
    const { data } = await client.post<JobSubmitResponse>('/triage/run')
    return data
  },

  /** 测试 LLM 连接（服务器侧发起，用当前已存配置）。 */
  async test(): Promise<TriageTestResult> {
    const { data } = await client.post<TriageTestResult>('/triage/test')
    return data
  },
}
