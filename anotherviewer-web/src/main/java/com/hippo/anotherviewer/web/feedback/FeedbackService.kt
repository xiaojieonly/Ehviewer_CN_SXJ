package com.hippo.anotherviewer.web.feedback

import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SyncClock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 行为反馈闭环 L1（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2 L1 / §7.5）。
 *
 * **写侧**（[recordUserAction] / [recordOutcome]）：把用户对某个 gid 的真实行为
 * （下载完成、收藏、阅读、书签）落成 [RuleStatEntity] 观测行，规则归属取自该 gid
 * 的 `triage_decision.subscription_id`——候选被采纳过就归因到产出它的规则，
 * 没有判定行（手工下载/浏览）则 ruleId=null 仍然留痕。同一
 * (ruleId, gid, actionType) 重复发生只自增 [RuleStatEntity.count]，不新增行。
 *
 * **读侧**（[stats]）：按规则把 ACCEPT 判定行折成 {样本数, 落地数, 显著未落地数}
 * 与转化率。判定行是分母的唯一来源（规则产出多少候选），观测行只负责「这个候选
 * 是否真的被用户碰过」；`actedOn` 非空（自动下载落地）同样算落地。
 *
 * **L1 自调**（[suggestDowngrade] + [periodicScan]）：转化率 < [MIN_CONVERSION_RATE]
 * 且样本 ≥ [MIN_SAMPLES] 的规则降级为「只建议」，写 KV
 * `subscription.rule.{id}.downgraded=true`——**只改 KV、不删规则**（§7.5：规则被
 * 降级不等于失效，收件箱入口始终保留全部候选）。
 *
 * 线程上下文（对齐 ProcessingAutomation）：消费者跑在下载 worker / 调度 / 同步
 * 线程，这些线程**没有 SecurityContext**——username 一律走
 * [CurrentUsernameProvider]（无上下文回落 "default"）；监听入口若抛错还不得毒化
 * 下载完成路径，故各入口整体吞异常（INFO/WARN）。
 */
@Service
class FeedbackService(
    private val ruleStatRepository: RuleStatRepository,
    private val triageRepository: TriageDecisionRepository,
    private val ruleRepository: SubscriptionRuleRepository,
    private val usernameProvider: CurrentUsernameProvider,
    private val serverConfig: ServerConfigService,
    private val syncClock: SyncClock,
) {
    private val logger = LoggerFactory.getLogger(FeedbackService::class.java)

    /**
     * 记录一次用户行为。
     *
     * @param gid 画廊 id。
     * @param actionType [ACTION_DOWNLOADED] / [ACTION_FAVORITED] / [ACTION_READ] /
     *                   [ACTION_BOOKMARKED] / [ACTION_IGNORED]（大小写不敏感）。
     */
    @Transactional
    fun recordUserAction(gid: Long, actionType: String) {
        val type = actionType.uppercase()
        val ruleId = resolveRuleId(gid)
        upsert(ruleId, gid, type, 1)
    }

    /**
     * 记录一次「候选结局」：用户是否真的对候选动了手。
     *
     * userActed=true → 记一条 [ACTION_READ] 作为「已触碰」标记（首次阅读的真实
     * 进度另有 history 监听补记，重复计数无妨）；false → 记 [ACTION_IGNORED]。
     * 两者都只影响该候选是否算「落地」，不改判定行本身。
     */
    @Transactional
    fun recordOutcome(gid: Long, userActed: Boolean) {
        rememberOutcome(gid, if (userActed) ACTION_READ else ACTION_IGNORED)
    }

    /**
     * 无 gid 解析的批量计数（同步计数只能拿到条数时用）：落到
     * [BULK_GID] 哨兵行、ruleId=null——纯总量观测，不做规则归因。
     */
    @Transactional
    fun recordBulk(actionType: String, delta: Int) {
        if (delta <= 0) return
        upsert(null, BULK_GID, actionType.uppercase(), delta)
    }

    /**
     * 规则转化统计。
     *
     * @param ruleId 单规则；null = 全部存活规则（id 序）。
     */
    fun stats(ruleId: Long? = null): List<RuleFeedbackStats> {
        val single = ruleId?.let { ruleRepository.findById(it).orElse(null) }
        val rules = if (ruleId == null) {
            ruleRepository.findByDeletedFalseOrderByIdAsc()
        } else {
            listOfNotNull(single?.takeIf { !it.deleted })
        }
        if (rules.isEmpty()) return emptyList()
        val ignoreBefore = System.currentTimeMillis() - ignoreDays() * DAY_MS
        // 一次取全规则的 ACCEPT 判定行 + 全规则的观测行，逐规则在内存折叠（避免 N+1）。
        val decisions = triageRepository
            .findBySubscriptionIdInAndDeletedFalse(rules.map { it.id })
            .filter { it.verdict == VERDICT_ACCEPT }
        val actedGids = ruleStatRepository
            .findByRuleIdIn(rules.map { it.id })
            .filter { !it.deleted && it.actionType in ACTED_ACTION_TYPES }
            .map { it.ruleId to it.gid }
            .toHashSet()
        return rules.map { rule ->
            val accepts = decisions.filter { it.subscriptionId == rule.id }
            val acted = accepts.count { it.actedOn != null || (rule.id to it.gid) in actedGids }
            val ignored = accepts.count {
                it.actedOn == null && (rule.id to it.gid) !in actedGids && it.createdAt < ignoreBefore
            }
            RuleFeedbackStats(
                ruleId = rule.id,
                ruleName = rule.name,
                acceptCount = accepts.size,
                actedOnCount = acted,
                ignoredCount = ignored,
                conversionRate = safeDivide(acted, accepts.size),
            )
        }
    }

    /**
     * L1 降级判据（§4.2 L1）：样本足够（ACCEPT ≥ [MIN_SAMPLES]）且转化率低于
     * [MIN_CONVERSION_RATE] → 建议降级为只建议。
     *
     * 规则不存在或已删除 → false（无从谈起，不算命中）。
     */
    fun suggestDowngrade(ruleId: Long): Boolean {
        val stat = stats(ruleId).firstOrNull() ?: return false
        return stat.acceptCount >= MIN_SAMPLES && stat.conversionRate < MIN_CONVERSION_RATE
    }

    /** 该规则是否已被降级（KV 标记；未标过即未降级）。 */
    fun isDowngraded(ruleId: Long): Boolean =
        serverConfig.getBoolean(downgradeKey(ruleId), false)

    /**
     * L1 心跳：门槛 `feedback.enabled`，间隔 `feedback.interval_minutes`（下限
     * [MIN_INTERVAL_MINUTES]），距 `feedback.last_scan` 不足间隔则空转。**执行前
     * 先写 last_scan=now**——即使本轮抛错，下轮也要等满间隔（ProcessingAutomation
     * 同款防抖）。命中判据的规则写降级 KV 标记；已是标记的规则幂等跳过。
     *
     * 只降级、从不升级也不删行：升级语义留给人（§7.5 可追溯）。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.feedback.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            if (!serverConfig.getBoolean(KEY_FEEDBACK_ENABLED, false)) return
            val now = System.currentTimeMillis()
            val intervalMinutes = serverConfig
                .getLong(KEY_FEEDBACK_INTERVAL, DEFAULT_INTERVAL_MINUTES)
                .coerceAtLeast(MIN_INTERVAL_MINUTES)
            val lastScan = serverConfig.getLong(KEY_FEEDBACK_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return
            serverConfig.set(KEY_FEEDBACK_LAST_SCAN, now.toString())
            scanAndDowngrade()
        } catch (e: Exception) {
            logger.warn("Feedback periodic scan failed (non-fatal): {}", e.message)
        }
    }

    /** 一轮降级扫描：逐存活规则判据，命中且未标记 → 写 KV（不删规则）。 */
    private fun scanAndDowngrade() {
        for (rule in ruleRepository.findByDeletedFalseOrderByIdAsc()) {
            if (isDowngraded(rule.id)) continue
            if (!suggestDowngrade(rule.id)) continue
            serverConfig.set(downgradeKey(rule.id), "true")
            logger.info(
                "Feedback: rule {} downgraded to suggest-only (low conversion)", rule.id,
            )
        }
    }

    // ── 内部 ──

    /** gid → 规则归属（判定行的 subscription_id）；无判定行/无归属 → null。 */
    private fun resolveRuleId(gid: Long): Long? =
        triageRepository.findByGid(gid)?.takeIf { !it.deleted }?.subscriptionId

    /** 结局标记：解析归属后按各自 actionType 落行。 */
    private fun rememberOutcome(gid: Long, actionType: String) {
        upsert(resolveRuleId(gid), gid, actionType, 1)
    }

    /**
     * 观测行 upsert：命中现有 tuple → count += delta、bump lastSeenAt 与
     * lastModified（firstSeenAt 保持首次值）；否则插一行。墓碑行复活。
     */
    private fun upsert(ruleId: Long?, gid: Long, actionType: String, delta: Int) {
        val existing = if (ruleId == null) {
            ruleStatRepository.findByRuleIdIsNullAndGidAndActionType(gid, actionType)
        } else {
            ruleStatRepository.findByRuleIdAndGidAndActionType(ruleId, gid, actionType)
        }
        val now = System.currentTimeMillis()
        val entity = existing ?: RuleStatEntity().apply {
            this.ruleId = ruleId
            this.gid = gid
            this.actionType = actionType
            this.count = 0
            this.firstSeenAt = now
            this.username = usernameProvider.currentUsername()
        }
        entity.count += delta
        entity.lastSeenAt = now
        entity.lastModified = syncClock.next()
        entity.deleted = false
        ruleStatRepository.save(entity)
    }

    /** 忽略窗口天数（KV `feedback.ignore_days`，越界夹到 ≥1）。 */
    private fun ignoreDays(): Long =
        serverConfig.getLong(KEY_FEEDBACK_IGNORE_DAYS, DEFAULT_IGNORE_DAYS).coerceAtLeast(1)

    /** 安全除：分母 0 → 0（空规则恒 0% 而不是 NaN）。 */
    private fun safeDivide(numerator: Int, denominator: Int): Float =
        if (denominator <= 0) 0f else numerator.toFloat() / denominator

    companion object {
        const val ACTION_DOWNLOADED = "DOWNLOADED"
        const val ACTION_FAVORITED = "FAVORITED"
        const val ACTION_READ = "READ"
        const val ACTION_BOOKMARKED = "BOOKMARKED"
        const val ACTION_IGNORED = "IGNORED"

        /** 计入「已落地」的行为类型（忽略标记本身不算落地）。 */
        val ACTED_ACTION_TYPES = setOf(ACTION_DOWNLOADED, ACTION_FAVORITED, ACTION_READ, ACTION_BOOKMARKED)

        /** 批量计数哨兵 gid（无具体画廊的同步计数行）。 */
        const val BULK_GID = -1L

        const val VERDICT_ACCEPT = "ACCEPT"

        /** 降级判据：转化率下限与最少样本数（§4.2 L1）。 */
        const val MIN_CONVERSION_RATE = 0.2f
        const val MIN_SAMPLES = 20

        const val KEY_FEEDBACK_ENABLED = "feedback.enabled"
        const val KEY_FEEDBACK_LAST_SCAN = "feedback.last_scan"
        const val KEY_FEEDBACK_INTERVAL = "feedback.interval_minutes"
        const val KEY_FEEDBACK_IGNORE_DAYS = "feedback.ignore_days"

        const val DEFAULT_INTERVAL_MINUTES = 60L
        const val DEFAULT_IGNORE_DAYS = 7L

        /** L1 扫描间隔下限（分钟）——与计划 §4.2「定期任务」粒度一致。 */
        const val MIN_INTERVAL_MINUTES = 60L

        private const val DAY_MS = 86_400_000L

        /** 单规则降级标记 KV 键。 */
        fun downgradeKey(ruleId: Long): String = "subscription.rule.$ruleId.downgraded"
    }
}

/**
 * 规则转化统计（纯数据，供 [FeedbackService.stats] 与反馈 REST 使用）。
 *
 * conversionRate 已在服务侧做过安全除，消费方无需再判分母。
 */
data class RuleFeedbackStats(
    val ruleId: Long,
    val ruleName: String,
    val acceptCount: Int,
    val actedOnCount: Int,
    val ignoredCount: Int,
    val conversionRate: Float,
)
