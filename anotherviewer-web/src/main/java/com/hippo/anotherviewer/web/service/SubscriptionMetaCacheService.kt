package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.AmbiguousPolicy
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service

/**
 * 订阅流元数据缓存与离线批筛。
 *
 * ## 为什么要把「抓取」和「筛选」拆开
 *
 * EH 的限流看的是**请求次数**，不是响应大小。所以真正省下来的不是带宽，而是
 * **重复请求**：同一批候选被不同规则、不同轮次反复拉取时，如果元数据已经缓存在
 * 本地，筛选就完全不碰网络。
 *
 * 流程因此变成两段：
 * 1. **抓取**（受 EH 频率限制）：刷新/追补按 5 秒/页把列表元数据写进
 *    [SubscriptionMetaEntity]；
 * 2. **筛选**（纯本地）：[evaluatePending] 从缓存里取未判定的行，跑规则引擎，
 *    想试几条规则、试多少遍都行，零额外请求。
 *
 * ## 与判定的关系
 *
 * 缓存只存事实，判断仍写 `triage_decision`（按 gid 缓存）。所以「缓存里有、判定里
 * 没有」就是待筛队列。
 */
@Service
class SubscriptionMetaCacheService(
    private val metaRepository: SubscriptionMetaRepository,
    private val triageRepository: TriageDecisionRepository,
    private val downloadInfoRepository: DownloadInfoRepository,
    private val downloadService: DownloadService,
    private val ruleEngine: SubscriptionRuleEngine,
    private val usernameProvider: CurrentUsernameProvider,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionMetaCacheService::class.java)

    /** 一次离线批筛的结果。 */
    data class EvaluateResult(
        val examined: Int,
        val accepted: Int,
        val rejected: Int,
        val ambiguous: Int,
        val downloadsStarted: Int,
        val remaining: Long,
    )

    /**
     * 把一个列表条目写进缓存。
     *
     * 同一 gid 只保留一行：后来的拉取**只补空字段**，不覆盖已有值——列表页的标签
     * 是预览子集，若用后来的少标签覆盖先前较全的，筛选会越跑越差。
     *
     * @return true 表示新建了行
     */
    fun cache(info: GalleryInfo, subscriptionId: Long?): Boolean {
        val now = System.currentTimeMillis()
        val existing = metaRepository.findByGid(info.gid)
        if (existing == null) {
            metaRepository.save(
                SubscriptionMetaEntity().apply {
                    gid = info.gid
                    token = info.token
                    title = info.title
                    titleJpn = info.titleJpn
                    thumb = info.thumb
                    simpleTags = info.simpleTags?.joinToString(",")
                    category = info.category
                    rating = info.rating
                    pages = info.pages
                    uploader = info.uploader
                    posted = info.posted
                    simpleLanguage = info.simpleLanguage
                    firstSeenAt = now
                    lastSeenAt = now
                    this.subscriptionId = subscriptionId
                    username = usernameProvider.currentUsername()
                },
            )
            return true
        }

        // 只补空位（列表页数据可能比之前更少）。
        var changed = false
        fun <T> fill(current: T?, incoming: T?, set: (T) -> Unit) {
            if (current == null && incoming != null) {
                set(incoming)
                changed = true
            }
        }
        fill(existing.token, info.token) { existing.token = it }
        fill(existing.title, info.title) { existing.title = it }
        fill(existing.titleJpn, info.titleJpn) { existing.titleJpn = it }
        fill(existing.thumb, info.thumb) { existing.thumb = it }
        fill(existing.uploader, info.uploader) { existing.uploader = it }
        fill(existing.posted, info.posted) { existing.posted = it }
        fill(existing.simpleLanguage, info.simpleLanguage) { existing.simpleLanguage = it }
        if (existing.pages <= 0 && info.pages > 0) {
            existing.pages = info.pages
            changed = true
        }
        if (existing.rating == 0f && info.rating != 0f) {
            existing.rating = info.rating
            changed = true
        }
        if (existing.category == 0 && info.category != 0) {
            existing.category = info.category
            changed = true
        }
        // 标签：只在明显更全时替换（数量更多），避免用预览子集覆盖。
        val incomingTags = info.simpleTags?.joinToString(",")
        if (!incomingTags.isNullOrBlank()) {
            val currentCount = existing.simpleTags?.split(",")?.count { it.isNotBlank() } ?: 0
            val incomingCount = info.simpleTags?.count() ?: 0
            if (incomingCount > currentCount) {
                existing.simpleTags = incomingTags
                changed = true
            }
        }
        existing.lastSeenAt = now
        metaRepository.save(existing)
        return false
    }

    /** 缓存概况（页面展示 / 判断够不够用）。 */
    fun stats(): Map<String, Long> = mapOf(
        "rows" to metaRepository.countAllRows(),
        "withTags" to metaRepository.countWithTags(),
    )

    /**
     * 离线批筛：从缓存里取尚未判定的条目，跑指定的规则。
     *
     * 完全不请求 EH——这正是把元数据缓存下来的目的。可反复调用（已判定的会被
     * `triage_decision` 的 gid 缓存跳过），也可换不同规则反复试。
     *
     * @param batchSize 单次最多处理多少条（避免一次跑太久占住请求线程）
     */
    fun evaluatePending(
        rule: SubscriptionRuleEntity,
        params: SubscriptionRuleParams,
        batchSize: Int = 200,
        autoDownload: Boolean = true,
    ): EvaluateResult {
        val policy = AmbiguousPolicy.normalize(params.ambiguousPolicy)
        var afterGid = 0L
        var examined = 0
        var accepted = 0
        var rejected = 0
        var ambiguous = 0
        var downloadsStarted = 0

        while (examined < batchSize) {
            val pageable = PageRequest.of(0, minOf(batchSize - examined, 100))
            val page = metaRepository.findPendingEvaluation(afterGid, pageable)
            if (page.isEmpty) break

            for (meta in page.content) {
                examined++
                afterGid = meta.gid
                val info = meta.toGalleryInfo()
                // P0（2026-12-12）：单条失败隔离。tryAutoDownload 原本只对
                // startDownload 做了 runCatching，addDownload / recordDecision
                // 抛错会冒泡出循环，把整批离线批筛打成 500。这里逐条兜底：失败
                // 记日志（ruleId / gid / 异常消息）后继续下一条，成功路径语义不变。
                // 失败条目没有写 triage_decision → 仍是 pending，下一批会重试。
                try {
                    val verdict = ruleEngine.evaluate(info, params)
                    when (verdict.verdict) {
                        SubscriptionRuleEngine.RuleVerdict.ACCEPT -> {
                            accepted++
                            if (autoDownload) {
                                val rowId = tryAutoDownload(rule, info)
                                if (rowId != null) downloadsStarted++
                                recordDecision(rule, info, verdict, "ACCEPT", 1.0f, rowId)
                            } else {
                                recordDecision(rule, info, verdict, "ACCEPT", 1.0f, null)
                            }
                        }
                        SubscriptionRuleEngine.RuleVerdict.REJECT -> {
                            rejected++
                            recordDecision(rule, info, verdict, "REJECT", 1.0f, null)
                        }
                        SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS -> {
                            ambiguous++
                            val rowId = if (policy == AmbiguousPolicy.SKIP || !autoDownload) {
                                null
                            } else {
                                tryAutoDownload(rule, info)
                            }
                            if (rowId != null) downloadsStarted++
                            recordDecision(rule, info, verdict, "PENDING", 0.0f, rowId)
                        }
                    }
                } catch (e: Exception) {
                    logger.warn(
                        "离线批筛单条失败，跳过 rule={} gid={} err={}",
                        rule.id, info.gid, e.message, e,
                    )
                }
            }
            if (page.numberOfElements < pageable.pageSize) break
        }

        val remaining = metaRepository.findPendingEvaluation(0L, PageRequest.of(0, 1)).totalElements
        logger.info(
            "离线批筛 rule={} 检查 {}：accept={} reject={} ambiguous={} downloads={} 剩余={}",
            rule.id, examined, accepted, rejected, ambiguous, downloadsStarted, remaining,
        )
        return EvaluateResult(examined, accepted, rejected, ambiguous, downloadsStarted, remaining)
    }

    /** 缓存行 → 引擎输入（字段语义与列表解析一致）。 */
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

    private fun tryAutoDownload(rule: SubscriptionRuleEntity, info: GalleryInfo): Long? {
        val existing = downloadInfoRepository.findAllByGid(info.gid).firstOrNull()
        val added = downloadService.addDownload(
            com.hippo.anotherviewer.web.dto.DownloadAddRequest(
                gid = info.gid,
                token = info.token ?: "",
                title = info.title,
                thumb = info.thumb,
                label = rule.label,
                auto = true,
                // P2-6 同族（口径模板：SubscriptionBackfillService.tryAutoDownload）：缓存行
                // 里已有的列表页元数据建行时直接透传落行，省掉「先落空行再等下载管线
                // 解析详情页回填」的中间态。口径与 addDownload 消费端一致：字符串
                // null/空白 = 未知；category/rating 的 0 本就是两侧共用的「未知」哨兵，原样传。
                titleJpn = info.titleJpn?.takeIf { it.isNotBlank() }?.take(512),
                category = info.category,
                posted = info.posted?.takeIf { it.isNotBlank() }?.take(64),
                uploader = info.uploader?.takeIf { it.isNotBlank() }?.take(256),
                rating = info.rating,
            ),
        )
        val rowId: Long = (
            if (added) downloadInfoRepository.findByGid(info.gid)?.id else existing?.id
            ) ?: return null
        if (added || existing?.state == 0) {
            runCatching { downloadService.startDownload(rowId) }
        }
        return rowId
    }

    private fun recordDecision(
        rule: SubscriptionRuleEntity,
        info: GalleryInfo,
        verdict: SubscriptionRuleEngine.Verdict,
        verdictName: String,
        confidence: Float,
        actedOn: Long?,
    ) {
        if (triageRepository.findByGid(info.gid) != null) return
        triageRepository.save(
            com.hippo.anotherviewer.web.entity.TriageDecisionEntity().apply {
                gid = info.gid
                token = info.token
                title = info.title?.take(512)
                titleJpn = info.titleJpn?.take(512)
                thumb = info.thumb?.take(512)
                simpleTags = info.simpleTags?.joinToString(",")
                category = info.category
                rating = info.rating
                pages = info.pages
                source = "cache"
                this.verdict = verdictName
                this.confidence = confidence
                rationale = verdict.reason.take(512)
                createdAt = System.currentTimeMillis()
                this.actedOn = actedOn
                subscriptionId = rule.id
                username = usernameProvider.currentUsername()
            },
        )
    }
}
