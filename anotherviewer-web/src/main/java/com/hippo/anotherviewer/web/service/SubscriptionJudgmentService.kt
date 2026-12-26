package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.DownloadAddRequest
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.SubscriptionSeenRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 订阅判定层（2026-12-13）。
 *
 * ## 为什么要解耦
 *
 * 2026-12-13 的实测：当天列表层判出 ACCEPT 6,790 本，而本机 10 秒/张的下载上限
 * 只能完成约 200-280 本/天——条件命中率与物理带宽差了两个数量级，队列越积越深。
 * 根因不是规则太松，而是「条件命中 = 立刻入队」这个耦合：规则只能表达硬条件，
 * 表达不了「同样命中，先下哪本更值」。
 *
 * 判定层把链路拆成两段：
 * 1. **采集**：refresh/backfill 只负责发现并把完整元数据写进 `subscription_meta`
 *    （详情补全已把标签/页数/收藏数/评分/体积等补齐）；
 * 2. **判定**：本服务周期性地对未评分的缓存行重新求值（规则 + 拉黑快照），
 *    再按元数据综合评分排序，只把前 `daily_quota` 本放进下载队列。
 *
 * 结果写 `triage_decision`：`score` 非空标记「判定层评过」，`actedOn` 标记
 * 「已入队」。刷新链路在判定模式开启时不再自动下载（见
 * [SubscriptionRefreshService] / [SubscriptionBackfillService] 的判定模式分支），
 * 由本服务统一发令。
 *
 * ## 评分（0..1）
 *
 * - 页数 35%：页数归一（250 页封顶）——内容量是最直接的价值信号；
 * - 收藏数 25%：`log(1+fav)/log(5001)`—— EH 的 favorite 是最强质量信号；
 * - 评分 20%：`rating/5`；
 * - 新鲜度 20%：7 天内 1.0、30 天内 0.7、90 天内 0.4、更早 0.1；
 * - 只有列表级元数据（未补详情）时整体 ×0.85，给详情级让路。
 *
 * 权重刻意保持简单、可解释；后续要做「点击到下载」的反馈闭环时，这里就是
 * 唯一改动点。
 */
@Service
class SubscriptionJudgmentService(
    private val metaRepository: SubscriptionMetaRepository,
    private val triageRepository: TriageDecisionRepository,
    private val seenRepository: SubscriptionSeenRepository,
    private val ruleRepository: SubscriptionRuleRepository,
    private val downloadInfoRepository: DownloadInfoRepository,
    private val downloadService: DownloadService,
    private val ruleEngine: SubscriptionRuleEngine,
    private val blockFilterService: BlockFilterService,
    private val availability: EhAvailabilityService,
    private val serverConfig: ServerConfigService,
    private val currentUsernameProvider: CurrentUsernameProvider,
    private val syncClock: SyncClock,
    private val paramsMapper: ObjectMapper,
) {
    private val logger = LoggerFactory.getLogger(SubscriptionJudgmentService::class.java)
    private val running = AtomicBoolean(false)

    /**
     * 判定心跳：默认 10 分钟一轮。
     *
     * 一轮只有 DB 读写（没有上游请求），批量 100 条通常亚秒级；固定 delay 调度
     * 与详情补全/追补共享调度线程也不会互相拖住。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.subscription.judgment.scan-interval-ms:600000}")
    fun judgmentTick() {
        if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false)) {
            // 判定关闭 ≠ 无事可做（2026-12-26 P1）：判定开启期间 refresh 只采集
            // 并 markSeen 不判定不下载，关闭后「已评分未入队」的行会两头堵死。
            // 关闭期心跳顺带释放这批积压，避免静默滞留（见 releaseJudgmentBacklog）。
            runCatching { releaseJudgmentBacklog() }
                .onFailure { logger.warn("判定时期积压释放失败：{}", it.message) }
            return
        }
        if (!running.compareAndSet(false, true)) return
        try {
            val result = judgeRound()
            if (result["judged"] != 0 || result["enqueued"] != 0) {
                logger.info(
                    "判定层：本轮评分 {} 条，新入队 {} 条（当日配额 {}，已用 {}）",
                    result["judged"], result["enqueued"],
                    result["dailyQuota"], result["dailyUsed"],
                )
            }
        } catch (e: Exception) {
            logger.error("判定层本轮失败：{}", e.message, e)
        } finally {
            running.set(false)
        }
    }

    /**
     * 执行一轮：评分未评分的缓存行 → 按分数入队。
     *
     * @return 本轮统计（同时用于 `/judgment/stats` 的最近一次结果）
     */
    fun judgeRound(): Map<String, Any> {
        if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false)) {
            return mapOf("skipped" to "disabled", "judged" to 0, "enqueued" to 0)
        }
        if (availability.isBlocked()) {
            return mapOf("skipped" to "upstream-blocked", "judged" to 0, "enqueued" to 0)
        }
        val blocked = runCatching { blockFilterService.snapshot() }
            .getOrDefault(BlockedFilters.NONE)
        val judged = judgePending(blocked)
        val enqueued = enqueueAccepts()
        return mapOf(
            "judged" to judged,
            "enqueued" to enqueued,
            "dailyQuota" to dailyQuota(),
            "dailyUsed" to dailyUsed(),
        )
    }

    /** 对一批未评分缓存行求值并落 triage_decision。 */
    private fun judgePending(blocked: BlockedFilters): Int {
        val batch = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_BATCH_SIZE, 100)
            .toInt()
            .coerceIn(1, 500)
        val page = metaRepository.findPendingJudgment(PageRequest.of(0, batch))
        var judged = 0
        for (meta in page.content) {
            try {
                judgeOne(meta, blocked)
                judged++
            } catch (e: Exception) {
                // 单条失败不阻断整轮；失败行没有 score，下一轮自动重试。
                logger.warn("判定层单条失败：gid={}（{}）", meta.gid, e.message)
            }
        }
        return judged
    }

    private fun judgeOne(meta: SubscriptionMetaEntity, blocked: BlockedFilters) {
        val rule = meta.subscriptionId?.let { ruleRepository.findById(it).orElse(null) } ?: return
        if (!rule.enabled || rule.deleted) return
        val info = meta.toGalleryInfo()
        val verdict = ruleEngine.evaluate(info, parseParams(rule), blocked)
        val score = scoreOf(meta)
        val now = System.currentTimeMillis()

        val existing = triageRepository.findByGid(meta.gid)
        if (existing != null && existing.actedOn != null && !existing.deleted) {
            // 已经入过队且未软删的行不回改判定——保留「当时接受了什么」的可追溯性；
            // 但要补 score 让它退出待评分队列，否则每轮都会被重新捞出来空转。
            // 软删行视同不存在（2026-12-26 P2#1，与 findPendingJudgment 的
            // deleted=false 过滤同口径）：落到下面的覆写分支重评并复活，
            // 否则软删的已评分行每轮都被重新捞出、又永远不复活，空转。
            existing.score = score
            existing.lastModified = syncClock.next()
            triageRepository.save(existing)
            return
        }
        val row = existing ?: TriageDecisionEntity().apply {
            gid = meta.gid
            createdAt = now
            username = currentUsernameProvider.currentUsername()
        }
        row.token = meta.token
        row.title = meta.title
        row.titleJpn = meta.titleJpn
        row.thumb = meta.thumb
        row.simpleTags = meta.simpleTags
        row.category = meta.category
        row.rating = meta.rating
        row.pages = meta.pages
        row.subscriptionId = meta.subscriptionId
        row.source = SOURCE_JUDGMENT
        row.verdict = verdict.verdict.name
        row.confidence = if (verdict.verdict == SubscriptionRuleEngine.RuleVerdict.ACCEPT) 1f else 0f
        row.score = score
        row.rationale = verdict.reason.take(500)
        row.model = null
        row.costTokens = 0
        row.lastModified = syncClock.next()
        // 软删行复活（2026-12-26 P2#1）：findPendingJudgment 已按 deleted=false
        // 过滤，软删的已评分行不再挡重评；这里不复活的话该行下一轮仍被捞出，
        // 永远空转。新行本来就 false，幂等写。
        row.deleted = false
        triageRepository.save(row)
    }

    /**
     * 把已接受、未入队的高分候选放进下载队列，直到当日配额用尽。
     *
     * 队列消费端仍是既有 [DownloadService]（10 秒/张、串行画廊），这里只控制
     * 「每天放进去多少本」；按 score 降序保证有限配额先给最值的那批。
     */
    private fun enqueueAccepts(): Int {
        val remaining = (dailyQuota() - dailyUsed()).coerceAtLeast(0)
        if (remaining <= 0) return 0
        val page = triageRepository.findQueuedAccepts(PageRequest.of(0, 50))
        var started = 0
        for (row in page.content) {
            if (started >= remaining) break
            val rule = row.subscriptionId?.let { ruleRepository.findById(it).orElse(null) } ?: continue
            if (!rule.enabled || rule.deleted) continue
            val token = row.token?.takeIf { it.isNotBlank() } ?: continue
            val request = DownloadAddRequest(
                gid = row.gid,
                token = token,
                title = row.title,
                thumb = row.thumb,
                label = rule.label,
                titleJpn = row.titleJpn,
                category = row.category,
                posted = null,
                uploader = null,
                rating = row.rating,
                auto = true,
            )
            val added = runCatching { downloadService.addDownload(request) }.getOrDefault(false)
            val existing = downloadInfoRepository.findByGid(row.gid)
            val rowId = existing?.id
            if (rowId == null) {
                // 没有落库成功（例如已被软删行占位），下轮再试；不消耗配额。
                continue
            }
            if (added) {
                runCatching { downloadService.startDownload(rowId) }
            }
            row.actedOn = rowId
            row.lastModified = syncClock.next()
            triageRepository.save(row)
            started++
        }
        if (started > 0) incrementDailyUsed(started)
        return started
    }

    /** 元数据综合评分（0..1）。 */
    fun scoreOf(meta: SubscriptionMetaEntity): Float {
        val pages = meta.pages.coerceIn(0, 250)
        val pagesScore = pages / 250f
        val favorites = (meta.favoriteCount ?: 0).coerceAtLeast(0)
        val favoriteScore = (ln(1.0 + favorites) / ln(5001.0)).toFloat().coerceIn(0f, 1f)
        val ratingScore = (meta.rating / 5f).coerceIn(0f, 1f)
        val recency = when (val days = daysSincePosted(meta.posted)) {
            null -> 0.3f
            in 0..7 -> 1f
            in 8..30 -> 0.7f
            in 31..90 -> 0.4f
            else -> 0.1f
        }
        var score = 0.35f * pagesScore + 0.25f * favoriteScore + 0.20f * ratingScore + 0.20f * recency
        if (meta.metaLevel != SubscriptionMetaHydrationService.LEVEL_DETAIL) score *= 0.85f
        return (score * 10_000).roundToInt() / 10_000f
    }

    private fun daysSincePosted(posted: String?): Long? {
        val raw = posted?.trim()?.takeIf { it.length >= 10 }?.substring(0, 10) ?: return null
        return runCatching {
            ChronoUnit.DAYS.between(LocalDate.parse(raw), LocalDate.now(ZoneId.of("UTC")))
        }.getOrNull()
    }

    private fun parseParams(rule: SubscriptionRuleEntity): SubscriptionRuleParams =
        rule.params?.let { runCatching { paramsMapper.readValue(it, SubscriptionRuleParams::class.java) }.getOrNull() }
            ?: SubscriptionRuleParams()

    private fun SubscriptionMetaEntity.toGalleryInfo() = GalleryInfo().apply {
        gid = this@toGalleryInfo.gid
        token = this@toGalleryInfo.token
        title = this@toGalleryInfo.title
        titleJpn = this@toGalleryInfo.titleJpn
        thumb = this@toGalleryInfo.thumb
        simpleTags = this@toGalleryInfo.simpleTags
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toTypedArray()
        category = this@toGalleryInfo.category
        rating = this@toGalleryInfo.rating
        pages = this@toGalleryInfo.pages
        uploader = this@toGalleryInfo.uploader
        posted = this@toGalleryInfo.posted
        simpleLanguage = this@toGalleryInfo.simpleLanguage
    }

    private fun dailyQuota(): Int =
        serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA, 200)
            .toInt()
            .coerceIn(0, 5000)

    private fun dailyUsed(): Int {
        rolloverIfNeeded()
        return serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, 0).toInt()
    }

    private fun incrementDailyUsed(count: Int) {
        rolloverIfNeeded()
        val used = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, 0).toInt()
        serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, (used + count).toString())
    }

    /** 配额日窗口：超过 24 小时就重置计数与起点。 */
    private fun rolloverIfNeeded() {
        val start = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_START, 0)
        val now = System.currentTimeMillis()
        if (start == 0L || now - start >= DAY_MS) {
            serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_START, now.toString())
            serverConfig.set(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, "0")
        }
    }

    /** 观测快照（`/api/v1/subscription/judgment/stats`）。 */
    fun stats(): Map<String, Any> {
        val queued = triageRepository.findQueuedAccepts(PageRequest.of(0, 1)).totalElements
        return linkedMapOf(
            "enabled" to serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false),
            "metaRows" to metaRepository.count(),
            "scoredRows" to triageRepository.countByScoreIsNotNull(),
            "queuedAccepts" to queued,
            // 判定时期积压（judgment 来源、已评分、未入队）：判定开启期间它是
            // 配额排队中的正常存量；关闭后由 releaseJudgmentBacklog 经心跳消费。
            "judgmentBacklog" to metaRepository.countJudgmentBacklog(),
            "dailyQuota" to dailyQuota(),
            "dailyUsed" to dailyUsed(),
        )
    }

    /** 手动触发一轮（`POST /judgment/run`）；返回本轮统计，便于运维验证。 */
    fun triggerOnce(): Map<String, Any> {
        if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false)) {
            return mapOf("skipped" to "disabled", "judged" to 0, "enqueued" to 0)
        }
        // 与判定心跳共用同一把 running CAS（2026-12-26 P2#2）：手动触发与调度
        // tick 并发会双耗当日配额——incrementDailyUsed 按轮累加，同一批 ACCEPT
        // 行可能被两条链路各计一次。冲突时直接告知调用方，不排队。
        if (!running.compareAndSet(false, true)) {
            return mapOf("skipped" to "already_running", "judged" to 0, "enqueued" to 0)
        }
        try {
            return judgeRound()
        } finally {
            running.set(false)
        }
    }

    /**
     * 释放「判定时期积压」（2026-12-26 P1）。仅在判定层**关闭**时由心跳调用；
     * 开启时本方法不执行，判定层行为与之前完全一致。
     *
     * ## 积压是什么
     *
     * 判定层开启期间，refresh 对每条新发现条目只 markSeen + 缓存元数据（见
     * SubscriptionRefreshService / SubscriptionBackfillService 的判定分支），
     * 判定层评分后只有 ACCEPT 且配额允许的行会被入队（actedOn 落下载行 id）。
     * 配额耗尽、规则停用或整层关闭时，大量 judgment 来源的行停在「已评分、
     * actedOn=null」状态。
     *
     * ## 为什么关闭后会死
     *
     * 关闭判定层后：① 这批条目已被 markSeen，规则引擎永远不会重评它们
     * （「关闭恢复原行为」只对关闭后新发现的条目成立）；② 离线批筛
     * （findPendingEvaluation）排除有任何存活判定行的 gid，判定层重评
     * （findPendingJudgment）排除已评分行——两头都进不去，唯一消费路径是
     * 重开判定层。
     *
     * ## 释放 = 硬删判定行 + 解除 seen 标记
     *
     * 删掉 judgment 来源、actedOn IS NULL、已评分、未软删的 triage 行，并删除
     * 对应 (subscriptionId, gid) 的 seen 水位行。效果：列表窗口内的条目被
     * refresh 重新发现、按规则引擎原链路重评重下载；窗口外的条目回到
     * findPendingEvaluation 队列，离线批筛可覆盖。已入队（actedOn 非空）的行
     * 不动——下载既成事实，判定记录保留可追溯性。
     *
     * 硬删而非软删：SubscriptionMetaCacheService.recordDecision 按 gid 命中即
     * 跳过重记且不区分软删，软删残留会让离线批筛对同一条目无限重审；且这些
     * 行的 score/verdict 反正可由元数据重算，删除不损失信息。
     */
    private fun releaseJudgmentBacklog() {
        // 廉价探测先行：关闭期心跳每 10 分钟一次，无积压时只做一次 COUNT。
        if (metaRepository.countJudgmentBacklog() <= 0L) return
        val ruleIds = ruleRepository.findAll().map { it.id }
        if (ruleIds.isEmpty()) return
        val backlog = triageRepository.findBySubscriptionIdInAndDeletedFalse(ruleIds)
            .filter { it.source == SOURCE_JUDGMENT && it.actedOn == null && it.score != null }
        if (backlog.isEmpty()) return
        val gids = backlog.map { it.gid }
        for (row in backlog) {
            triageRepository.delete(row)
        }
        // 解除 seen 标记：按行所属规则分组逐条删（仓库无按 (ruleId, gid) 删除的
        // 派生方法；seen 行数按规则可控，只在确有积压时走这条路）。
        for ((ruleId, ruleGids) in backlog.groupBy({ it.subscriptionId }, { it.gid })) {
            if (ruleId == null) continue
            val targets = ruleGids.toSet()
            for (seen in seenRepository.findBySubscriptionId(ruleId)) {
                if (seen.gid in targets) seenRepository.delete(seen)
            }
        }
        logger.warn(
            "判定层已关闭：释放判定时期积压 {} 条——删除 judgment 来源未入队判定行并解除 seen 标记，" +
                "条目回流规则引擎重评（列表窗口内）或离线批筛（窗口外）：gids={}",
            backlog.size, gids.take(BACKLOG_LOG_PREVIEW),
        )
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L

        /** 判定层行的 source 标记（写入与释放扫描共用同一常量）。 */
        const val SOURCE_JUDGMENT = "judgment"

        /** 积压释放日志的 gid 预览上限（防积压过大时全量刷屏）。 */
        const val BACKLOG_LOG_PREVIEW = 20
    }
}
