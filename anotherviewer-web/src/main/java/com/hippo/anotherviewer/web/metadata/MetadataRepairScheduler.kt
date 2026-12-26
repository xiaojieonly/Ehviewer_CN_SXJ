package com.hippo.anotherviewer.web.metadata

import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.JobType
import com.hippo.anotherviewer.web.dto.MetadataRepairRequest
import com.hippo.anotherviewer.web.dto.MetadataRepairStatsDto
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.JobService
import com.hippo.anotherviewer.web.service.MetadataRepairService
import com.hippo.anotherviewer.web.service.ServerConfigService
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.Executors

/**
 * 元数据巡检调度（docs/plan-2026-12-06-metadata-repair.md §3.3）。
 *
 * 节奏默认 7 天（[ServerConfigService.KEY_METADATA_INTERVAL_MINUTES]，下限 6h）：
 * gdata 的元数据几乎不变，更密的巡检只是白打上游。
 *
 * **评论并在这条通道里**（2026-12-06）：评论是元数据的一种，同一次详情页就能拿全，
 * 没有独立的排程器。差异只在候选窗口——评论按
 * [ServerConfigService.KEY_COMMENT_REFRESH_DAYS]（默认 7 天，1..365 天）单独节流，
 * 与字段窗口互不影响；实体在 [MetadataRepairService.doRepair] 里按是否缺评论决定
 * 走 gdata 还是详情页。
 *
 * 与订阅调度的四点差异，都是刻意的：
 * 1. 开关默认关——首次上线先让用户手动跑一轮 dry-run 看量；
 * 2. 候选窗口是「水位 - 回看天数」而不是全库（回看不为 0，接住写完水位才落库的行）；
 * 3. 只补缺，配额已经过测算：缺字段走 gdata（25 条/请求），缺评论才逐条打详情页，
 *    因此不接预算器；纯字段的轮次根本碰不到列表页；
 * 4. 熔断 DOWN 时沉默跳过且**不推进水位**，下轮心跳再试。
 */
@Component
class MetadataRepairScheduler(
    private val repairService: MetadataRepairService,
    private val serverConfig: ServerConfigService,
    private val jobService: JobService,
    private val availability: EhAvailabilityService,
    @Value("\${anotherviewer.metadata.scan-interval-ms:60000}") private val scanIntervalMs: Long,
) {

    private val logger = LoggerFactory.getLogger(MetadataRepairScheduler::class.java)

    /** 单线程执行器：巡检串行，绝不占用下载 workerPool。 */
    private val repairExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "metadata-repair").apply { isDaemon = true }
    }

    @PostConstruct
    fun startupNote() {
        // 启动只记录状态，不自动跑一轮（避免服务重启即打上游）。
        logger.info(
            "元数据巡检调度器已启动：enabled={}，间隔 {} 分钟，扫描心跳 {} ms",
            serverConfig.getBoolean(ServerConfigService.KEY_METADATA_ENABLED, false),
            serverConfig.getLong(ServerConfigService.KEY_METADATA_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES),
            scanIntervalMs,
        )
    }

    /**
     * 心跳扫描：门控 → 到期判断 → 先写水位再串行跑。
     * 任何异常都吞掉只 WARN（非致命，下一轮心跳自愈）。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.metadata.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            // 1. KV 开关。
            if (!serverConfig.getBoolean(ServerConfigService.KEY_METADATA_ENABLED, false)) return

            // 2. 到期判断（下限 6h，默认 7 天）。
            val now = System.currentTimeMillis()
            val intervalMinutes = effectiveIntervalMinutes()
            val lastScan = serverConfig.getLong(ServerConfigService.KEY_METADATA_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return

            // 3. 熔断 gate：DOWN 沉默跳过本轮（水位不推进，下轮心跳再试）。
            if (availability.isBlocked()) {
                logger.debug("元数据巡检跳过：EH 熔断 DOWN（沉默，不触发探测）")
                return
            }

            // 4. 先写水位再跑（防重试风暴）。
            serverConfig.set(ServerConfigService.KEY_METADATA_LAST_SCAN, now.toString())

            // 5. 串行提交单线程 executor。
            repairExecutor.execute {
                try {
                    runIncremental(now)
                } catch (e: Exception) {
                    logger.warn("元数据巡检失败（非致命）：{}", e.message)
                }
            }
        } catch (e: Exception) {
            logger.warn("元数据巡检心跳失败（非致命）：{}", e.message)
        }
    }

    /** executor 内实际执行：只用窗口内的候选，结果摘要落 KV 供状态卡展示。 */
    private fun runIncremental(now: Long) {
        val lookbackDays = serverConfig.getLong(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, 7L)
            .coerceIn(0L, 365L)
        val since = now - lookbackDays * 86_400_000L
        val stats = repairService.repair(scope = MetadataRepairService.Scope.ALL, sinceMillis = since)
        serverConfig.set(ServerConfigService.KEY_METADATA_LAST_RESULT, summarize(stats))
        logger.info(
            "元数据巡检完成：examined={} changed={} fields={} requests={} missingToken={} notFound={} keyRejected={}",
            stats.rowsExamined, stats.rowsChanged, stats.fieldsChanged, stats.requests,
            stats.missingToken, stats.notFound, stats.keyRejected,
        )
    }

    /**
     * 手动触发：经 [JobService] 提交 METADATA_REPAIR 任务（每 type 单活，
     * 重复提交抛 IllegalStateException → 控制器映射 409）。
     *
     * 手动触发不要求开关开启（用户显式意图），也不看到期水位。
     */
    fun runNow(request: MetadataRepairRequest): JobSubmitResponse {
        val scope = parseScope(request.scope)
        val job = jobService.submit(
            JobType.METADATA_REPAIR,
            prep = { /* 无前置：参数已校验 */ },
            worker = { handle ->
                handle.stage(if (request.dryRun) "dry-run" else "repair")
                try {
                    val stats = repairService.repair(
                        scope = scope,
                        dryRun = request.dryRun,
                        sinceMillis = sinceMillisOf(request.sinceDays),
                        limit = request.limit ?: 0,
                        onProgress = { stage, processed, total -> handle.progress(stage, processed, total) },
                    )
                    // 手动跑完推进水位：刚处理过的行不必等下一轮再扫。
                    if (!request.dryRun && stats.rowsChanged > 0) {
                        serverConfig.set(ServerConfigService.KEY_METADATA_LAST_SCAN, System.currentTimeMillis().toString())
                        serverConfig.set(ServerConfigService.KEY_METADATA_LAST_RESULT, summarize(stats))
                    }
                    logger.info(
                        "手动元数据巡检完成：dryRun={} scope={} examined={} changed={} fields={}",
                        request.dryRun, scope, stats.rowsExamined, stats.rowsChanged, stats.fieldsChanged,
                    )
                } catch (e: Exception) {
                    logger.warn("手动元数据巡检失败：{}", e.message)
                    handle.stage("failed")
                    throw e
                }
            },
        )
        return JobSubmitResponse(job.jobId, job.state)
    }

    /**
     * 预览（同步）：内部限流跑一轮 dry-run，返回抽样统计供 UI 确认量级。
     * 同步是因为 dry-run 只读、且条数由调用方限制（默认 100 条 ≈ 4 批）。
     */
    fun preview(scope: MetadataRepairService.Scope, sinceDays: Int?, limit: Int): MetadataRepairStatsDto {
        val stats = repairService.repair(
            scope = scope,
            dryRun = true,
            sinceMillis = sinceMillisOf(sinceDays),
            limit = limit,
        )
        return repairService.toDto(stats)
    }

    fun effectiveIntervalMinutes(): Long =
        serverConfig.getLong(ServerConfigService.KEY_METADATA_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES)
            .coerceAtLeast(MIN_INTERVAL_MINUTES)

    /**
     * 评论刷新间隔（天）：评论变得比字段快，独立窗口。写入口虽有 @Min(1)/@Max(365)，
     * 但直写 KV 的脏值（如 99999）仍要在这里收敛到同一口径（P2-10），与
     * MetadataRepairService.commentsRetryBefore 的消费端 clamp 保持一致。
     */
    fun effectiveCommentRefreshDays(): Long =
        serverConfig.getLong(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, DEFAULT_COMMENT_REFRESH_DAYS)
            .coerceIn(MIN_COMMENT_REFRESH_DAYS, MetadataRepairService.RETRY_DAYS_MAX.toLong())

    /**
     * 概览里与评论有关的那几个数（状态卡用）。评论已没有独立开关——
     * 跟着元数据巡检的总开关走。窗口用自己的 [effectiveCommentRefreshDays]，
     * 与巡检的回看天数无关：候选口径必须和实体实际节流口径一致。
     */
    fun commentOverview(scope: MetadataRepairService.Scope): Map<String, Any> {
        val days = effectiveCommentRefreshDays()
        val since = System.currentTimeMillis() - days * 86_400_000L
        return mapOf(
            "refreshDays" to days,
            "due" to repairService.countCommentCandidates(scope, since),
        )
    }

    companion object {
        /** 下限 6 小时：再密只是重复拉同一批不变的数据。 */
        const val MIN_INTERVAL_MINUTES = 360L

        /** 默认 7 天。 */
        const val DEFAULT_INTERVAL_MINUTES = 7 * 24 * 60L

        /** 评论刷新下限 1 天：要逐条打详情页，比 gdata 贵一个数量级。 */
        const val MIN_COMMENT_REFRESH_DAYS = 1L

        /** 评论默认也是 7 天。 */
        const val DEFAULT_COMMENT_REFRESH_DAYS = 7L

        private fun sinceMillisOf(sinceDays: Int?): Long {
            val days = (sinceDays ?: 0).coerceIn(0, 3650)
            return if (days <= 0) 0L else System.currentTimeMillis() - days * 86_400_000L
        }

        fun parseScope(raw: String?): MetadataRepairService.Scope = when (raw?.lowercase()) {
            null, "", "all" -> MetadataRepairService.Scope.ALL
            "downloads" -> MetadataRepairService.Scope.DOWNLOADS
            "history" -> MetadataRepairService.Scope.HISTORY
            else -> throw IllegalArgumentException("scope 必须是 downloads/history/all：$raw")
        }

        fun summarize(stats: MetadataRepairService.RepairStats): String =
            "examined=${stats.rowsExamined} changed=${stats.rowsChanged} fields=${stats.fieldsChanged} " +
                "requests=${stats.requests} missingToken=${stats.missingToken} " +
                "notFound=${stats.notFound} keyRejected=${stats.keyRejected}"
    }
}
