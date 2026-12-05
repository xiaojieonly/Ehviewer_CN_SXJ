package com.hippo.anotherviewer.web.dto

/**
 * 规则转化统计响应项（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2 L1）。
 *
 * conversionRate 由服务侧做过零除保护，前端直接展示百分比即可；
 * ignoredCount 是「显著未落地」（超过忽略窗口仍无任何行为）的样本数，
 * 与 actedOnCount 互斥，二者之和不会超过 acceptCount。
 */
data class RuleFeedbackStatsDto(
    val ruleId: Long,
    val ruleName: String,
    val acceptCount: Int,
    val actedOnCount: Int,
    val ignoredCount: Int,
    val conversionRate: Float,
)

/** `GET /api/v1/feedback/stats` 的响应信封（与全库 success/data 同形）。 */
data class FeedbackStatsResponse(
    val success: Boolean,
    val stats: List<RuleFeedbackStatsDto>,
)
