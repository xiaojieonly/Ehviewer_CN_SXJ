package com.hippo.anotherviewer.web.comment

import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.JobType
import com.hippo.anotherviewer.web.service.CommentFetchService
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.JobService
import com.hippo.anotherviewer.web.service.ServerConfigService
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.Executors

/**
 * 评论巡检调度（docs/plan-2026-12-06-comment-capture.md §3）。
 *
 * 节奏默认 7 天（[ServerConfigService.KEY_COMMENT_REFRESH_DAYS]，下限 1 天）：评论
 * 不像列表那样分钟级变化，更密只是白打详情页。
 *
 * 与元数据巡检的差异：元数据走 gdata（25 条/请求），评论只能一个 gid 一个详情页，
 * 因此单轮上限更小（[CommentFetchService.MAX_BATCH]）、批间必 sleep。四点门控同构：
 * 开关、到期、熔断、先写水位。
 */
@Component
class CommentRefreshScheduler(
    private val fetchService: CommentFetchService,
    private val serverConfig: ServerConfigService,
    private val jobService: JobService,
    private val availability: EhAvailabilityService,
    @Value("\${anotherviewer.comment.scan-interval-ms:60000}") private val scanIntervalMs: Long,
    @Value("\${anotherviewer.comment.batch-delay-ms:800}") private val batchDelayMs: Long,
) {
    private val logger = LoggerFactory.getLogger(CommentRefreshScheduler::class.java)

    private val refreshExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "comment-refresh").apply { isDaemon = true }
    }

    @PostConstruct
    fun startupNote() {
        logger.info(
            "评论巡检调度器已启动：enabled={}，间隔 {} 天，扫描心跳 {} ms",
            serverConfig.getBoolean(ServerConfigService.KEY_COMMENT_ENABLED, false),
            serverConfig.getLong(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, DEFAULT_REFRESH_DAYS),
            scanIntervalMs,
        )
    }

    /** 该 gid 现在是否值得抓：从未抓过，或已过刷新间隔。 */
    fun isDue(gid: Long): Boolean =
        fetchService.isDue(gid, System.currentTimeMillis() - effectiveRefreshDays() * 86_400_000L)

    @Scheduled(fixedDelayString = "\${anotherviewer.comment.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            if (!serverConfig.getBoolean(ServerConfigService.KEY_COMMENT_ENABLED, false)) return
            val now = System.currentTimeMillis()
            val intervalMinutes = effectiveRefreshDays() * 24 * 60
            val lastScan = serverConfig.getLong(ServerConfigService.KEY_COMMENT_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return
            if (availability.isBlocked()) {
                logger.debug("评论巡检跳过：EH 熔断 DOWN（沉默，不触发探测）")
                return
            }
            serverConfig.set(ServerConfigService.KEY_COMMENT_LAST_SCAN, now.toString())
            refreshExecutor.execute {
                try {
                    runIncremental()
                } catch (e: Exception) {
                    logger.warn("评论巡检失败（非致命）：{}", e.message)
                }
            }
        } catch (e: Exception) {
            logger.warn("评论巡检心跳失败（非致命）：{}", e.message)
        }
    }

    private fun runIncremental() {
        val retryBefore = System.currentTimeMillis() - effectiveRefreshDays() * 86_400_000L
        val stats = fetchService.refreshBatch(
            scope = CommentFetchService.Scope.ALL,
            limit = 0,
            retryBefore = retryBefore,
            delayMs = batchDelayMs,
        )
        serverConfig.set(ServerConfigService.KEY_COMMENT_LAST_RESULT, summarize(stats))
        logger.info(
            "评论巡检完成：candidates={} fetched={} failed={} noToken={} stored={}",
            stats.candidates, stats.fetched, stats.failed, stats.skippedNoToken, stats.commentsStored,
        )
    }

    /** 手动触发：每 type 单活，重复提交 409。 */
    fun runNow(dryRun: Boolean = false): JobSubmitResponse {
        val job = jobService.submit(
            JobType.COMMENT_REFRESH,
            prep = { },
            worker = { handle ->
                handle.stage(if (dryRun) "dry-run" else "refresh")
                try {
                    val retryBefore = Long.MAX_VALUE // dryRun/手动都当全量：不看节流
                    val stats = fetchService.refreshBatch(
                        scope = CommentFetchService.Scope.ALL,
                        limit = 0,
                        retryBefore = retryBefore,
                        delayMs = batchDelayMs,
                        onProgress = { stage, done, total -> handle.progress(stage, done, total) },
                    )
                    serverConfig.set(ServerConfigService.KEY_COMMENT_LAST_RESULT, summarize(stats))
                    if (!dryRun) {
                        serverConfig.set(ServerConfigService.KEY_COMMENT_LAST_SCAN, System.currentTimeMillis().toString())
                    }
                    logger.info("手动评论巡检完成：dryRun={} stats={}", dryRun, summarize(stats))
                } catch (e: Exception) {
                    logger.warn("手动评论巡检失败：{}", e.message)
                    handle.stage("failed")
                    throw e
                }
            },
        )
        return JobSubmitResponse(job.jobId, job.state)
    }

    fun effectiveRefreshDays(): Long =
        serverConfig.getLong(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, DEFAULT_REFRESH_DAYS)
            .coerceAtLeast(MIN_REFRESH_DAYS)

    /** 概览（状态卡）：水位统计 + 开关。 */
    fun overview(): Map<String, Any> {
        val retryBefore = System.currentTimeMillis() - effectiveRefreshDays() * 86_400_000L
        val due = fetchService.countDue(retryBefore)
        return mapOf(
            "enabled" to serverConfig.getBoolean(ServerConfigService.KEY_COMMENT_ENABLED, false),
            "refreshDays" to effectiveRefreshDays(),
            "lastScan" to serverConfig.getLong(ServerConfigService.KEY_COMMENT_LAST_SCAN, 0L),
            "lastResult" to serverConfig.get(ServerConfigService.KEY_COMMENT_LAST_RESULT),
            "due" to due,
        )
    }

    private companion object {
        const val MIN_REFRESH_DAYS = 1L
        const val DEFAULT_REFRESH_DAYS = 7L

        fun summarize(s: CommentFetchService.FetchStats): String =
            "candidates=${s.candidates} fetched=${s.fetched} failed=${s.failed} " +
                "noToken=${s.skippedNoToken} stored=${s.commentsStored} cancelled=${s.cancelled}"
    }
}
