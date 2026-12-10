package com.hippo.anotherviewer.web.service

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * 订阅预算器（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3 point 2 / §7.1）。
 *
 * ## 当前策略：配额已取消，只保留限流冷却
 *
 * 用户要求订阅侧不设配额——找到可用条目就直接进下载队列，真正的节流由下载器
 * 自身的并发上限与每页延迟负责。因此 [canFetch] / [canAutoDownload] 不再按计数
 * 拦截，计数只保留作观测（WebUI 与日志仍可看到用量）。
 *
 * 唯一保留的闸是 **509/限流冷却**（[noteRateLimited]）：那是站点给我们的信号，
 * 不是我们自己设的配额，撞上就该停一会儿。
 *
 * 历史背景：原设计有每小时请求上限（12）与每日自动下载上限（30），后者还是
 * 硬编码常量、无法热调，导致当天用满后整日不再下载。
 *
 * 单用户部署，无属主维度。所有方法幂等、无副作用异常外泄（失败只 WARN）。
 */
@Service
class SubscriptionBudgetService(
    private val serverConfig: ServerConfigService,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionBudgetService::class.java)

    companion object {
        /** 本服务私有的 server_config 键（不动 ServerConfigService companion）。 */
        object KEYS {
            /** 当前小时窗起点（epoch ms，整点对齐）。 */
            const val HOUR_WINDOW_START = "subscription.budget.hour_window_start"

            /** 当前小时窗内已发起的上游请求数。 */
            const val HOUR_REQUESTS = "subscription.budget.hour_requests"

            /** 当前自然日窗起点（epoch ms，UTC 日界对齐）。 */
            const val DAY_WINDOW_START = "subscription.budget.day_window_start"

            /** 当前自然日内已触发的自动下载数。 */
            const val DAY_AUTO_DOWNLOADS = "subscription.budget.day_auto_downloads"

            /** 限流冷却截止时刻（epoch ms，0 = 无冷却）。 */
            const val RATE_LIMIT_UNTIL = "subscription.budget.rate_limit_until"

            /** 冷却窗长度（分钟）。 */
            const val RATE_LIMIT_COOLDOWN_MINUTES = "subscription.budget.rate_limit_cooldown_minutes"
        }

        /**
         * 每小时上游请求上限。
         *
         * **已关闭（不再限制）**：用户明确要求订阅侧不设配额，找到可用条目就直接
         * 入下载队列；真正的节流由下载器自己的并发/延迟控制负责。
         * 计数仍保留（观测用），限流冷却也仍然生效。
         */
        const val MAX_REQUESTS_PER_HOUR = Long.MAX_VALUE

        /**
         * 每日新增自动下载上限。
         *
         * **已关闭（不再限制）**：原值 30 会在当天用完后再也不下载，而且实现是
         * 硬编码常量、无法热调。用户要求「只要下载本身有速度限制即可」。
         */
        const val MAX_AUTO_DOWNLOADS_PER_DAY = Long.MAX_VALUE

        /** 默认刷新间隔（分钟）——计划 §7 保守默认。 */
        const val DEFAULT_REFRESH_INTERVAL_MINUTES = 60L

        /** 默认限流冷却窗（分钟）。 */
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MINUTES = 30L

        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 86_400_000L
        private const val MINUTE_MS = 60_000L
    }

    /**
     * 是否允许发起上游请求。
     *
     * 配额已取消（见 [MAX_REQUESTS_PER_HOUR]），只保留限流冷却：上游明确回过
     * 509/429 时仍要停一会儿，那是对站点信号的反应，不是我们自己设的配额。
     */
    fun canFetch(): Boolean {
        val rateUntil = serverConfig.getLong(KEYS.RATE_LIMIT_UNTIL, 0L)
        return rateUntil <= System.currentTimeMillis()
    }

    /** 记一次上游请求（在 canFetch()=true 之后调用；跨窗时重置计数）。 */
    fun recordFetch() {
        val now = System.currentTimeMillis()
        val windowStart = serverConfig.getLong(KEYS.HOUR_WINDOW_START, 0L)
        val current = if (now - windowStart >= HOUR_MS) {
            serverConfig.set(KEYS.HOUR_WINDOW_START, now.toString())
            0L
        } else {
            serverConfig.getLong(KEYS.HOUR_REQUESTS, 0L)
        }
        serverConfig.set(KEYS.HOUR_REQUESTS, (current + 1).toString())
    }

    /**
     * 是否允许触发新的自动下载。
     *
     * 配额已取消（见 [MAX_AUTO_DOWNLOADS_PER_DAY]）：命中即入队，节流交给下载器
     * 自身的并发上限与每页延迟。
     */
    fun canAutoDownload(): Boolean = true

    /** 记一次自动下载触发（跨日时重置计数）。 */
    fun recordAutoDownload() {
        val now = System.currentTimeMillis()
        val dayStart = serverConfig.getLong(KEYS.DAY_WINDOW_START, 0L)
        val current = if (now - dayStart >= DAY_MS) {
            serverConfig.set(KEYS.DAY_WINDOW_START, now.toString())
            0L
        } else {
            serverConfig.getLong(KEYS.DAY_AUTO_DOWNLOADS, 0L)
        }
        serverConfig.set(KEYS.DAY_AUTO_DOWNLOADS, (current + 1).toString())
    }

    /**
     * 上游返回 509 / 限流信号时调用：把 subscription.last_scan 推后一个冷却
     * 窗，让调度器沉默跳过（绝不触发探测——计划 §7.2 熔断无自动恢复同理）。
     */
    fun noteRateLimited() {
        val cooldownMinutes = serverConfig
            .getLong(KEYS.RATE_LIMIT_COOLDOWN_MINUTES, DEFAULT_RATE_LIMIT_COOLDOWN_MINUTES)
            .coerceAtLeast(5L)
        val now = System.currentTimeMillis()
        val until = now + cooldownMinutes * MINUTE_MS
        serverConfig.set(KEYS.RATE_LIMIT_UNTIL, until.toString())
        // 复用调度水位键推后下一轮扫描（SubscriptionScheduler 的到期判断读它）。
        serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN, now.toString())
        logger.warn("上游限流/509：订阅刷新冷却 {} 分钟（至 {}）", cooldownMinutes, until)
    }

    /** 限流冷却是否仍在生效（供调度器日志/控制器展示）。 */
    fun isRateLimited(): Boolean =
        serverConfig.getLong(KEYS.RATE_LIMIT_UNTIL, 0L) > System.currentTimeMillis()

    /** 当前小时窗已用请求数（观测用）。 */
    fun hourRequestsUsed(): Long {
        val now = System.currentTimeMillis()
        val windowStart = serverConfig.getLong(KEYS.HOUR_WINDOW_START, 0L)
        return if (now - windowStart >= HOUR_MS) 0L else serverConfig.getLong(KEYS.HOUR_REQUESTS, 0L)
    }

    /** 当前日窗已用自动下载数（观测用）。 */
    fun dayAutoDownloadsUsed(): Long {
        val now = System.currentTimeMillis()
        val dayStart = serverConfig.getLong(KEYS.DAY_WINDOW_START, 0L)
        return if (now - dayStart >= DAY_MS) 0L else serverConfig.getLong(KEYS.DAY_AUTO_DOWNLOADS, 0L)
    }
}