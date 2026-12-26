package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hippo.anotherviewer.client.SiteConfig
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteUtils
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.client.data.ListUrlBuilder
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.AmbiguousPolicy
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleKind
import com.hippo.anotherviewer.web.entity.SubscriptionSeenEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.SubscriptionSeenRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 订阅规则的**历史追补**：从列表第 1 页一路往后翻，把时间窗内的作品补进规则引擎。
 *
 * ## 为什么需要它
 *
 * 常规刷新（[SubscriptionRefreshService]）每轮只看列表**前 2 页且恒从第 1 页开始**，
 * `subscription_seen` 只记 gid 不记页码——也就是说它只能看见「最新两页」，更早的
 * 内容永远不会进入判定。如果规则是几个月前就该生效的，中间那段就是空洞。
 *
 * 追补把这段补上：从第 1 页翻到发布时间早于截止日期（或撞到硬性页数上限）为止，
 * 每一页都走同一套 `SubscriptionRuleEngine`，因此判定口径与常规刷新完全一致。
 *
 * ## 节奏与安全
 *
 * 每页之间固定间隔 [DEFAULT_PAGE_DELAY_MS]（5 秒）。EH 的限流敏感点是**请求频率**，
 * 不是总量；5 秒/页在一个挂着慢慢跑的任务里既安全又够用（每小时约 720 页）。
 *
 * 追补**不走**常规刷新的小时预算（那边是 12 次/小时，为高频轮询设的）。但仍有
 * 自己的硬性护栏：
 * - 单次运行最多 [maxPages] 页（默认 500，约 40 分钟）；
 * - 撞到 509/429 立即停本轮并记冷却，绝不硬顶；
 * - 进度落 serverConfig（`subscription.backfill.*`），重启后从断点续跑。
 *
 * ## 与常规刷新的关系
 *
 * 共用 `subscription_seen`（判重）与 `triage_decision`（记账），所以两者不会对同一个
 * gid 重复判定；追补跑完后常规刷新照旧只看最新两页，互不干扰。
 */
@Service
class SubscriptionBackfillService(
    private val ruleRepository: SubscriptionRuleRepository,
    private val seenRepository: SubscriptionSeenRepository,
    private val triageRepository: TriageDecisionRepository,
    private val downloadInfoRepository: DownloadInfoRepository,
    private val downloadService: DownloadService,
    private val sessionManager: SiteSessionManager,
    private val serverConfig: ServerConfigService,
    private val syncClock: SyncClock,
    private val usernameProvider: CurrentUsernameProvider,
    private val ruleEngine: SubscriptionRuleEngine,
    private val blockFilterService: BlockFilterService,
    private val budget: SubscriptionBudgetService,
    /** 元数据缓存：先缓存再筛选（本地评估不额外请求 EH）。 */
    private val metaCache: SubscriptionMetaCacheService,
    /** EH 可用性/封禁状态：封禁页识别与到期自动恢复。 */
    private val availability: EhAvailabilityService,
    /** 抓取节奏总闸（真实用户速率）：列表页逐页放行。 */
    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
    /** 本地抓取审计流水（JSONL）：列表页结果供事后 review。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionBackfillService::class.java)
    private val mapper = jacksonObjectMapper()

    /** 读 params 专用 mapper：容忍未知字段（params 会随功能迭代加新键）。 */
    private val paramsMapper = jacksonObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @Value("\${anotherviewer.subscription.backfill-page-delay-ms:5000}")
    private var pageDelayMs: Long = DEFAULT_PAGE_DELAY_MS

    @Value("\${anotherviewer.subscription.backfill-max-pages:500}")
    private var maxPages: Int = DEFAULT_MAX_PAGES

    /** 一次追补运行的结果。 */
    data class BackfillResult(
        val ruleId: Long,
        val pagesScanned: Int,
        val newCandidates: Int,
        val accepted: Int,
        val rejected: Int,
        val ambiguous: Int,
        val downloadsStarted: Int,
        val stoppedReason: String,
        val nextPage: Int,
        val finished: Boolean,
    )

    /**
     * 对一条规则做历史追补。
     *
     * @param ruleId 目标规则
     * @param postedAfter 早于该日期（`yyyy-MM-dd`）的作品停止翻页；null = 只受页数上限约束
     * @param startPage 起始页（0 基）；null = 从持久化断点续跑
     * @param cacheOnly 只缓存元数据、不做判定。配合 `/meta-cache/evaluate` 就能
     *   先把订阅流抓完（慢、受 EH 频率限制），再离线反复试不同规则（零请求）。
     * @param pageLimit 本轮最多翻多少页（null = 用全局 backfill-max-pages）；调度器
     *   用它把长追补切成每轮 20 页，剩余部分由持久化断点下一轮续跑。
     */
    fun backfill(
        ruleId: Long,
        postedAfter: String? = null,
        startPage: Int? = null,
        cacheOnly: Boolean = false,
        pageLimit: Int? = null,
    ): BackfillResult {
        val rule = ruleRepository.findById(ruleId).orElse(null)
            ?: return emptyResult(ruleId, "RULE_NOT_FOUND")
        if (availability.isBlocked()) return emptyResult(ruleId, "EH_UNAVAILABLE")

        runCatching { sessionManager.requireValidSession() }.onFailure {
            return emptyResult(ruleId, "SESSION_INVALID")
        }

        val params = parseParams(rule)
        val policy = AmbiguousPolicy.normalize(params.ambiguousPolicy)
        val blocked = blockFilterService.snapshot()
        val cutoff = postedAfter?.takeIf { it.isNotBlank() }?.let { parseDate(it) }

        val seenGids = seenRepository.findBySubscriptionId(rule.id).map { it.gid }.toMutableSet()

        // 断点：未显式给起始页时读持久化水位。旧格式存页码数字，新格式存
        // EH 给出的 next 链接（搜索结果分页不能用 page+1 猜测）。
        val savedCursor = if (serverConfig.getLong(keyRule(rule.id), -1L) == rule.id) {
            serverConfig.get(keyPage(rule.id), "")
        } else {
            ""
        }
        var nextUrl: String? = when {
            startPage != null -> buildRuleUrl(rule, params, startPage)
            savedCursor.startsWith("http") -> savedCursor
            else -> buildRuleUrl(rule, params, savedCursor.toIntOrNull() ?: 0)
        }
        var page = savedCursor.toIntOrNull() ?: 0

        var pagesScanned = 0
        var newCandidates = 0
        var accepted = 0
        var rejected = 0
        var ambiguous = 0
        var downloadsStarted = 0
        var stoppedReason = "MAX_PAGES"
        var finished = false
        // 空页/重试计数：EH 偶发列出空列表（删档区间、列表页瞬间故障）时不能当列表尽头，
        // 否则会把整条规则误标完成（2026-12-13 rule=3 在 next=4372450 命中过一次空页）。
        var emptyPages = 0
        var emptyRetried = false

        while (nextUrl != null && pagesScanned < (pageLimit ?: maxPages)) {
            val url = nextUrl
            if (governor?.acquirePage("backfill_list", url = url) == false) {
                stoppedReason = "INTERRUPTED"
                break
            }
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))
            }.getOrElse { t ->
                stoppedReason = when {
                    // 撞限流：记冷却让常规刷新也停一停，本轮回滚到当前页以便续跑。
                    isRateLimited(t) -> {
                        budget.noteRateLimited()
                        "RATE_LIMITED"
                    }
                    availability.onUpstreamError(t.message) -> "BANNED"
                    else -> "FETCH_FAILED"
                }
                logger.warn("追补 rule={} 第 {} 页拉取失败：{}", rule.id, page, t.message)
                break
            }
            pagesScanned++
            audit?.log(
                "list_page",
                "ruleId" to rule.id,
                "url" to url,
                "items" to (result.galleryInfoList?.size ?: 0),
                "gids" to (result.galleryInfoList ?: emptyList()).map { it.gid },
                "backfill" to true,
            )

            val items = result.galleryInfoList ?: emptyList()
            items.forEach { info ->
                audit?.logItem(
                    "backfill", rule.id, info,
                    com.hippo.anotherviewer.client.SiteUrl.getGalleryDetailUrl(info.gid, info.token),
                )
            }
            if (items.isEmpty()) {
                emptyPages++
                val recover = result.nextHref?.takeIf { it.isNotBlank() }?.let { resolveUrl(it) }
                logger.warn(
                    "追补 rule={} 第 {} 页空列表（连续第 {} 页），url={}",
                    rule.id, page, emptyPages, url,
                )
                when {
                    // 页面自带「下一页」：直接续走，不中断（最多连续容忍 3 页）。
                    recover != null && emptyPages <= MAX_EMPTY_PAGES -> {
                        nextUrl = recover
                        page = PAGE_IN_URL.find(recover)?.groupValues?.get(1)?.toIntOrNull() ?: (page + 1)
                        persistCursor(rule.id, recover)
                        if (!sleepQuietly(pageDelayMs)) {
                            stoppedReason = "INTERRUPTED"
                            break
                        }
                    }
                    // 空页且没有下一页：同页重试一次（多半是瞬时故障），再不行就保留断点等下一轮。
                    !emptyRetried -> {
                        emptyRetried = true
                        persistCursor(rule.id, url)
                        logger.warn("追补 rule={} 空页无下一页，同页重试一次：{}", rule.id, url)
                        if (!sleepQuietly(pageDelayMs)) {
                            stoppedReason = "INTERRUPTED"
                            break
                        }
                        nextUrl = url
                    }
                    else -> {
                        // 断点保留在空页 URL 上，finished=false → 不写 done 标记，下一轮继续试。
                        persistCursor(rule.id, url)
                        stoppedReason = "EMPTY_PAGE"
                        break
                    }
                }
                continue
            }
            emptyPages = 0
            emptyRetried = false

            var reachedCutoff = false
            for (info in items) {
                // 先缓存元数据（纯本地写入，不请求 EH）：即便这条后面被规则拒掉，
                // 它也留在本地，供之后换规则重筛，不必再拉一次列表。
                runCatching { metaCache.cache(info, rule.id) }
                // 倒序列表：遇到早于截止日期的条目即可停（保底再扫完当前页，
                // 让截止日附近的边界条目都被判到）。
                if (cutoff != null && isBefore(info.posted, cutoff)) {
                    reachedCutoff = true
                    continue
                }
                // 只缓存模式：不判定、不标记 seen、不下载——这样同一批条目
                // 之后还能被任意规则重新筛（见 /meta-cache/evaluate）。
                // 判定层开启时同样只采集：判定与入队统一交给判定层。
                if (cacheOnly || judgmentLayerEnabled()) continue
                if (info.gid in seenGids) continue
                newCandidates++
                val verdict = ruleEngine.evaluate(info, params, blocked)
                // 同上：预算耗尽而没下载的候选不能记入 seen，否则永久丢弃。
                var handled = true
                when (verdict.verdict) {
                    SubscriptionRuleEngine.RuleVerdict.ACCEPT -> {
                        accepted++
                        val rowId = tryAutoDownload(rule, info)
                        if (rowId != null) downloadsStarted++ else handled = false
                        recordDecision(rule, info, verdict, "ACCEPT", 1.0f, rowId)
                    }
                    SubscriptionRuleEngine.RuleVerdict.REJECT -> {
                        rejected++
                        recordDecision(rule, info, verdict, "REJECT", 1.0f, null)
                    }
                    SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS -> {
                        ambiguous++
                        val rowId = if (policy == AmbiguousPolicy.SKIP) null else tryAutoDownload(rule, info)
                        if (rowId != null) downloadsStarted++
                        else if (policy != AmbiguousPolicy.SKIP) handled = false
                        recordDecision(rule, info, verdict, "PENDING", 0.0f, rowId)
                    }
                }
                if (handled) {
                    seenGids += info.gid
                    markSeen(rule.id, info.gid)
                }
            }

            if (reachedCutoff) {
                stoppedReason = "CUTOFF_REACHED"
                finished = true
                break
            }

            // 翻页必须跟随 EH 自己给的「下一页」链接，而不是 page+1。
            // 实测用 page+1 时第 2 页拿到空列表，追补只翻了 1 页就误判结束。
            val next = result.nextHref?.takeIf { it.isNotBlank() }?.let { resolveUrl(it) }
            if (next == null) {
                stoppedReason = "END_OF_LIST"
                finished = true
                break
            }
            nextUrl = next
            page = PAGE_IN_URL.find(next)?.groupValues?.get(1)?.toIntOrNull() ?: (page + 1)
            persistCursor(rule.id, next)

            // 慢速节奏：EH 的限流看请求频率，5 秒/页足够安全（用户指定）。
            if (!sleepQuietly(pageDelayMs)) {
                stoppedReason = "INTERRUPTED"
                break
            }
        }

        if (finished) serverConfig.set(keyPage(rule.id), "0")

        rule.lastModified = syncClock.next()
        ruleRepository.save(rule)

        logger.info(
            "追补 rule={} 结束：pages={} new={} accept={} reject={} ambiguous={} downloads={} stop={} nextPage={}",
            rule.id, pagesScanned, newCandidates, accepted, rejected, ambiguous,
            downloadsStarted, stoppedReason, page,
        )

        return BackfillResult(
            ruleId = rule.id,
            pagesScanned = pagesScanned,
            newCandidates = newCandidates,
            accepted = accepted,
            rejected = rejected,
            ambiguous = ambiguous,
            downloadsStarted = downloadsStarted,
            stoppedReason = stoppedReason,
            nextPage = page,
            finished = finished,
        )
    }

    /** 当前断点页码（0 = 未开始或已完成），由持久化的 next 链接反解。 */
    fun cursorOf(ruleId: Long): Int {
        if (serverConfig.getLong(keyRule(ruleId), -1L) != ruleId) return 0
        val v = serverConfig.get(keyPage(ruleId), "")
        return v.toIntOrNull() ?: PAGE_IN_URL.find(v)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun persistCursor(ruleId: Long, cursor: String) {
        serverConfig.set(keyRule(ruleId), ruleId.toString())
        serverConfig.set(keyPage(ruleId), cursor)
    }

    private fun resolveUrl(href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("/") -> "https://e-hentai.org$href"
        else -> "https://e-hentai.org/$href"
    }

    private fun keyRule(ruleId: Long) = "subscription.backfill.rule.$ruleId"

    private fun keyPage(ruleId: Long) = "subscription.backfill.page.$ruleId"

    /** 判定层是否接管自动下载（判定模式只采集，不下发）。 */
    private fun judgmentLayerEnabled(): Boolean =
        serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false)

    private fun emptyResult(ruleId: Long, reason: String) = BackfillResult(
        ruleId = ruleId, pagesScanned = 0, newCandidates = 0, accepted = 0,
        rejected = 0, ambiguous = 0, downloadsStarted = 0,
        stoppedReason = reason, nextPage = 0, finished = false,
    )

    /** `posted` 形如 `2019-03-17 12:58`；解析失败按「不过滤」处理。 */
    private fun isBefore(posted: String?, cutoff: LocalDate): Boolean {
        val date = posted?.trim()?.take(10) ?: return false
        return runCatching { LocalDate.parse(date, DATE_FMT).isBefore(cutoff) }.getOrDefault(false)
    }

    private fun parseDate(text: String): LocalDate? =
        runCatching { LocalDate.parse(text.trim().take(10), DATE_FMT) }.getOrNull()

    private fun tryAutoDownload(rule: SubscriptionRuleEntity, info: GalleryInfo): Long? {
        if (!budget.canAutoDownload()) {
            logger.info("追补 rule={} gid={} 日预算耗尽：只记账不下载", rule.id, info.gid)
            return null
        }
        val existing = downloadInfoRepository.findAllByGid(info.gid).firstOrNull()
        val added = downloadService.addDownload(
            com.hippo.anotherviewer.web.dto.DownloadAddRequest(
                gid = info.gid,
                token = info.token ?: "",
                title = info.title,
                thumb = info.thumb,
                label = rule.label,
                auto = true,
                // P2-6：列表页已带到的元数据直接透传落行，省掉「先落空行再等下载
                // 管线解析详情页回填」的中间态（空 titleJpn backlog 的增长主因）。
                // 口径与 addDownload 消费端（DownloadService 新行分支）一致：
                // 字符串 null/空白 = 未知（消费端把空白 titleJpn 归一成 ""）；
                // category/rating 的 0 本就是两侧共用的「未知」哨兵，原样传。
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
        runCatching { downloadService.startDownload(rowId) }.onFailure {
            logger.warn("追补自动下载启动失败 gid={}：{}", info.gid, it.message)
        }
        budget.recordAutoDownload()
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
        val now = System.currentTimeMillis()
        triageRepository.save(
            TriageDecisionEntity().apply {
                gid = info.gid
                token = info.token
                title = info.title?.take(512)
                titleJpn = info.titleJpn?.take(512)
                thumb = info.thumb?.take(512)
                simpleTags = info.simpleTags?.joinToString(",")
                category = info.category
                rating = info.rating
                pages = info.pages
                source = "backfill"
                this.verdict = verdictName
                this.confidence = confidence
                rationale = verdict.reason.take(512)
                model = null
                costTokens = 0
                createdAt = now
                this.actedOn = actedOn
                subscriptionId = rule.id
                username = usernameProvider.currentUsername()
                lastModified = syncClock.next()
            },
        )
    }

    private fun markSeen(ruleId: Long, gid: Long) {
        if (seenRepository.existsBySubscriptionIdAndGid(ruleId, gid)) return
        seenRepository.save(
            SubscriptionSeenEntity().apply {
                subscriptionId = ruleId
                this.gid = gid
                firstSeenAt = System.currentTimeMillis()
                username = usernameProvider.currentUsername()
            },
        )
    }

    private fun ruleMode(rule: SubscriptionRuleEntity): Int = when {
        rule.kind == SubscriptionRuleKind.TOPLIST.value -> ListUrlBuilder.MODE_TOP_LIST
        parseParams(rule).keyword?.isNotBlank() == true -> ListUrlBuilder.MODE_NORMAL
        else -> ListUrlBuilder.MODE_SUBSCRIPTION
    }

    private fun buildRuleUrl(
        rule: SubscriptionRuleEntity,
        params: SubscriptionRuleParams,
        page: Int,
    ): String {
        val builder = ListUrlBuilder()
        builder.mode = ruleMode(rule)
        builder.pageIndex = page
        builder.setFollow("time")
        builder.category = if (params.category != 0) {
            params.category.inv() and SiteConfig.ALL_CATEGORY
        } else {
            SiteUtils.NONE
        }
        params.keyword?.takeIf { it.isNotBlank() }?.let { builder.keyword = it.trim() }
        builder.order = params.sort
        if (params.advanceSearch > 0) builder.advanceSearch = params.advanceSearch
        if (params.minRating > 0) builder.minRating = params.minRating
        if (params.pageFrom > 0) builder.pageFrom = params.pageFrom
        if (params.pageTo > 0) builder.pageTo = params.pageTo
        return builder.build()
    }

    /**
     * 解析 params JSON，关闭未知字段失败。
     *
     * 与 [SubscriptionRefreshService.parseParams] 同一个理由：params 会随功能加新键
     * （如 `expr`），老代码读新数据不该整份丢弃成默认值。
     */
    private fun parseParams(rule: SubscriptionRuleEntity): SubscriptionRuleParams =
        rule.params?.let { p ->
            runCatching { paramsMapper.readValue<SubscriptionRuleParams>(p) }.getOrElse {
                logger.warn("追补 rule={} params 解析失败，回落空参数：{}", rule.id, it.message)
                null
            }
        } ?: SubscriptionRuleParams()

    private fun sleepQuietly(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun isRateLimited(t: Throwable): Boolean {
        val msg = t.message.orEmpty()
        return msg.contains("509") || msg.contains("429") ||
            msg.contains("rate", ignoreCase = true) || msg.contains("limit", ignoreCase = true)
    }

    companion object {
        /** 默认翻页间隔：5 秒（用户指定；EH 限流看频率不看总量）。 */
        const val DEFAULT_PAGE_DELAY_MS = 5_000L

        /** 单次运行最多翻页数（约 40 分钟 @5s/页）。 */
        const val DEFAULT_MAX_PAGES = 500

        /** 空列表页最多连续容忍数：EH 偶发返回空页但仍带「下一页」，跨过去即可。 */
        private const val MAX_EMPTY_PAGES = 3

        private val PAGE_IN_URL = Regex("[?&]page=(\\d+)")

        private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    }
}
