package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteClient
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.SiteUtils
import com.hippo.anotherviewer.client.data.GalleryDetail
import com.hippo.anotherviewer.client.parser.ParserUtils
import com.hippo.anotherviewer.web.config.PrivacyMaskFilter
import com.hippo.anotherviewer.web.dto.MetadataRepairStatsDto
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.GalleryInfoBase
import com.hippo.anotherviewer.web.entity.HistoryInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import jakarta.annotation.PostConstruct
import okhttp3.Call
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service

/**
 * 存量元数据巡检（docs/plan-2026-12-06-metadata-repair.md）。
 *
 * 背景：早期入库路径只写了 gid/token/title，`titleJpn`/`category`/`posted`/
 * `uploader` 留空，`gallery_tags` 运行时从不写入（全库 tags 恒空）。这些缺口
 * 无法从本地补齐——只有站点有（gdata + 详情页）。本服务按 gid 批量回填。
 *
 * **评论也是元数据**（2026-12-06 并入）：评论就在同一个详情页里，跟 gid 走、
 * 由同一轮巡检补齐，因此不另立排程。两种取数通道按需选择：
 *
 * - 只缺字段 → gdata（25 条/请求）；
 * - 还缺评论 → 该批改打详情页（`?hc=1`，1 条/请求），字段与评论一趟拿全。
 *
 * 语义（**只补缺，绝不覆盖本地原文标题**）：
 * - 候选 = 存活行里**仍缺字段或仍缺评论**的行，且距上次巡检超过
 *   `metadata.repair_retry_days`；
 * - title 仅在空或被 [PrivacyMaskFilter] 脱敏时才写：gdata 的 title 是罗马字，
 *   本地 `title` 常为日文/中文原文，直接用 API 覆盖会把原文冲成罗马字；
 * - titleJpn 空 → 填 API 的 `title_jpn`；titleJpn 与 title 相同（早期写入把
 *   罗马字塞进了副标题列）→ 用 API 值替换，API 也没有就清空该列；
 * - 其余字段只在空/0 时填；`gallery_tags` 与 simpleTags 一律按 API 重写；
 * - 评论整组替换：上游仍有的就地更新、消失的删、新增的插；本地留言（负 id）不删；
 * - 单条 error 不毒化整批；
 * - 候选游标用 id 键集推进（不是 offset）：回填后行会脱离候选集，offset 会漏。
 *
 * 上游本来就没有 `title_jpn`、或 token 已失效的行补不上任何字段，永远满足
 * 「缺字段」条件。若不用 `metadataCheckedAt` 节流，它们每轮都会重新变候选、
 * 反复打必然失败的请求（列表被这类行占满后还会挤掉真正可补的行）。
 * 因此真正写库时同步打戳；评论另有 `commentsCheckedAt` 水位，二者互不节流。
 *
 * dry-run 只统计不落库；不计入任何 KV 水位（水位由调用方/调度器维护）。
 */
@Service
class MetadataRepairService(
    private val downloadRepository: DownloadInfoRepository,
    private val historyRepository: HistoryInfoRepository,
    private val galleryTagService: GalleryTagService,
    private val galleryCommentService: GalleryCommentService,
    private val sessionManager: SiteSessionManager,
    private val availability: EhAvailabilityService,
    private val syncClock: SyncClock? = null,
    private val serverConfig: ServerConfigService? = null,
) {
    private val logger = LoggerFactory.getLogger(MetadataRepairService::class.java)

    private fun stamp(): Long = syncClock?.next() ?: System.currentTimeMillis()

    companion object {
        /**
         * 重试间隔上限：一年。评论刷新窗口共用同一口径（写入口 @Max(365)、
         * [commentsRetryBefore] 与 MetadataRepairScheduler.effectiveCommentRefreshDays
         * 都收敛到这里），公开供调度器引用，避免各处再抄一个 365 分叉。
         */
        const val RETRY_DAYS_MAX = 365
    }

    @PostConstruct
    fun init() {
        // API 请求走 SiteEngine，站点设置/过滤器单例必须先就位（web 进程不会
        // 经过 Android 的 initializer）。GalleryLookupService 也做，幂等。
        SiteEngine.initialize()
    }

    enum class Scope {
        /** 只修下载库。 */
        DOWNLOADS,

        /** 只修历史库。 */
        HISTORY,

        /** 两库都修（默认）。 */
        ALL,
    }

    /**
     * @param rowsExamined 从库里取出的候选行数。
     * @param rowsChanged 实际被写了至少一个字段或评论的行（dry-run 时表示「将会改」）。
     * @param fieldsChanged 逐字段命中计数，键为字段名（`comments` 是评论条数）。
     * @param missingToken 候选里缺 token（无法请求上游）而跳过的行数。
     * @param notFound 上游返回 `Gallery not found` 的行数（expunge/删档）。
     * @param keyRejected 上游返回 token 错误（`Key missing, or incorrect key`）的行数。
     * @param requests 实际发出的上游请求数。
     * @param blocked 开始时就处于 EH 熔断，未发任何请求。
     * @param dryRun 与入参一致。
     */
    data class RepairStats(
        val rowsExamined: Int,
        val rowsChanged: Int,
        val fieldsChanged: Map<String, Int>,
        val missingToken: Int,
        val notFound: Int,
        val keyRejected: Int,
        val requests: Int,
        val blocked: Boolean,
        val dryRun: Boolean,
    )

    /** Job.result / 预览响应的 JSON 视图。 */
    fun toDto(stats: RepairStats): MetadataRepairStatsDto = MetadataRepairStatsDto(
        rowsExamined = stats.rowsExamined,
        rowsChanged = stats.rowsChanged,
        fields = stats.fieldsChanged,
        missingToken = stats.missingToken,
        notFound = stats.notFound,
        keyRejected = stats.keyRejected,
        requests = stats.requests,
        blocked = stats.blocked,
        dryRun = stats.dryRun,
    )

    /** 批次大小：站点 gdata 上限 25（实测 26 条即整批 `too many gidlist requests`）。 */
    private val batchSize = 25

    /** 批间隔：实测 5 批连发 5.5s 无 429，800ms 已很保守。 */
    var batchDelayMs: Long = 800

    private object SimpleTask : SiteClient.Task {
        override fun isCancelled(): Boolean = false
        override fun setCall(call: Call) = Unit
    }

    /** 候选量（状态卡）：只读计数，不发请求。 */
    fun countCandidates(scope: Scope, sinceMillis: Long): Long {
        val retryBefore = retryBefore()
        val commentsRetryBefore = commentsRetryBefore()
        var total = 0L
        if (scope != Scope.HISTORY) total += downloadRepository.countMetadataGaps(sinceMillis, retryBefore, commentsRetryBefore)
        if (scope != Scope.DOWNLOADS) total += historyRepository.countMetadataGaps(sinceMillis, retryBefore, commentsRetryBefore)
        return total
    }

    /** 待补评论的量（状态卡单独展示：它才是请求成本的大头）。 */
    fun countCommentCandidates(scope: Scope, sinceMillis: Long): Long {
        val commentsRetryBefore = commentsRetryBefore()
        var total = 0L
        if (scope != Scope.HISTORY) total += downloadRepository.countCommentGaps(commentsRetryBefore)
        if (scope != Scope.DOWNLOADS) total += historyRepository.countCommentGaps(commentsRetryBefore)
        return total
    }

    /**
     * 重试节流水位：`metadataCheckedAt` 早于它的行才重新进候选。
     * 补不上的行（上游无 title_jpn / token 失效）因此在窗口内不会被反复请求。
     */
    private fun retryBefore(): Long {
        val days = (serverConfig?.get(ServerConfigService.KEY_METADATA_RETRY_DAYS)?.toIntOrNull() ?: 0)
            .coerceIn(1, RETRY_DAYS_MAX)
        return System.currentTimeMillis() - days * 86_400_000L
    }

    /** 评论重试节流：评论变得快，独立一个（更短）的窗口。 */
    private fun commentsRetryBefore(): Long {
        val days = (serverConfig?.get(ServerConfigService.KEY_COMMENT_REFRESH_DAYS)?.toIntOrNull() ?: 0)
            .coerceIn(1, RETRY_DAYS_MAX)
        return System.currentTimeMillis() - days * 86_400_000L
    }

    /**
     * 扫描并回填。返回统计；调用方负责进度展示与水位写入。
     *
     * @param sinceMillis 只处理 `lastModified > sinceMillis` 的行；0 = 全表。
     * @param onProgress 每批回调 (stage, processed, total)，total 为候选总数。
     * @param isCancelled 返回 true 时在下一批之前收尾退出。
     */
    @Suppress("CyclomaticComplexMethod")
    fun repair(
        scope: Scope = Scope.ALL,
        dryRun: Boolean = false,
        sinceMillis: Long = 0,
        limit: Int = 0,
        onProgress: (stage: String, processed: Long, total: Long) -> Unit = { _, _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): RepairStats = synchronized(this) {
        doRepair(scope, dryRun, sinceMillis, limit, onProgress, isCancelled)
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun doRepair(
        scope: Scope,
        dryRun: Boolean,
        sinceMillis: Long,
        limit: Int,
        onProgress: (stage: String, processed: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): RepairStats {
        val stats = mutableMapOf<String, Int>()

        if (availability.isBlocked()) {
            onProgress("skipped:EH_UNAVAILABLE", 0, 0)
            return RepairStats(0, 0, emptyMap(), 0, 0, 0, 0, true, dryRun)
        }

        val targets = mutableListOf<TargetRow>()
        val retryBefore = retryBefore()
        val commentsRetryBefore = commentsRetryBefore()
        if (scope != Scope.HISTORY) {
            // 键集分页取候选：每页都从 afterId 之后取，回填过的行自然脱离。
            var afterId = 0L
            while (true) {
                val page = downloadRepository.findMetadataGapsAfter(
                    sinceMillis, retryBefore, commentsRetryBefore, afterId, PageRequest.of(0, batchSize),
                ).content
                if (page.isEmpty()) break
                targets += page.map { TargetRow.Download(it.id, it.gid, it.token, needsComments(it)) }
                afterId = page.last().id
                if (limit > 0 && targets.size >= limit) break
            }
        }
        if (scope != Scope.DOWNLOADS && (limit <= 0 || targets.size < limit)) {
            var afterId = 0L
            while (true) {
                val page = historyRepository.findMetadataGapsAfter(
                    sinceMillis, retryBefore, commentsRetryBefore, afterId, PageRequest.of(0, batchSize),
                ).content
                if (page.isEmpty()) break
                targets += page.map { TargetRow.History(it.id, it.gid, it.token, needsComments(it)) }
                afterId = page.last().id
                if (limit > 0 && targets.size >= limit) break
            }
        }

        val total = if (limit > 0) targets.take(limit) else targets
        var examined = 0
        var changed = 0
        var missingToken = 0
        var notFound = 0
        var keyRejected = 0
        var requests = 0

        val batches = total.chunked(batchSize)
        batches.forEachIndexed { index, batch ->
            if (isCancelled()) {
                return finish(stats, examined, changed, missingToken, notFound, keyRejected, requests, dryRun)
            }
            // gid → 行集合：同一作品可能同时在下载库与历史库，按 gid 去重只发一次请求，
            // 但两行都要应用（否则被覆盖的那行永远补不上、每轮回填都会重新出现）。
            val fetchable = HashMap<Long, MutableList<TargetRow>>()
            batch.forEach { row ->
                if (row.token.isNullOrBlank()) missingToken++ else fetchable.getOrPut(row.gid) { mutableListOf() } += row
            }
            examined += batch.size
            if (fetchable.isNotEmpty()) {
                // 这一批有没有行还缺评论：有就走详情页（一趟既补字段又补评论），
                // 全都只缺字段时才用便宜的 gdata 批量。
                val needComments = fetchable.values.any { rows -> rows.any { it.needsComments } }
                if (needComments) {
                    fetchDetailPage(fetchable, stats, dryRun, total.size, examined, onProgress).forEach {
                        requests += it.requests
                        changed += it.rowsChanged
                        notFound += it.notFound
                        keyRejected += it.keyRejected
                    }
                } else {
                    requests++
                    val payload = try {
                        SiteEngine.fetchGalleryMetadata(
                            SimpleTask,
                            sessionManager.okHttpClient,
                            fetchable.values.map { SiteEngine.GidToken(it.first().gid, it.first().token!!) },
                            SiteUrl.getReferer(),
                        )
                    } catch (e: Throwable) {
                        if (availability.isBlocked()) {
                            onProgress("skipped:EH_UNAVAILABLE", examined.toLong(), total.size.toLong())
                            return finish(stats, examined, changed, missingToken, notFound, keyRejected, requests, dryRun)
                        }
                        logger.warn("metadata repair batch {} failed: {}", index, e.message)
                        null
                    }
                    for (meta in payload.orEmpty()) {
                        val rows = fetchable[meta.gid] ?: continue
                        val error = meta.error
                        when {
                            error == null -> rows.forEach { row ->
                                val applied = applyEntry(row, meta, dryRun)
                                if (applied.isNotEmpty()) {
                                    changed++
                                    applied.forEach { stats.merge(it, 1, Int::plus) }
                                }
                            }
                            error.contains("not found", true) || meta.expunged -> {
                                notFound++
                                if (!dryRun) rows.forEach { touch(it) }
                            }
                            else -> {
                                keyRejected++
                                if (!dryRun) rows.forEach { touch(it) }
                            }
                        }
                    }
                }
            }
            onProgress("fetching", examined.toLong(), total.size.toLong())
            if (index < batches.lastIndex && batchDelayMs > 0) Thread.sleep(batchDelayMs)
        }
        return finish(stats, examined, changed, missingToken, notFound, keyRejected, requests, dryRun)
    }

    /** 一批里单个 gid 的详情页结果（供 doRepair 累计）。 */
    private data class DetailOutcome(
        val requests: Int,
        val rowsChanged: Int,
        val notFound: Int,
        val keyRejected: Int,
        val comments: Int,
    )

    /**
     * 逐 gid 打详情页（`?hc=1`）：字段与评论一趟拿全。
     *
     * 详情页是 1 条/请求，比 gdata 贵，只在「这批确实缺评论」时走这里。
     * 上游 5xx/验证码 → detail 为 null，算失败（打戳后退出本轮），但**不清库**：
     * 一次 500 不该把已存的评论删干净。
     *
     * 评论按 gid 只替换一次（同一作品在下载库与历史库各有一行，字段要分别写、
     * 评论是 gid 维度的，重复写只是白做）。
     */
    private fun fetchDetailPage(
        fetchable: Map<Long, MutableList<TargetRow>>,
        stats: MutableMap<String, Int>,
        dryRun: Boolean,
        total: Int,
        examined: Int,
        onProgress: (stage: String, processed: Long, total: Long) -> Unit,
    ): List<DetailOutcome> {
        val outcomes = mutableListOf<DetailOutcome>()
        fetchable.entries.forEachIndexed { i, (gid, rows) ->
            if (availability.isBlocked()) {
                onProgress("skipped:EH_UNAVAILABLE", examined.toLong(), total.toLong())
                return outcomes
            }
            val detail: GalleryDetail? = try {
                SiteEngine.getGalleryDetail(
                    null, sessionManager.okHttpClient, SiteUrl.getGalleryDetailUrl(gid, rows.first().token!!, 0, true),
                )
            } catch (e: Throwable) {
                logger.warn("metadata repair detail {} failed: {}", gid, e.message)
                null
            }
            if (detail == null) {
                // 抓过评论这件事本身已经发生过：打戳，否则一次 500 会让这批行
                // 每轮都重新进候选、把请求全烧在同一个坏页面上。
                if (!dryRun) rows.forEach { touch(it, markComments = true) }
                outcomes += DetailOutcome(1, 0, 0, 1, 0)
                return@forEachIndexed
            }
            var changedRows = 0
            rows.forEach { row ->
                val applied = applyDetail(row, detail, dryRun)
                if (applied.isNotEmpty()) {
                    changedRows++
                    applied.forEach { stats.merge(it, 1, Int::plus) }
                }
            }
            // detail.comments 为 null = 页面里没有评论区（删档/隐藏），此时不动库。
            val live = detail.comments?.comments?.toList()
            var stored = 0
            if (live != null) {
                stored = if (dryRun) live.size else galleryCommentService.replace(gid, live)
                stats.merge("comments", stored, Int::plus)
            }
            if (!dryRun) rows.forEach { touch(it, markComments = true) }
            outcomes += DetailOutcome(1, changedRows, 0, 0, stored)
            if (i < fetchable.size - 1 && batchDelayMs > 0) Thread.sleep(batchDelayMs)
        }
        return outcomes
    }

    private fun finish(
        fields: MutableMap<String, Int>,
        examined: Int,
        changed: Int,
        missingToken: Int,
        notFound: Int,
        keyRejected: Int,
        requests: Int,
        dryRun: Boolean,
    ) = RepairStats(examined, changed, fields, missingToken, notFound, keyRejected, requests, false, dryRun)

    /**
     * 候选行游标。id 是各表主键，gid/token 是请求所需；实体本身在应用阶段
     * 再取（批内可能已被别的路径改过，避免拿陈旧快照写回）。
     */
    private sealed interface TargetRow {
        val id: Long
        val gid: Long
        val token: String?
        val needsComments: Boolean

        data class Download(
            override val id: Long,
            override val gid: Long,
            override val token: String?,
            override val needsComments: Boolean,
        ) : TargetRow

        data class History(
            override val id: Long,
            override val gid: Long,
            override val token: String?,
            override val needsComments: Boolean,
        ) : TargetRow
    }

    /** 把一条 gdata 结果应用到行上；返回实际改写的字段名集合。dry-run 不保存。 */    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun applyEntry(row: TargetRow, meta: SiteEngine.GalleryMetadata, dryRun: Boolean): List<String> {
        val entity: GalleryInfoBase = entityOf(row) ?: return emptyList()

        // dry-run 在持久化上下文里改的是受管实体，不清回原值等于真写了。
        val snapshot = if (dryRun) snapshotOf(entity) else null

        val changed = applyFields(entity, meta.title, meta.titleJpn, meta.uploader, meta.posted, meta.rating, meta.category, meta.fileCount, meta.tags)
        if (dryRun) {
            if (changed.isNotEmpty()) restore(entity, snapshot!!)
            return changed
        }
        // 无论补没补到字段都要打戳：这本就是「查过了」的记账，补不上的行靠它
        // 退出候选，否则每轮都会重新变候选、反复打必然失败的请求。lastModified
        // 只在真改了字段时才推（同步水位），免得空转把整库都推一遍。
        saveRow(row, entity, changed.isNotEmpty())
        if (changed.isNotEmpty() && meta.tags.isNotEmpty()) galleryTagService.replaceTags(row.gid, meta.tags)
        return changed
    }

    /**
     * 详情页结果：字段与 gdata 同一套「只补缺」规则（取数来源不同，应用规则一致，
     * 避免两条通道漂移）。评论在 [fetchDetailPage] 里按 gid 整组替换，这里只标字段。
     */
    @Suppress("CyclomaticComplexMethod")
    private fun applyDetail(row: TargetRow, detail: GalleryDetail, dryRun: Boolean): List<String> {
        val entity: GalleryInfoBase = entityOf(row) ?: return emptyList()
        val snapshot = if (dryRun) snapshotOf(entity) else null

        val tags = detail.simpleTags?.toList().orEmpty()
        val changed = applyFields(
            entity,
            detail.title,
            detail.titleJpn,
            detail.uploader,
            detail.posted?.let { postedSeconds(it) } ?: 0L,
            detail.rating,
            // 详情页的 category 已是枚举常量，反查回 gdata 的字符串口径再走同一套映射。
            SiteUtils.getCategory(detail.category).orEmpty(),
            detail.pages,
            tags,
        )
        if (dryRun) {
            if (changed.isNotEmpty()) restore(entity, snapshot!!)
            return changed
        }
        // 评论戳一并打上：这一趟确实抓过评论了，不能等下一轮再重打。
        saveRow(row, entity, changed.isNotEmpty(), markComments = true)
        if (tags.isNotEmpty()) galleryTagService.replaceTags(row.gid, tags)
        return changed
    }

    /** 只补空位的字段应用（两条取数通道共用）。返回实际改写的字段名。 */
    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    private fun applyFields(
        entity: GalleryInfoBase,
        apiTitle: String?,
        apiTitleJpn: String?,
        apiUploader: String?,
        apiPosted: Long,
        apiRating: Float,
        apiCategory: String,
        apiPages: Int,
        tags: List<String>,
    ): List<String> {
        val changed = mutableListOf<String>()
        val title = apiTitle?.takeIf { it.isNotBlank() }
        val maskedTitle = PrivacyMaskFilter.isMaskedTitle(entity.title)
        if ((entity.title.isNullOrBlank() || maskedTitle) && title != null) {
            entity.title = title
            changed += "title"
        }
        val duplicateTitle = !entity.titleJpn.isNullOrBlank() && entity.titleJpn == entity.title
        if (entity.titleJpn.isNullOrBlank() && !apiTitleJpn.isNullOrBlank()) {
            entity.titleJpn = apiTitleJpn
            changed += "titleJpn"
        } else if (duplicateTitle) {
            // 与 title 重复就是噪声：上游没有日文标题时清成 null，而不是留一个同值。
            entity.titleJpn = apiTitleJpn?.ifBlank { null }
            changed += "titleJpnDedup"
        }
        if (entity.uploader.isNullOrBlank() && !apiUploader.isNullOrBlank()) {
            entity.uploader = apiUploader
            changed += "uploader"
        }
        if (entity.posted.isNullOrBlank() && apiPosted > 0) {
            entity.posted = ParserUtils.formatDate(apiPosted * 1000)
            changed += "posted"
        }
        if (entity.rating == 0f && apiRating > 0f) {
            entity.rating = apiRating
            changed += "rating"
        }
        if (entity.category == 0) {
            val mapped = SiteUtils.getCategory(apiCategory)
            if (mapped > 0) {
                entity.category = mapped
                changed += "category"
            }
        }
        if (entity.pages <= 0 && apiPages > 0) {
            entity.pages = apiPages
            changed += "pages"
        }
        if (entity.simpleTags.isNullOrBlank() && tags.isNotEmpty()) {
            entity.simpleTags = tags.joinToString(",")
            changed += "simpleTags"
        }
        if (entity.simpleLanguage.isNullOrBlank()) {
            tags.firstOrNull { it.startsWith("language:", true) }
                ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    entity.simpleLanguage = it
                    changed += "simpleLanguage"
                }
        }
        return changed
    }

    /** 详情页的 posted 是已格式化字符串，转回 gdata 的秒级时间戳统一处理。 */
    private fun postedSeconds(posted: String): Long = try {
        ParserUtils.sDateFormat.parse(posted)?.time?.div(1000) ?: 0L
    } catch (e: Exception) {
        0L
    }

    private fun entityOf(row: TargetRow): GalleryInfoBase? = when (row) {
        is TargetRow.Download -> downloadRepository.findById(row.id).orElse(null)
        is TargetRow.History -> historyRepository.findById(row.id).orElse(null)
    }

    /**
     * 落库 + 打戳。字段戳恒打；评论戳只在真去抓过评论时打。
     *
     * `lastModified` 只在真改了东西时才推（同步水位），免得空转把整库都推一遍。
     */
    private fun saveRow(row: TargetRow, entity: GalleryInfoBase, touched: Boolean, markComments: Boolean = false) {
        val checkedAt = stamp()
        entity.metadataCheckedAt = checkedAt
        if (markComments) entity.commentsCheckedAt = checkedAt
        when (row) {
            is TargetRow.Download -> {
                val e = entity as DownloadInfoEntity
                if (touched) e.lastModified = checkedAt
                downloadRepository.save(e)
            }
            is TargetRow.History -> {
                val e = entity as HistoryInfoEntity
                if (touched) e.lastModified = checkedAt
                historyRepository.save(e)
            }
        }
    }

    /** 这一行是否还缺评论：从未抓过 / 已过评论重试期。 */
    private fun needsComments(entity: GalleryInfoBase): Boolean =
        entity.commentsCheckedAt == 0L || entity.commentsCheckedAt < commentsRetryBefore()

    /** 只打巡检戳，不碰业务列：上游给不出可用的值（删档/密钥失效）时用。 */
    private fun touch(row: TargetRow, markComments: Boolean = row.needsComments) {
        val entity = entityOf(row) ?: return
        saveRow(row, entity, touched = false, markComments = markComments)
    }

    /** dry-run 的可回滚快照：只覆盖 [applyFields] 会写的那几列。 */
    private class Snapshot(
        val title: String?,
        val titleJpn: String?,
        val uploader: String?,
        val posted: String?,
        val rating: Float,
        val category: Int,
        val pages: Int,
        val simpleTags: String?,
        val simpleLanguage: String?,
    )

    private fun snapshotOf(entity: GalleryInfoBase) = Snapshot(
        entity.title,
        entity.titleJpn,
        entity.uploader,
        entity.posted,
        entity.rating,
        entity.category,
        entity.pages,
        entity.simpleTags,
        entity.simpleLanguage,
    )

    private fun restore(entity: GalleryInfoBase, snapshot: Snapshot) {
        entity.title = snapshot.title
        entity.titleJpn = snapshot.titleJpn
        entity.uploader = snapshot.uploader
        entity.posted = snapshot.posted
        entity.rating = snapshot.rating
        entity.category = snapshot.category
        entity.pages = snapshot.pages
        entity.simpleTags = snapshot.simpleTags
        entity.simpleLanguage = snapshot.simpleLanguage
    }
}
