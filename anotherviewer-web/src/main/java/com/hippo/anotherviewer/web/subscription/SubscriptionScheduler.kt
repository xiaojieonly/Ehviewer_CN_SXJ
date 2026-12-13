package com.hippo.anotherviewer.web.subscription

import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.JobType
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.JobService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.service.SubscriptionBackfillService
import com.hippo.anotherviewer.web.service.SubscriptionBudgetService
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.Executors

/**
 * 订阅刷新调度器（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3 / §7）。
 *
 * 门控形状照抄 processing/ProcessingAutomation.periodicScan：
 * - KV 开关 subscription.automation_enabled（默认 false，用户显式开启）。
 * - subscription.last_scan + subscription.refresh_interval_minutes（最小 5，
 *   默认 60）到期判断；**未到期直接返回**。
 * - 到期先写 last_scan=now 再跑（防重试风暴，ProcessingAutomation:121 同形）。
 * - 单线程 executor 串行跑刷新（**不抢下载 workerPool**）。
 * - EH 熔断 DOWN 时沉默跳过本轮，绝不触发探测（计划 §7.2）。
 *
 * 手动触发：[runNow] 经 [JobService.submit] 提交 JobType.SUBSCRIPTION_REFRESH
 * 任务（每 type 单活守卫免费），供 REST「立即刷新」端点调用。
 */
@Component
class SubscriptionScheduler(
    private val serverConfig: ServerConfigService,
    private val availability: EhAvailabilityService,
    private val refreshService: SubscriptionRefreshService,
    private val budgetService: SubscriptionBudgetService,
    private val jobService: JobService,
    private val backfillService: SubscriptionBackfillService,
    private val ruleRepository: SubscriptionRuleRepository,
    // 心跳间隔（与 @Scheduled fixedDelayString 同源占位符）；当前未被方法体直接读取
    // （@Scheduled 经占位符自行解析间隔），保留为构造属性供未来自适应间隔逻辑使用。
    @Value("\${anotherviewer.subscription.scan-interval-ms:60000}") private val scanIntervalMs: Long,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionScheduler::class.java)

    /** 单线程刷新执行器：订阅刷新串行，绝不占用下载 workerPool。 */
    private val refreshExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "subscription-refresh").apply { isDaemon = true }
    }

    /**
     * 单线程追补执行器：历史扫库与刷新解耦，各自独立节奏。
     *
     * 刷新间隔可以很短（默认 60 分钟，可调到 5 分钟），但一轮 sweep 是 120 页
     * 的长时间任务（十几分钟）。若仍挂在刷新线程后面，短间隔会让 sweep 任务
     * 不断堆叠、首尾相接，把「每小时一轮」变成不间断抓取；因此 sweep 单独排队，
     * 由 [KEY_SUBSCRIPTION_BACKFILL_SWEEP_INTERVAL] 自己的水位控制节奏。
     */
    private val sweepExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "subscription-backfill").apply { isDaemon = true }
    }

    @PostConstruct
    fun startupNote() {
        // 启动只记录状态，不自动跑刷新（避免服务重启即打上游）。
        val enabled = serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_AUTOMATION_ENABLED, false)
        logger.info(
            "订阅调度器已启动：automation_enabled={}，刷新间隔 {} 分钟，扫描心跳 {} ms",
            enabled,
            serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_REFRESH_INTERVAL, 60L),
            scanIntervalMs,
        )
    }

    /**
     * 心跳扫描：门控 → 到期判断 → 先写水位再串行跑。
     * 任何异常都吞掉只 WARN（非致命，下一轮心跳自愈）。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.subscription.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            // 1. KV 开关。
            if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_AUTOMATION_ENABLED, false)) return

            val now = System.currentTimeMillis()

            // 2. 追补 sweep 独立节奏（见 sweepExecutor 注释）：与刷新解耦，
            //    心跳每分钟都检查，水位由 sweep_interval_minutes 控制。
            //    必须在刷新到期判断之前——否则刷新间隔（240 分钟）会把 sweep
            //    也拖成 4 小时一轮（2026-12-13 线上：16:15 之后 sweep 停摆）。
            scheduleBackfillSweepIfDue(now)

            // 3. 到期判断（最小 5 分钟，默认 60）。
            val intervalMinutes = serverConfig
                .getLong(ServerConfigService.KEY_SUBSCRIPTION_REFRESH_INTERVAL, 60L)
                .coerceAtLeast(5L)
            val lastScan = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return

            // 4. 熔断 gate：DOWN 沉默跳过本轮（last_scan 不推进，下轮心跳再试）。
            if (availability.isBlocked()) {
                logger.debug("订阅刷新跳过：EH 熔断 DOWN（沉默，不触发探测）")
                return
            }

            // 5. 限流冷却 gate（budget.noteRateLimited 推后的窗口）。
            if (budgetService.isRateLimited()) {
                logger.debug("订阅刷新跳过：限流冷却中")
                return
            }

            // 6. 先写水位再跑（防重试风暴）。
            serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN, now.toString())

            // 7. 串行提交单线程 executor。
            refreshExecutor.execute { runRefreshSafely() }
        } catch (e: Exception) {
            logger.warn("订阅调度心跳失败（非致命）：{}", e.message)
        }
    }

    /** executor 内实际执行（异常吞掉只 WARN，水位已先行写入）。 */
    private fun runRefreshSafely() {
        try {
            val summary = refreshService.refresh()
            logger.info(
                "订阅刷新完成：rules={} new={} accept={} reject={} ambiguous={} downloads={}{}",
                summary.rulesRun, summary.newCandidates, summary.accepted, summary.rejected,
                summary.ambiguous, summary.downloadsStarted,
                summary.skippedReason?.let { " skipped=$it" } ?: "",
            )
        } catch (e: Exception) {
            logger.warn("订阅刷新失败（非致命）：{}", e.message)
        }
    }

    /**
     * 追补 sweep 的独立到期判断：KV 开关/目标日期 → 熔断/限流 gate → 水位。
     *
     * 不健康时直接返回且**不写水位**，下一轮心跳再试（避免 DOWN 期间白耗一小时）。
     */
    private fun scheduleBackfillSweepIfDue(now: Long) {
        if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_ENABLED, false)) return
        if (serverConfig.get(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE, "").trim().isEmpty()) return
        if (availability.isBlocked()) {
            logger.debug("自动追补跳过：EH 熔断 DOWN（不推进水位）")
            return
        }
        if (budgetService.isRateLimited()) {
            logger.debug("自动追补跳过：限流冷却中（不推进水位）")
            return
        }
        val sweepIntervalMinutes = serverConfig
            .getLong(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_SWEEP_INTERVAL, 60L)
            .coerceAtLeast(5L)
        val lastSweep = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_LAST_SWEEP, 0L)
        if (now - lastSweep < sweepIntervalMinutes * 60_000L) return
        serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_LAST_SWEEP, now.toString())
        sweepExecutor.execute { runBackfillSweepSafely() }
    }

    /**
     * 自动追补 sweep：把订阅规则的历史缺口按 `target_date` 逐条补到断点。
     *
     * 门控与刷新同形：KV 开关（默认关）+ EH 熔断 + 限流冷却；每轮每个规则最多
     * `pages_per_tick` 页，剩余由 `SubscriptionBackfillService` 的持久化断点下一轮
     * 续跑。规则追到目标日期（或列表尽头）后写 `subscription.backfill.done.<id>.<date>`
     * 标记，改目标日期会自动重新开一轮。
     */
    private fun runBackfillSweepSafely() {
        try {
            if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_ENABLED, false)) return
            val targetDate = serverConfig
                .get(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE, "")
                .trim()
            if (targetDate.isEmpty()) return
            if (availability.isBlocked()) {
                logger.debug("自动追补跳过：EH 熔断 DOWN")
                return
            }
            if (budgetService.isRateLimited()) {
                logger.debug("自动追补跳过：限流冷却中")
                return
            }
            val pageLimit = serverConfig
                .getLong(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK, 20L)
                .toInt()
                .coerceIn(1, 200)
            val rules = ruleRepository.findByEnabledTrueAndDeletedFalseOrderByIdAsc()
            if (rules.isEmpty()) return

            logger.info(
                "自动追补开始：targetDate={} pagesPerTick={} rules={}",
                targetDate, pageLimit, rules.joinToString(",") { "${it.id}:${it.label ?: it.name}" },
            )
            for (rule in rules) {
                if (availability.isBlocked()) {
                    logger.info("自动追补中止：EH 熔断 DOWN")
                    return
                }
                val doneKey = ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_DONE_PREFIX + rule.id + "." + targetDate
                if (serverConfig.getBoolean(doneKey, false)) {
                    logger.debug("自动追补 rule={} 已追到 {}，跳过", rule.id, targetDate)
                    continue
                }
                val result = backfillService.backfill(
                    ruleId = rule.id,
                    postedAfter = targetDate,
                    pageLimit = pageLimit,
                )
                logger.info(
                    "自动追补 rule={} 本轮：pages={} new={} accept={} reject={} ambiguous={} downloads={} stop={} nextPage={} finished={}",
                    rule.id, result.pagesScanned, result.newCandidates, result.accepted,
                    result.rejected, result.ambiguous, result.downloadsStarted,
                    result.stoppedReason, result.nextPage, result.finished,
                )
                if (result.finished) {
                    serverConfig.setBoolean(doneKey, true)
                }
                // 封禁/限流/会话失效：本轮立即止步，下一 tick 再说。
                if (result.stoppedReason in UNHEALTHY_STOPS) {
                    logger.info("自动追补中止：rule={} stop={}", rule.id, result.stoppedReason)
                    return
                }
            }
            logger.info("自动追补本轮结束：targetDate={}", targetDate)
        } catch (e: Exception) {
            logger.warn("自动追补失败（非致命）：{}", e.message)
        }
    }

    private companion object {
        /** 需要立即中止整轮 sweep 的停止原因（上游不可用，继续只会放大封禁）。 */
        val UNHEALTHY_STOPS = setOf("BANNED", "RATE_LIMITED", "EH_UNAVAILABLE", "SESSION_INVALID", "INTERRUPTED")
    }

    /**
     * 手动触发：经 [JobService] 提交 SUBSCRIPTION_REFRESH 任务（每 type 单活，
     * 重复提交抛 IllegalStateException → 控制器映射 409）。
     *
     * @param ruleId 仅刷新指定规则（null = 全部启用规则）。
     * @return 提交回执（jobId + 初始状态）。
     */
    fun runNow(ruleId: Long? = null): JobSubmitResponse {
        val job = jobService.submit(
            JobType.SUBSCRIPTION_REFRESH,
            prep = { /* 无前置：手动触发不要求开关开启（用户显式意图） */ },
            worker = { handle ->
                handle.stage("refresh")
                try {
                    if (availability.isBlocked()) {
                        logger.info("手动订阅刷新跳过：EH 熔断 DOWN")
                        handle.stage("skipped:EH_UNAVAILABLE")
                    } else {
                        val summary = refreshService.refresh(ruleId)
                        handle.progress("refresh", summary.newCandidates.toLong(), summary.newCandidates.toLong())
                        logger.info(
                            "手动订阅刷新完成：rules={} new={} accept={} reject={} ambiguous={} downloads={}",
                            summary.rulesRun, summary.newCandidates, summary.accepted,
                            summary.rejected, summary.ambiguous, summary.downloadsStarted,
                        )
                    }
                } catch (e: Exception) {
                    logger.warn("手动订阅刷新失败：{}", e.message)
                    handle.stage("failed")
                }
            },
        )
        return JobSubmitResponse(job.jobId, job.state)
    }
}
