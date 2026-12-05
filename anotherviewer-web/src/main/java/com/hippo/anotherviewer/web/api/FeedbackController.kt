package com.hippo.anotherviewer.web.feedback

import com.hippo.anotherviewer.web.dto.FeedbackStatsResponse
import com.hippo.anotherviewer.web.dto.RuleFeedbackStatsDto
import com.hippo.anotherviewer.web.api.errorEnvelope
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 规则转化反馈 REST（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2 L1 / §5）。
 *
 * - GET /stats?ruleId=  规则转化统计（省略 ruleId = 全部存活规则）。
 *
 * 只读接口：行为信号由客户端同步/直写触发写入，Web 侧不造信号。错误一律走
 * [errorEnvelope]（ApiErrors.kt）。
 */
@RestController
@RequestMapping("/api/v1/feedback")
class FeedbackController(
    private val feedbackService: FeedbackService,
) {

    /**
     * 转化统计：`{success, stats:[{ruleId, ruleName, acceptCount, actedOnCount,
     * ignoredCount, conversionRate}]}`。
     *
     * @param ruleId 可选；指定不存在的规则 → 404（区别于「存在但零样本」，后者正常回 0 行）。
     */
    @GetMapping("/stats")
    fun stats(@RequestParam(required = false) ruleId: Long?): ResponseEntity<*> {
        if (ruleId != null && ruleId <= 0) {
            return errorEnvelope(HttpStatus.BAD_REQUEST, "RULE_ID_INVALID", "ruleId 必须为正整数：$ruleId")
        }
        val stats = try {
            feedbackService.stats(ruleId)
        } catch (e: Exception) {
            return errorEnvelope(
                HttpStatus.INTERNAL_SERVER_ERROR, "FEEDBACK_STATS_FAILED",
                e.message ?: e.javaClass.simpleName,
            )
        }
        if (ruleId != null && stats.isEmpty()) {
            return errorEnvelope(HttpStatus.NOT_FOUND, "RULE_NOT_FOUND", "规则不存在或已删除: $ruleId")
        }
        return ResponseEntity.ok(
            FeedbackStatsResponse(success = true, stats = stats.map { it.toDto() }),
        )
    }

    /** 内部统计结构 → REST DTO。 */
    private fun RuleFeedbackStats.toDto() = RuleFeedbackStatsDto(
        ruleId = ruleId,
        ruleName = ruleName,
        acceptCount = acceptCount,
        actedOnCount = actedOnCount,
        ignoredCount = ignoredCount,
        conversionRate = conversionRate,
    )
}
