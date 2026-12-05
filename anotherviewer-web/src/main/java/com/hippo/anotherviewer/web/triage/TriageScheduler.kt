package com.hippo.anotherviewer.web.triage

import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.JobType
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.JobService
import com.hippo.anotherviewer.web.service.ServerConfigService
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.Executors

/**
 * LLM 甄别调度器（docs/plan-2026-11-29-autoharvest-llm-triage.md §3.2 / §7）。
 *
 * 门控形状照抄 processing/ProcessingAutomation.periodicScan 与功能①的
 * subscription/SubscriptionScheduler.periodicScan：
 * - KV 开关 [ServerConfigService.KEY_LLM_ENABLED]（默认 false，用户显式开启）。
 * - 到期判断：复用订阅刷新水位 [ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN]
 *   + 刷新间隔（LLM 判定挂在订阅刷新之后，同节奏；不另设间隔键，避免配置面
 *   膨胀——计划 §3.2 判定是刷新的尾段 stage）。
 * - 到期先写水位再跑（防重试风暴）。
 * - 单线程 executor 串行跑判定（**不抢下载 workerPool**）。
 * - EH 熔断 DOWN 时沉默跳过本轮，绝不触发探测（计划 §7.2）。
 *
 * 候选来源：triage_decision 表中 verdict=PENDING 的行（功能①规则引擎对
 * AMBIGUOUS 候选落 PENDING 行，本调度器把它们捞出来跑 LLM 精判）。行上
 * 已存列表级信号（token/title/titleJpn/simpleTags/category/rating/pages），
 * 缺 posted/uploader/language——[LlmTriageService.buildUserPrompt] 对缺失
 * 字段容忍（空串），判定"标签级偏好"足够（计划 §3.2）。
 *
 * 手动触发：[runNow] 经 [JobService.submit] 提交 JobType.LLM_TRIAGE 任务
 * （每 type 单活守卫免费），供 POST /api/v1/triage/run「批量判定」端点调用。
 */
@Component
class TriageScheduler(
    private val serverConfig: ServerConfigService,
    private val availability: EhAvailabilityService,
    private val triageRepository: TriageDecisionRepository,
    private val triageService: LlmTriageService,
    private val budgetService: TriageBudgetService,
    private val jobService: JobService,
    private val usernameProvider: CurrentUsernameProvider,
    @Value("\${anotherviewer.triage.scan-interval-ms:60000}") private val scanIntervalMs: Long,
) {

    private val logger = LoggerFactory.getLogger(TriageScheduler::class.java)

    /** 单线程判定执行器：LLM 判定串行，绝不占用下载 workerPool。 */
    private val triageExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llm-triage").apply { isDaemon = true }
    }

    @PostConstruct
    fun startupNote() {
        // 启动只记录状态，不自动跑判定（避免服务重启即花 token）。
        val enabled = serverConfig.getBoolean(ServerConfigService.KEY_LLM_ENABLED, false)
        logger.info(
            "LLM 甄别调度器已启动：llm.enabled={}，每日预算 {} 次，策略 {}，扫描心跳 {} ms",
            enabled,
            budgetService.dailyBudget,
            budgetService.policy,
            scanIntervalMs,
        )
    }

    /**
     * 心跳扫描：门控 → 到期判断 → 先写水位再串行跑。
     * 任何异常都吞掉只 WARN（非致命，下一轮心跳自愈）。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.triage.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            // 1. KV 开关（计划 §3.2：LLM 甄别默认关，用户显式开启）。
            if (!serverConfig.getBoolean(ServerConfigService.KEY_LLM_ENABLED, false)) return

            // 2. 到期判断：挂在订阅刷新节奏上（复用 last_scan 水位 + 刷新间隔）。
            val now = System.currentTimeMillis()
            val intervalMinutes = serverConfig
                .getLong(ServerConfigService.KEY_SUBSCRIPTION_REFRESH_INTERVAL, 60L)
                .coerceAtLeast(15L)
            val lastScan = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return

            // 3. 熔断 gate：DOWN 沉默跳过本轮（last_scan 不推进，下轮心跳再试）。
            if (availability.isBlocked()) {
                logger.debug("LLM 判定跳过：EH 熔断 DOWN（沉默，不触发探测）")
                return
            }

            // 4. 预算 gate：当日预算耗尽则跳过（不写水位，下轮再试）。
            if (!budgetService.canCall()) {
                logger.debug("LLM 判定跳过：每日预算耗尽")
                return
            }

            // 5. 先写水位再跑（防重试风暴，与订阅刷新共用 last_scan）。
            serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN, now.toString())

            // 6. 串行提交单线程 executor。
            triageExecutor.execute { runTriageSafely() }
        } catch (e: Exception) {
            logger.warn("LLM 甄别调度心跳失败（非致命）：{}", e.message)
        }
    }

    /** executor 内实际执行（异常吞掉只 WARN，水位已先行写入）。 */
    private fun runTriageSafely() {
        try {
            val summary = runTriageOnPending()
            logger.info(
                "LLM 判定完成：judged={} accept={} reject={} skip={} cached={} downloads={}{}",
                summary.judged, summary.accepted, summary.rejected, summary.skipped,
                summary.cached, summary.downloadsStarted,
                summary.stoppedReason?.let { " stopped=$it" } ?: "",
            )
        } catch (e: Exception) {
            logger.warn("LLM 判定失败（非致命）：{}", e.message)
        }
    }

    /**
     * 捞 PENDING 候选跑判定回路（心跳与手动任务共用）。
     *
     * PENDING 定义：triage_decision 表中 verdict="PENDING" 的行（功能①规则
     * 引擎对 AMBIGUOUS 候选落的状态）。经 [TriageDecisionRepository.findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc]
     * 按属主分页取（避免全表加载），每轮上限 [MAX_PER_ROUND] 条（抄
     * ProcessingAutomation.MAX_SUBMITS_PER_SCAN 的限流形状；剩余下轮再判）。
     * 行上已存列表级信号，直接映射成 [GalleryInfo] 喂给 [LlmTriageService]
     * （缺 posted/uploader/language 时 prompt 容忍空值）。
     *
     * @return [LlmTriageService.TriageRunSummary] 本轮统计。
     */
    fun runTriageOnPending(): LlmTriageService.TriageRunSummary {
        val username = usernameProvider.currentUsername()
        val pending = triageRepository.findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(
            username,
            VERDICT_PENDING,
            PageRequest.of(0, MAX_PER_ROUND),
        ).content
        if (pending.isEmpty()) {
            logger.debug("LLM 判定：无 PENDING 候选")
            return LlmTriageService.TriageRunSummary(
                judged = 0, accepted = 0, rejected = 0, skipped = 0, cached = 0, downloadsStarted = 0,
            )
        }
        val candidates = pending.map { it.toGalleryInfo() }
        return triageService.triageCandidates(candidates)
    }

    /**
     * 手动触发：经 [JobService] 提交 LLM_TRIAGE 任务（每 type 单活，
     * 重复提交抛 IllegalStateException → 控制器映射 409）。
     *
     * @return 提交回执（jobId + 初始状态）。
     */
    fun runNow(): JobSubmitResponse {
        val job = jobService.submit(
            JobType.LLM_TRIAGE,
            prep = { /* 无前置：手动触发不要求开关开启（用户显式意图） */ },
            worker = { handle ->
                handle.stage("triage")
                try {
                    if (availability.isBlocked()) {
                        logger.info("手动 LLM 判定跳过：EH 熔断 DOWN")
                        handle.stage("skipped:EH_UNAVAILABLE")
                    } else {
                        val summary = runTriageOnPending()
                        handle.progress(
                            "triage",
                            summary.judged.toLong(),
                            summary.judged.toLong(),
                        )
                        logger.info(
                            "手动 LLM 判定完成：judged={} accept={} reject={} skip={} cached={} downloads={}",
                            summary.judged, summary.accepted, summary.rejected,
                            summary.skipped, summary.cached, summary.downloadsStarted,
                        )
                    }
                } catch (e: Exception) {
                    logger.warn("手动 LLM 判定失败：{}", e.message)
                    handle.stage("failed")
                }
            },
        )
        return JobSubmitResponse(job.jobId, job.state)
    }

    /** triage_decision.verdict 的 PENDING 字面量（实体字段冻结为字符串）。 */
    companion object {
        private const val VERDICT_PENDING = "PENDING"

        /** 每轮 PENDING 判定上限（抄 ProcessingAutomation.MAX_SUBMITS_PER_SCAN 限流形状）。 */
        private const val MAX_PER_ROUND = 20

        /**
         * triage_decision 行 → core [GalleryInfo]（列表级信号映射）。
         *
         * 行上存的 simpleTags 是逗号连接串，还原成数组；tgList 不存（列表
         * 级判定 simpleTags 已足够，计划 §3.2）。posted/uploader/language
         * 行上不存，留空——prompt 对缺失字段容忍。
         */
        private fun TriageDecisionEntity.toGalleryInfo(): GalleryInfo {
            val info = GalleryInfo()
            info.gid = this.gid
            info.token = this.token
            info.title = this.title
            info.titleJpn = this.titleJpn
            info.category = this.category
            info.rating = this.rating
            info.pages = this.pages
            info.simpleTags = this.simpleTags
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toTypedArray()
            return info
        }
    }
}
