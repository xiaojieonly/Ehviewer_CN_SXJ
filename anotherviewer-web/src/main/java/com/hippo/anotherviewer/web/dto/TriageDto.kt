package com.hippo.anotherviewer.web.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * LLM 甄别 REST DTO（docs/plan-2026-11-29-autoharvest-llm-triage.md §3 / §5）。
 *
 * 收件箱条目复用功能①已建好的 [CandidateDto] / [CandidateListResponse]
 * （SubscriptionDto.kt：字段集 = gid/token/title/titleJpn/simpleTags/
 * category/rating/pages/source/verdict/confidence/rationale/model/costTokens/
 * createdAt/actedOn/subscriptionId，与本功能 /inbox 需求完全一致），本文件
 * 只新增本功能独有的两个形状：人工改判请求体 + LLM 连通测试响应体。
 */

/**
 * POST /api/v1/triage/decide/{gid} 请求体（人工改判，金标准信号，计划 §4.1）。
 *
 * verdict 只收 ACCEPT / REJECT（人工不产生 SKIP/PENDING——SKIP 是模型输出
 * 非法时的服务端兜底，PENDING 是候选初始态，都不应由人工裁决）。
 */
data class TriageDecideRequest(
    /** 人工裁决：ACCEPT / REJECT（大写；与 triage_decision.verdict 落库值对齐）。 */
    @field:NotBlank(message = "verdict must not be blank")
    @field:Pattern(regexp = "ACCEPT|REJECT", message = "verdict must be ACCEPT or REJECT")
    val verdict: String,
    /** 改判理由（可空；落 rationale 列，≤512）。 */
    @field:Size(max = 512, message = "reason too long (max 512)")
    val reason: String? = null,
)

/**
 * POST /api/v1/triage/test 响应（LLM 连通测试，形状对齐 ProxyController 的
 * ProxyTestResponse：一次极小 completion 的连通 + 可解析性探测）。
 *
 * @param success 连通 + 返回可解析即 true。
 * @param latencyMs 往返耗时（毫秒）。
 * @param error 失败原因（成功为空串）。
 */
data class TriageTestResponse(
    val success: Boolean,
    val latencyMs: Long = 0,
    val error: String = "",
)
