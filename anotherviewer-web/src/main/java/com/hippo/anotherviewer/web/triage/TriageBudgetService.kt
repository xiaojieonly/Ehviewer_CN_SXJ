package com.hippo.anotherviewer.web.triage

import com.hippo.anotherviewer.web.service.ServerConfigService
import org.springframework.stereotype.Service

/**
 * LLM 甄别每日预算器（docs/plan-2026-11-29-autoharvest-llm-triage.md §3.3 / §7.4）。
 *
 * 形状照抄功能①的 service/SubscriptionBudgetService.kt：窗口起点 + 计数存
 * server_config KV，跨窗口（epoch-day）即重置。三处硬预算中的"LLM token/调用
 * 数"一处（计划 §7.4：全存 KV 可热调）。
 *
 * 键（字面量，与功能①的 subscription.budget.* 命名风格对齐）：
 * - "llm.budget_day"：当日窗口起点（epoch millis，0 = 未开窗口）。
 * - "llm.calls_today"：当日已用调用次数。
 * - "llm.tokens_today"：当日已消耗 token 数。
 *
 * 策略/阈值键复用 ServerConfigService 已有常量：
 * [ServerConfigService.KEY_LLM_DAILY_BUDGET]（默认 200 次/天）、
 * [ServerConfigService.KEY_LLM_CONFIDENCE_THRESHOLD]（默认 0.9）、
 * [ServerConfigService.KEY_LLM_AUTO_DOWNLOAD_POLICY]（默认 suggest）。
 */
@Service
class TriageBudgetService(private val serverConfig: ServerConfigService) {

    /** 每日调用预算（次/天；KV 可热调，默认 200）。 */
    val dailyBudget: Int
        get() = serverConfig
            .get(ServerConfigService.KEY_LLM_DAILY_BUDGET, DEFAULT_DAILY_BUDGET.toString())
            .toIntOrNull()
            ?.coerceIn(1, MAX_DAILY_BUDGET)
            ?: DEFAULT_DAILY_BUDGET

    /** 自动下载置信度阈值（0..1；auto_high_confidence 策略用）。 */
    val threshold: Double
        get() = serverConfig
            .get(ServerConfigService.KEY_LLM_CONFIDENCE_THRESHOLD, DEFAULT_THRESHOLD.toString())
            .toDoubleOrNull()
            ?.coerceIn(0.0, 1.0)
            ?: DEFAULT_THRESHOLD

    /**
     * 自动下载策略：suggest（默认，只进收件箱）/ auto_high_confidence
     * （≥threshold 且预算内才自动下载）/ always_auto（一律自动下载，仍受
     * 强规则硬校验与每日预算约束）。
     */
    val policy: String
        get() = serverConfig
            .get(ServerConfigService.KEY_LLM_AUTO_DOWNLOAD_POLICY, DEFAULT_POLICY)
            .trim()
            .lowercase()
            .ifBlank { DEFAULT_POLICY }

    /** 当日已用调用次数（跨天自动归零）。 */
    fun callsToday(): Int = ensureWindow().let { readCounter(KEY_CALLS_TODAY) }

    /** 当日已消耗 token（跨天自动归零）。 */
    fun tokensToday(): Int = ensureWindow().let { readCounter(KEY_TOKENS_TODAY) }

    /**
     * 预算是否仍允许发起一次 LLM 调用：当日窗口内调用次数 < 每日预算。
     * 调用方（LlmTriageService）在每轮判定前检查；耗尽时剩余候选保持
     * PENDING，下轮心跳/手动任务再试（计划 §3.3：判定缓存不丢）。
     */
    fun canCall(): Boolean = callsToday() < dailyBudget

    /**
     * 记账一次已发起的调用及其 token 消耗（无论判定成败都记——
     * 失败调用同样花配额，预算器按"发起"计数）。
     *
     * @param tokens 本次消耗 token（usage.total_tokens，缺失传 0）。
     */
    fun recordCall(tokens: Int) {
        ensureWindow()
        writeCounter(KEY_CALLS_TODAY, readCounter(KEY_CALLS_TODAY) + 1)
        writeCounter(KEY_TOKENS_TODAY, readCounter(KEY_TOKENS_TODAY) + tokens.coerceAtLeast(0))
    }

    /**
     * 跨天窗口重置：窗口起点不是"今天"（epoch-day）时归零两个计数器。
     * 实现上以 24h 滑动窗近似 epoch-day（与功能①预算器同形），语义上
     * "每日预算"按 24h 窗口计——简单、确定、无时区歧义。
     */
    private fun ensureWindow() {
        val now = System.currentTimeMillis()
        val windowStart = serverConfig.getLong(KEY_BUDGET_DAY, 0L)
        if (now - windowStart >= DAY_MS) {
            serverConfig.set(KEY_BUDGET_DAY, now.toString())
            serverConfig.set(KEY_CALLS_TODAY, "0")
            serverConfig.set(KEY_TOKENS_TODAY, "0")
        } else if (windowStart == 0L) {
            serverConfig.set(KEY_BUDGET_DAY, now.toString())
        }
    }

    private fun readCounter(key: String): Int =
        serverConfig.get(key, "0").toIntOrNull()?.coerceAtLeast(0) ?: 0

    private fun writeCounter(key: String, value: Int) {
        serverConfig.set(key, value.toString())
    }

    companion object {
        private const val KEY_BUDGET_DAY = "llm.budget_day"
        private const val KEY_CALLS_TODAY = "llm.calls_today"
        private const val KEY_TOKENS_TODAY = "llm.tokens_today"
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val DEFAULT_DAILY_BUDGET = 200
        private const val DEFAULT_THRESHOLD = 0.9
        private const val DEFAULT_POLICY = "suggest"
        private const val MAX_DAILY_BUDGET = 100_000

        /** 策略常量（供调用方比较，避免散落的字面量）。 */
        const val POLICY_SUGGEST = "suggest"
        const val POLICY_AUTO_HIGH_CONFIDENCE = "auto_high_confidence"
        const val POLICY_ALWAYS_AUTO = "always_auto"
    }
}
