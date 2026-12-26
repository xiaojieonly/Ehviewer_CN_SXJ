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
import com.hippo.anotherviewer.web.dto.DownloadAddRequest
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
import org.springframework.stereotype.Service

/**
 * 订阅刷新编排器（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3）。
 *
 * 一轮刷新的完整链路（单线程串行，由 [com.hippo.anotherviewer.web.subscription.SubscriptionScheduler] 提交）：
 * 1. 拉存活且启用的规则（[SubscriptionRuleRepository]）。
 * 2. 每条规则经共享 core [ListUrlBuilder] 构造上游 URL（MODE_SUBSCRIPTION /
 *    MODE_NORMAL+keyword，与 GalleryService.buildSearchUrl/buildFeedUrl 同形），
 *    经 [SiteEngine.getGalleryList] 取列表（每轮 1–2 页，预算由
 *    [SubscriptionBudgetService] 把关）。
 * 3. 对 subscription_seen 判重，只处理新 gid。
 * 4. 新 gid 过 [SubscriptionRuleEngine]：ACCEPT 且预算允许 → addDownload +
 *    startDownload（gid 幂等，startDownload 自带会话+熔断检查）；REJECT →
 *    记 REJECTED 行（不再评估）；AMBIGUOUS → 记 PENDING 行留给功能② LLM 甄别。
 * 5. 落 subscription_seen 水位行 + triage_decision 行，打戳 lastModified。
 *
 * 熔断纪律（计划 §7.2）：EH DOWN 时整轮沉默跳过（调度器已 gate），这里再
 * gate 一次防手动触发穿透；绝不触发探测。上游 509/限流 → budget.noteRateLimited()。
 * 不修改 DownloadService/SiteEngine/ListUrlBuilder 行为，只调用。
 */
@Service
class SubscriptionRefreshService(
    private val ruleRepository: SubscriptionRuleRepository,
    private val seenRepository: SubscriptionSeenRepository,
    private val triageRepository: TriageDecisionRepository,
    private val downloadInfoRepository: DownloadInfoRepository,
    private val downloadService: DownloadService,
    private val sessionManager: SiteSessionManager,
    private val availability: EhAvailabilityService,
    private val serverConfig: ServerConfigService,
    private val budget: SubscriptionBudgetService,
    private val syncClock: SyncClock,
    private val usernameProvider: CurrentUsernameProvider,
    private val ruleEngine: SubscriptionRuleEngine,
    private val blockFilterService: BlockFilterService,
    /** 元数据缓存：先缓存再筛选（本地评估不额外请求 EH）。 */
    private val metaCache: SubscriptionMetaCacheService,
    /** 抓取节奏总闸（真实用户速率）：列表页逐页放行。 */
    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
    /** 本地抓取审计流水（JSONL）：列表页结果供事后 review。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionRefreshService::class.java)

    /** params JSON 编解码（与 DownloadService 的 filter-slots 同款 jacksonObjectMapper）。 */
    private val mapper = jacksonObjectMapper()

    /**
     * 读 params 专用 mapper：**关闭未知字段失败**。
     *
     * params 是一个会演进的 JSON blob（[SubscriptionRuleParams] 随时可能加新键），
     * 老版本读新数据不该整份丢弃。写回仍用 [mapper]（字段都在 DTO 内，两者等价）。
     */
    private val paramsMapper = jacksonObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    companion object {
        /** 每轮拉取页数默认上限（计划 §7：保守 1–2 页）；实际值读 KV
         *  [ServerConfigService.KEY_SUBSCRIPTION_REFRESH_MAX_PAGES]，1–20 封顶。 */
        private const val MAX_PAGES_PER_ROUND = 2

        /** 每轮单规则候选处理上限（防单轮雪崩，剩余下轮）。 */
        private const val MAX_CANDIDATES_PER_RULE = 25
    }

    /** 一轮刷新的汇总（供调度器日志/手动触发响应）。 */
    data class RefreshSummary(
        val rulesRun: Int = 0,
        val newCandidates: Int = 0,
        val accepted: Int = 0,
        val rejected: Int = 0,
        val ambiguous: Int = 0,
        val downloadsStarted: Int = 0,
        val skippedReason: String? = null,
    )

    /**
     * 跑一轮刷新。调用方（调度器/手动触发）保证单线程串行。
     *
     * @param ruleIdFilter 仅刷新指定规则（手动触发单条）；null = 全部启用规则。
     */
    fun refresh(ruleIdFilter: Long? = null): RefreshSummary {
        // 熔断 gate：EH DOWN 沉默跳过本轮，绝不触发探测（计划 §7.2）。
        if (availability.isBlocked()) {
            logger.info("订阅刷新跳过：EH 不可达（熔断 DOWN）")
            return RefreshSummary(skippedReason = "EH_UNAVAILABLE")
        }
        // 会话健康检查：登录过期直接跳过（startDownload 内部也会查，这里提前短路）。
        runCatching { sessionManager.requireValidSession() }.onFailure {
            logger.info("订阅刷新跳过：会话不可用（{}）", it.message)
            return RefreshSummary(skippedReason = "SESSION_INVALID")
        }

        // 指定单条 = 手动触发，跳过到期判断（用户显式意图）；全量扫描则按
        // 每规则各自的到期窗口过滤（intervalOverride 覆盖全局间隔，最小 5 分钟）。
        val rules = ruleIdFilter?.let { id ->
            ruleRepository.findById(id).orElse(null)?.let { listOf(it) }
        } ?: ruleRepository.findByEnabledTrueAndDeletedFalseOrderByIdAsc()

        if (rules.isEmpty()) return RefreshSummary(skippedReason = "NO_ENABLED_RULES")
        val due = if (ruleIdFilter != null) rules else rules.filter { isDue(it) }
        if (due.isEmpty()) return RefreshSummary(skippedReason = "NOT_DUE")

        // 移动端拉黑快照：每轮取一次（同步上行落 filter 表），逐候选只做内存比对。
        val blocked = blockFilterService.snapshot()

        var summary = RefreshSummary()
        for (rule in due) {
            summary = summary + refreshRule(rule, blocked)
        }
        return summary
    }

    private operator fun RefreshSummary.plus(other: RefreshSummary) = RefreshSummary(
        rulesRun = rulesRun + other.rulesRun,
        newCandidates = newCandidates + other.newCandidates,
        accepted = accepted + other.accepted,
        rejected = rejected + other.rejected,
        ambiguous = ambiguous + other.ambiguous,
        downloadsStarted = downloadsStarted + other.downloadsStarted,
        skippedReason = other.skippedReason ?: skippedReason,
    )

    /**
     * 单规则是否到期：lastRunAt + 生效间隔 ≤ now。
     *
     * 生效间隔 = max(规则 intervalOverride, 全局 subscription.refresh_interval_minutes，
     * 均下限 5 分钟)。取 max 而非覆盖：调度心跳本身是全局节奏，单规则无法
     * 低于全局实际触发频率，所以 intervalOverride 只能**拉长**某条的间隔；
     * 全局间隔仍由 [com.hippo.anotherviewer.web.subscription.SubscriptionScheduler]
     * 的到期判断把关。无 intervalOverride 的规则恒为到期（由调度器统一节流）。
     */
    private fun isDue(rule: SubscriptionRuleEntity): Boolean {
        if (rule.lastRunAt <= 0L) return true
        val override = rule.intervalOverride?.toLong()?.coerceAtLeast(5L) ?: return true
        val global = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_REFRESH_INTERVAL, 60L)
            .coerceAtLeast(5L)
        return System.currentTimeMillis() - rule.lastRunAt >= maxOf(override, global) * 60_000L
    }

    /** 单规则一轮：拉页 → 判重 → 规则引擎 → 落地/记账。 */
    private fun refreshRule(rule: SubscriptionRuleEntity, blocked: BlockedFilters): RefreshSummary {
        if (!budget.canFetch()) {
            logger.info("规则 {} 跳过：小时请求预算耗尽", rule.id)
            return RefreshSummary(skippedReason = "BUDGET_FETCH")
        }

        val params = parseParams(rule)
        val policy = AmbiguousPolicy.normalize(params.ambiguousPolicy)
        val seenGids = seenRepository.findBySubscriptionId(rule.id).map { it.gid }.toSet()
        var newCandidates = 0
        var accepted = 0
        var rejected = 0
        var ambiguous = 0
        var downloadsStarted = 0

        // 游标分页：EH 搜索结果的下一页由页面里的 next 链接给出；用 page+1
        // 拼 URL 在下一页会拿到空列表（实测只扫到第 1 页就结束）。这里始终
        // 跟随 nextHref，直到没有下一页或达到本轮页数上限。
        var nextUrl: String? = buildRuleUrl(rule, params, 0)
        var pagesFetched = 0
        val maxPagesThisRound = serverConfig.getLong(
            ServerConfigService.KEY_SUBSCRIPTION_REFRESH_MAX_PAGES,
            MAX_PAGES_PER_ROUND.toLong(),
        ).coerceIn(1L, 20L).toInt()
        while (nextUrl != null && pagesFetched < maxPagesThisRound) {
            if (!budget.canFetch()) break
            val url = nextUrl
            if (governor?.acquirePage("list", url = url) == false) {
                logger.warn("规则 {} 抓取节奏等待被中断，结束本轮", rule.id)
                break
            }
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))
            }.getOrElse { t ->
                if (isRateLimited(t)) budget.noteRateLimited()
                if (availability.onUpstreamError(t.message)) {
                    logger.warn("规则 {} 触发 EH 封禁，停止本轮并退避", rule.id)
                }
                logger.warn("规则 {} 第 {} 页拉取失败：{}", rule.id, pagesFetched, t.message)
                break
            }
            budget.recordFetch()
            pagesFetched++
            audit?.log(
                "list_page",
                "ruleId" to rule.id,
                "url" to url,
                "items" to (result.galleryInfoList?.size ?: 0),
                "gids" to (result.galleryInfoList ?: emptyList()).map { it.gid },
            )

            val items = result.galleryInfoList ?: emptyList()
            items.forEach { info ->
                audit?.logItem(
                    "refresh", rule.id, info,
                    com.hippo.anotherviewer.client.SiteUrl.getGalleryDetailUrl(info.gid, info.token),
                )
            }
            if (items.isEmpty()) break // 无更多结果
            var processedThisPage = 0
            for (info in items) {
                // 先缓存元数据（本地写入，不请求 EH）：被拒的条目也留下，
                // 之后换规则重筛时不必再拉一次列表。
                runCatching { metaCache.cache(info, rule.id) }
                if (seenGids.contains(info.gid)) continue // 已见 gid 跳过
                if (processedThisPage >= MAX_CANDIDATES_PER_RULE) break // 单轮上限
                processedThisPage++
                newCandidates++
                // 判定层模式（2026-12-13）：刷新只负责发现 + 缓存元数据，是否
                // 入队由 SubscriptionJudgmentService 统一按「规则 + 评分 + 配额」
                // 决定。这里标记 seen（列表不再重扫），但不判定、不下载。
                if (judgmentLayerEnabled()) {
                    markSeen(rule.id, info.gid)
                    continue
                }
                val verdict = ruleEngine.evaluate(info, params, blocked)
                // 是否已「处理完毕」：只有处理完才记入 seen 水位。
                // 预算耗尽导致没下载的候选**必须留着重试**，否则会被永久丢弃
                // （日上限 30 部一到，后续命中的作品既不下也不再看）。
                var handled = true
                when (verdict.verdict) {
                    SubscriptionRuleEngine.RuleVerdict.ACCEPT -> {
                        accepted++
                        val rowId = tryAutoDownload(rule, info)
                        if (rowId != null) downloadsStarted++ else handled = false
                        recordDecision(rule, info, verdict, "ACCEPT", 1.0f, actedOn = rowId)
                    }
                    SubscriptionRuleEngine.RuleVerdict.REJECT -> {
                        rejected++
                        recordDecision(rule, info, verdict, "REJECT", 1.0f, actedOn = null)
                    }
                    // AMBIGUOUS 的处置由规则的 ambiguousPolicy 决定：DOWNLOAD（缺省）
                    // 直接进下载目录，SKIP 只记账不下载。只在信息不足时睁一只眼，
                    // 明确不符的 REJECT 仍然挡掉。verdict 记 PENDING 保留「模糊」这一
                    // 信息——SKIP 档下它就是待人工复判的队列。
                    SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS -> {
                        ambiguous++
                        val rowId = if (policy == AmbiguousPolicy.SKIP) null else tryAutoDownload(rule, info)
                        if (rowId != null) downloadsStarted++
                        // SKIP 是用户的明确选择 → 算处理完毕；DOWNLOAD 却没下成 → 留待重试。
                        else if (policy != AmbiguousPolicy.SKIP) handled = false
                        recordDecision(rule, info, verdict, "PENDING", 0.0f, actedOn = rowId)
                    }
                }
                if (handled) markSeen(rule.id, info.gid)
            }
            nextUrl = result.nextHref?.takeIf { it.isNotBlank() }
        }

        // 规则水位：lastRunAt + cursor（last seen gid）+ lastResult。
        rule.lastRunAt = System.currentTimeMillis()
        rule.lastResult = "new=$newCandidates accept=$accepted reject=$rejected ambiguous=$ambiguous"
            .take(1024)
        rule.lastModified = stamp()
        ruleRepository.save(rule)

        return RefreshSummary(
            rulesRun = 1,
            newCandidates = newCandidates,
            accepted = accepted,
            rejected = rejected,
            ambiguous = ambiguous,
            downloadsStarted = downloadsStarted,
        )
    }

    /**
     * ACCEPT 候选触发自动下载：预算允许时 addDownload（gid 幂等）+ startDownload
     * （自带会话+熔断检查）。返回落地下载行 id；未落地/预算耗尽返回 null。
     */
    private fun tryAutoDownload(rule: SubscriptionRuleEntity, info: GalleryInfo): Long? {
        if (!budget.canAutoDownload()) {
            logger.info("规则 {} gid={} 预算耗尽：只记 ACCEPT 行不触发下载", rule.id, info.gid)
            return null
        }
        val existing = downloadInfoRepository.findAllByGid(info.gid).firstOrNull()
        val request = DownloadAddRequest(
            gid = info.gid,
            token = info.token ?: "",
            title = info.title,
            thumb = info.thumb,
            label = rule.label,
            auto = true,
            // P2-6 同族（口径模板：SubscriptionBackfillService.tryAutoDownload）：列表页
            // 已带到的元数据建行时直接透传落行，省掉「先落空行再等下载管线解析详情页
            // 回填」的中间态。口径与 addDownload 消费端（DownloadService 新行分支）
            // 一致：字符串 null/空白 = 未知（消费端把空白 titleJpn 归一成 ""）；
            // category/rating 的 0 本就是两侧共用的「未知」哨兵，原样传。
            titleJpn = info.titleJpn?.takeIf { it.isNotBlank() }?.take(512),
            category = info.category,
            posted = info.posted?.takeIf { it.isNotBlank() }?.take(64),
            uploader = info.uploader?.takeIf { it.isNotBlank() }?.take(256),
            rating = info.rating,
        )
        val added = downloadService.addDownload(request)
        // addDownload 对活行返回 false（gid 幂等）：行已存在则直接取其 id。
        val rowId = if (added) {
            downloadInfoRepository.findByGid(info.gid)?.id
        } else {
            existing?.id
        } ?: return null

        // 职责边界：订阅只负责「发现并入队一次」。
        // - 新行（added=true）：启动它。
        // - 已存在的行：只有 state=0（空闲）才启动；排队/下载中的不能被打断，
        //   state=4（失败）交给下载模块的自动重试，订阅不越权重启
        //   （否则每轮刷新都会绕过重试上限反复拉起同一个失败行）。
        val shouldStart = added || existing?.state == 0
        if (shouldStart) {
            runCatching { downloadService.startDownload(rowId) }.onFailure {
                logger.warn("自动下载启动失败 gid={}：{}", info.gid, it.message)
            }
        }
        budget.recordAutoDownload()
        return rowId
    }

    /** 落 triage_decision 行（gid 级缓存命中则不重记）。 */
    private fun recordDecision(
        rule: SubscriptionRuleEntity,
        info: GalleryInfo,
        verdict: SubscriptionRuleEngine.Verdict,
        verdictName: String,
        confidence: Float,
        actedOn: Long?,
    ) {
        val existing = triageRepository.findByGid(info.gid)
        if (existing != null) return // gid 已有判定行：不重记（缓存命中语义）
        val now = System.currentTimeMillis()
        val entity = TriageDecisionEntity().apply {
            gid = info.gid
            token = info.token
            title = info.title?.take(512)
            titleJpn = info.titleJpn?.take(512)
            thumb = info.thumb?.take(512)
            simpleTags = info.simpleTags?.joinToString(",")
            category = info.category
            rating = info.rating
            pages = info.pages
            source = "rule"
            this.verdict = verdictName
            this.confidence = confidence
            rationale = verdict.reason.take(512)
            model = null
            costTokens = 0
            createdAt = now
            this.actedOn = actedOn
            subscriptionId = rule.id
            username = usernameProvider.currentUsername()
            lastModified = stamp()
        }
        triageRepository.save(entity)
    }

    /** 落 subscription_seen 水位行。 */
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

    /**
     * 规则 → 上游 mode：TOPLIST 用 MODE_TOP_LIST；有 keyword 用 MODE_NORMAL
     * （搜索形态，与 GalleryService.buildSearchUrl 同）；否则 MODE_SUBSCRIPTION
     * （/watched 订阅标签流，与 buildFeedUrl("subscription") 同）。
     */
    private fun ruleMode(rule: SubscriptionRuleEntity): Int = when {
        rule.kind == SubscriptionRuleKind.TOPLIST.value -> ListUrlBuilder.MODE_TOP_LIST
        rule.keywordNotBlank() -> ListUrlBuilder.MODE_NORMAL
        else -> ListUrlBuilder.MODE_SUBSCRIPTION
    }

    /** 规则 params 的 keyword 是否非空（mode 选择用；损坏 JSON 回落 false）。 */
    private fun SubscriptionRuleEntity.keywordNotBlank(): Boolean =
        parseParams(this).keyword?.isNotBlank() == true

    /**
     * 经共享 core [ListUrlBuilder] 构造上游 URL，形状与
     * GalleryService.buildSearchUrl/buildFeedUrl 完全一致（同一参数语义）。
     */
    private fun buildRuleUrl(rule: SubscriptionRuleEntity, params: SubscriptionRuleParams, page: Int): String {
        val builder = ListUrlBuilder()
        builder.mode = ruleMode(rule)
        builder.pageIndex = page
        // TOPLIST 流走 getTopListUrl()?follow=...：mFollow 必须显式给（缺省 null
        // 会拼出 "null"）；非 toplist 模式不读 mFollow，设了无副作用。
        builder.setFollow("time")
        // category：前端排除位掩码 → 反转发 f_cats（与 buildSearchUrl 同形）。
        builder.category = if (params.category != 0) {
            params.category.inv() and SiteConfig.ALL_CATEGORY
        } else {
            SiteUtils.NONE
        }
        params.keyword?.takeIf { it.isNotBlank() }?.let { builder.keyword = it.trim() }
        builder.order = params.sort
        // 高级位：advanceSearch 默认 -1（不发 advsearch）；0 = 发 advsearch=1 无 scope 位。
        if (params.advanceSearch > 0) builder.advanceSearch = params.advanceSearch
        if (params.minRating > 0) builder.minRating = params.minRating
        if (params.pageFrom > 0) builder.pageFrom = params.pageFrom
        if (params.pageTo > 0) builder.pageTo = params.pageTo
        return builder.build()
    }

    /**
     * 解析规则 params JSON。
     *
     * 这里**必须容忍未知字段**：`SubscriptionRuleParams` 会随功能迭代加新键
     * （最近一个例子是 `expr`）。Jackson 默认 `FAIL_ON_UNKNOWN_PROPERTIES=true`，
     * 一个不认识的键会让整份 params 反序列化失败，而失败又被下面的兜底吞成
     * 「全部默认值」——规则会静默退化成纯拉取流，且并发地把 keyword/category
     * 全清空。所以里层的 mapper 关掉该开关（见 [paramsMapper]）。
     *
     * 真正损坏（语法错、类型错）时仍然回落空参数，但**必须留下能定位的日志**：
     * 静默退化是比崩溃更难查的故障。
     */
    private fun parseParams(rule: SubscriptionRuleEntity): SubscriptionRuleParams {
        val parsed = rule.params?.let { p ->
            runCatching { paramsMapper.readValue<SubscriptionRuleParams>(p) }.getOrElse {
                logger.warn(
                    "规则 {} params 解析失败，本轮回落到空参数（该规则会退化为纯拉取流）：{}",
                    rule.id, it.message,
                )
                null
            }
        }
        return parsed ?: SubscriptionRuleParams()
    }

    /** 序列化规则 params（保存规则时由控制器/服务调用，落 subscription_rule.params）。 */
    fun serializeParams(params: SubscriptionRuleParams): String = mapper.writeValueAsString(params)

    private fun stamp(): Long = syncClock.next()

    /** 判定层是否接管自动下载（判定模式只采集，不下发）。 */
    private fun judgmentLayerEnabled(): Boolean =
        serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false)

    /** 上游限流信号识别（509 / 429 / 自定义错误串）。 */
    private fun isRateLimited(t: Throwable): Boolean {
        val msg = t.message.orEmpty()
        return msg.contains("509") || msg.contains("429") || msg.contains("rate", ignoreCase = true) ||
            msg.contains("limit", ignoreCase = true)
    }
}
