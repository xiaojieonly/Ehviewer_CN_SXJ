package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteRequestBuilder
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.web.config.PrivacyMaskFilter
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.*
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.DownloadLabelEntity
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository.TitleProjection
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.PageFileHashRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.service.integrity.PageHashWriter
import com.hippo.anotherviewer.web.service.integrity.RepairLogService
import com.hippo.anotherviewer.web.service.integrity.RepairResult
import com.hippo.anotherviewer.web.service.integrity.ReverifyStats
import com.hippo.anotherviewer.web.service.integrity.VGate
import com.hippo.anotherviewer.web.service.integrity.VGateResult
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.event.EventListener
import org.springframework.dao.CannotAcquireLockException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.File
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Download manager with bounded concurrency:
 *
 * - Gallery-level concurrency is capped by [SiteCoreConfigProperties.DownloadProperties.maxConcurrentGalleries]
 *   via a bounded thread pool; page-level concurrency per gallery is capped by
 *   [SiteCoreConfigProperties.DownloadProperties.maxConcurrentImages].
 * - 长画廊分片让出（公平调度）：一次取得画廊槽位最多跑 [SLICE_PAGE_BUDGET] 页，
 *   片边界若队列里还有其它等待画廊，则保存 done、把行退回排队（state=1）并以
 *   [PRIORITY_NEW] + 新序号排到队尾（不置失败、不排自动重试、不动重试计数）。
 * - Pause/cancel/delete use a cooperative stop flag (checked between pages and
 *   immediately before file writes) instead of `Thread.interrupt()`, which
 *   OkHttp ignores.
 * - Rows are only finalised after the worker has exited; the final save checks
 *   row existence so a finished worker can never resurrect a deleted row.
 * - A failed page-count fetch marks the task FAILED (state 4) instead of
 *   fabricating a fake 1-page completion.
 *
 * State semantics (Android `DownloadInfo.STATE_*`): 0=NONE/WAIT(paused),
 * 1=WAIT, 2=DOWNLOADING, 3=FINISHED, 4=FAILED.
 */
@Service
class DownloadService(
    private val downloadRepository: DownloadInfoRepository,
    private val labelRepository: DownloadLabelRepository,
    private val config: SiteCoreConfigProperties,
    private val eventPublisher: ApplicationEventPublisher,
    private val imageCacheService: ImageCacheService,
    private val sessionManager: SiteSessionManager,
    private val galleryLookup: GalleryLookupService,
    private val serverConfigService: ServerConfigService,
    private val availability: EhAvailabilityService,
    private val downloadDirIndex: DownloadDirIndex,
    // S10: 批量取 history 行 page 填下载列表 readProgress（findByGidIn，避免 N+1）。
    private val historyRepository: com.hippo.anotherviewer.web.repository.HistoryInfoRepository,
    private val usernameProvider: com.hippo.anotherviewer.web.config.CurrentUsernameProvider,
    // 文件完整性 Wave 2（S3）：页文件落盘时过 V 门并建/刷新 SHA-256 基线
    // （origin=downloader）。默认 null 仅为既有直构测试（DownloadControllerTest）
    // 的源兼容保留——那些用例不触达下载写入路径；Spring 装配按类型注入真实仓库。
    private val pageFileHashRepository: PageFileHashRepository? = null,
    // 文件完整性 Wave 3（S7）：修复日志（遥测，只追加）。默认 null 仅为既有直构
    // 测试的源兼容保留；Spring 装配按类型注入。
    private val repairLogService: RepairLogService? = null,
    // P-S8 进度批量+节流：页级进度内存累计 + 1s 合并落库（批量件见
    // DownloadProgressPersister）。默认直构（绑定本仓库）仅为既有直构测试的源兼容
    // 保留——那些用例不触达后台调度（afterPropertiesSet 才启动）；Spring 装配按
    // 类型注入容器级单例。
    private val progressPersister: DownloadProgressPersister = DownloadProgressPersister(downloadRepository),
    // v4（WP2）：WebUI 直写路径与 sync 合并共用服务器打戳时钟（time 业务字段保留墙钟，
    // 只有 lastModified 水位换 clock）。可空缺省仅为既有直构测试的源兼容保留——
    // null 时回退墙钟。
    private val syncClock: SyncClock? = null,
    // 元数据补全（2026-12-06）：详情回填时同步落 gallery_tags（标签表的唯一运行时
    // 写入口）。默认 null 仅为既有直构测试的源兼容保留——null 时跳过标签落库，
    // 其余字段回填不受影响；Spring 装配按类型注入。
    private val galleryTagService: GalleryTagService? = null,
    // 评论落库（2026-12-06）：下载完成异步抓一次，可空以便既有测试构造。
    private val galleryCommentService: GalleryCommentService? = null,
    // 抓取节奏总闸（2026-12-12 真实用户速率要求）：页面请求间距与画廊开始
    // 间距统一由 EhTrafficGovernor 放行。默认 null 仅为既有直构测试的源兼容。
    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
    // 本地抓取审计流水（JSONL）：下载开始/结束事件，供事后 review。
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
    // 订阅元数据缓存：入队时把 subscription_meta 已知的分类/标题等补进下载行，
    // 避免排队/失败行长期 category=0。可空仅为既有直构测试兼容；Spring 注入真实 bean。
    private val subscriptionMetaRepository: SubscriptionMetaRepository? = null,
) : DisposableBean {
    private val logger = LoggerFactory.getLogger(DownloadService::class.java)

    /** v4 打戳助手：有 SyncClock 走服务器单调时钟，直构测试场景回落墙钟。 */
    private fun stamp(): Long = syncClock?.next() ?: System.currentTimeMillis()

    private val mapper = jacksonObjectMapper()

    /** In-flight download tasks, keyed by download id. */
    private val tasks = ConcurrentHashMap<Long, DownloadTask>()

    /** 画廊级任务入队序号：同优先级队列严格 FIFO（比较器第二关键字）。 */
    private val enqueueSequence = AtomicLong(0)

    /**
     * 每个下载行的自动重试次数（失败后递增，成功后清零）。
     *
     * 只在内存里：重启后归零，等于给用户一次「重启后重新开始计数」的机会，
     * 而不是让一个反复失败的条目永久耗尽重试额度。
     */
    private val retryAttempts = ConcurrentHashMap<Long, Int>()

    /**
     * 每个下载 id 上一次失败尝试完成页数（仅内存，生命周期与 [retryAttempts] 一致）。
     *
     * 自动重试再次失败时若完成页数严格多于上次，说明重试有进展：清零
     * [retryAttempts]，让下一次调度从第 1 次（60s）重新开始，而不是继续
     * 滑向耗尽。无进展（含首次失败）照旧累计次数。
     */
    private val lastFailedCompletedPages = ConcurrentHashMap<Long, Int>()

    /**
     * 自动重试回调令牌：每次真正排定 [scheduleAutoRetry] 换新令牌；回调触发时
     * 令牌已变（手动开始 / 清状态 / 再次排定）则跳过。没有它时，手动重启后又
     * 失败会留下两枚定时器，旧的提前把同一 id 复活并重复累加 [retryAttempts]，
     * 把额度提早耗尽。
     */
    private val retryScheduleTokens = ConcurrentHashMap<Long, Long>()
    private val retryScheduleSequence = AtomicLong(0)

    /**
     * 延迟动作调度器：自动重试入队 + 启动时的孤儿行恢复。
     *
     * 独立于 [workerPool]：这两件事都只是「稍后再入队」，不该占用真正干活的
     * 线程，也不该因为排队而拖慢正在下载的任务。单线程即可——动作本身只做一次
     * 数据库查询和少量入队。
     */
    private val delayedScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "download-delayed-actions").apply { isDaemon = true }
        }

    /**
     * P2-1 失败日志聚合器：把烧队列的页级失败日志族（fetchImageUrl /
     * fetchPageCount / pageFailed / autoRetryExhausted）收敛为「5 分钟窗口内
     * 首次全量 WARN + 每 60s 一条汇总」；周期刷新由 [onApplicationReady] 挂在
     * [delayedScheduler] 上排定。规则详见 [DownloadAnomalyAggregator]。
     */
    private val anomalyAggregator = DownloadAnomalyAggregator()

    // 页面/画廊节流已收敛到 EhTrafficGovernor（全进程共享，含随机抖动）；
    // 这里不再保留独立的最小间隔，避免两套节拍叠加出不可控的等待。

    /** 同一次封禁只排一个到期续跑动作。 */
    private val banResumeScheduled = AtomicBoolean(false)

    /** P0-1 后续：同一次站点熔断冷却只排一个到期续跑动作（与 [banResumeScheduled] 相互独立的单飞）。 */
    private val siteResumeScheduled = AtomicBoolean(false)

    /**
     * Bounded gallery worker pool — at most [maxConcurrentGalleries] galleries
     * run concurrently; the rest wait in the queue. core==max 不变式，容量
     * 可经 [applyGalleryConcurrency] 运行时调整。
     */
    private val workerPool: ThreadPoolExecutor = ThreadPoolExecutor(
        config.download.maxConcurrentGalleries,
        config.download.maxConcurrentGalleries,
        60, TimeUnit.SECONDS,
        PriorityBlockingQueue<Runnable>()
    )

    /** 当前画廊并发（core==max 不变式的观测口，测试与启动回喂对齐用）。 */
    internal val galleryConcurrency: Int get() = workerPool.corePoolSize

    /** 队列实现探针：确认画廊队列使用优先级队列（缺口/封禁重试行优先）。 */
    internal val workerQueueIsPriorityQueue: Boolean get() = workerPool.queue is PriorityBlockingQueue<*>

    /**
     * 运行时调整画廊并发（设置页 PUT 落盘后调用，无需重启即生效）。
     * 入参钳制到 DownloadSettings 允许的 1..20；与当前值相等时跳过。
     * ThreadPoolExecutor 要求 core<=max：扩容先 max 后 core，缩容先 core
     * 后 max，否则抛 IllegalArgumentException。
     */
    fun applyGalleryConcurrency(n: Int) {
        val target = n.coerceIn(MIN_GALLERY_CONCURRENCY, MAX_GALLERY_CONCURRENCY)
        val current = workerPool.corePoolSize
        if (target == current) return
        if (target > current) {
            workerPool.maximumPoolSize = target
            workerPool.corePoolSize = target
        } else {
            workerPool.corePoolSize = target
            workerPool.maximumPoolSize = target
        }
    }

    private val okHttpClient get() = sessionManager.okHttpClient

    /**
     * One in-flight download. [stopRequested] is the cooperative pause/delete
     * flag; [finished] is counted down when the worker thread has fully exited
     * so callers can join before mutating the row.
     */
    private class DownloadTask(
        val id: Long,
        val gid: Long,
        val token: String,
        val downloadDir: String,
        val label: Int,
        maxConcurrentImages: Int
    ) {
        val stopRequested = AtomicBoolean(false)
        /**
         * 任务内封禁标记：页数/页 URL/页下载任一处捕获到封禁页文本即置位，
         * 收尾按「封禁暂停」处理（state=0 + ERROR_BANNED + 到期续跑），
         * 同时让其余页 worker 快速短路，不再继续打上游。
         */
        val banDetected = AtomicBoolean(false)
        /**
         * 服务优雅关停（destroy/SIGTERM/重启部署）中断：与用户手动暂停区分。
         * 停止收尾据此写 [ERROR_SHUTDOWN_PAUSED] 标记，启动恢复自动续跑；
         * 用户暂停/取消/删除路径不置位。
         */
        val shutdownRequested = AtomicBoolean(false)
        val finished = CountDownLatch(1)
        val pageExecutor: ExecutorService = Executors.newFixedThreadPool(maxConcurrentImages)

        /**
         * 传输速率采样：累计本次任务已落盘的图片字节数，按滑动窗口折算
         * bytes/s（契约 `DownloadProgress.speed` 的单位，见
         * contracts/websocket-protocol.md §3.1）。页 worker 并发累加，采样
         * 本身只读累计值 + 单调时钟，无锁竞争热点。
         */
        val transfer = TransferRateSampler()

        /**
         * 本次任务页级失败记录（1-based 页号 → 简短原因），供 incomplete 终态
         * error 摘要与收尾日志使用。页 worker 并发写，页号 key 互不重叠；
         * 同页重取成功后移除记录，成功/中断的页不留陈旧失败。
         */
        val failedPages = ConcurrentHashMap<Int, String>()

        /**
         * 本轮长画廊分片让出槽位的标记：让出后进度节拍器不再补发 state=2 采样帧
         * （避免把已退回排队 state=1 的行在 UI 上又刷成「下载中」）。让出后的下一
         * 轮由新 [DownloadTask] 承载，标记自然复位。
         */
        val yieldedSlot = AtomicBoolean(false)

        fun requestStop() {
            stopRequested.set(true)
        }

        /** 用户暂停或已检测到封禁：页 worker 一律尽快退出。 */
        fun isAborted(): Boolean = stopRequested.get() || banDetected.get()

        /** Wait for the worker to exit; returns false on timeout. */
        fun awaitFinished(timeoutMs: Long): Boolean {
            pageExecutor.shutdown()
            return try {
                finished.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    /**
     * 画廊级队列元素：优先级小者先跑，同优先级按入队序号 FIFO
     * （[enqueueSequence] 由 startDownload 分配）。ThreadPoolExecutor 的
     * 工作队列用 PriorityBlockingQueue 时，排队元素必须实现 Comparable，
     * 因此不直接把 lambda 交给 workerPool。
     */
    private class GalleryTask(
        val id: Long,
        val priority: Int,
        val sequence: Long,
        private val work: Runnable,
    ) : Runnable, Comparable<GalleryTask> {
        override fun run() = work.run()

        override fun compareTo(other: GalleryTask): Int {
            val byPriority = priority.compareTo(other.priority)
            if (byPriority != 0) return byPriority
            return sequence.compareTo(other.sequence)
        }
    }

    /** [writePageWithBaseline] 的详细结果：区分 V 门拒收与原子写失败（页级诊断用）。 */
    private sealed class PageWriteOutcome {
        data object Written : PageWriteOutcome()
        data class Rejected(val gate: VGateResult.Reject) : PageWriteOutcome()
        data object WriteFailed : PageWriteOutcome()
    }

    /**
     * 队列优先级：已部分完成（done>0）、失败于中途（Download incomplete）
     * 或带封禁标记的续跑行优先于新入队的 state=1 长队。
     */
    internal fun queuePriority(entity: DownloadInfoEntity): Int {
        val error = entity.error.orEmpty()
        val resume = entity.done > 0 ||
            error.contains("Download incomplete", ignoreCase = true) ||
            error.contains("banned", ignoreCase = true) ||
            error.contains(ERROR_SHUTDOWN_PAUSED)
        return if (resume) PRIORITY_RESUME else PRIORITY_NEW
    }

    /** 测试观测口：当前 workerPool 队列里等待中的下载 id（按出队顺序）。 */
    internal fun queuedDownloadIdsInOrder(): List<Long> {
        val queue = workerPool.queue as? PriorityBlockingQueue<*> ?: return emptyList()
        return queue.toArray()
            .filterIsInstance<GalleryTask>()
            .sorted()
            .map { it.id }
    }

    // ── query ───────────────────────────────────────────────────

    fun listDownloads(
        labelId: Int? = null,
        offset: Int = 0,
        limit: Int = 100,
        sort: String = "time_desc",
        q: String? = null,
        regex: Boolean = false,
    ): DownloadListResponse {
        // A5 契约：offset 为行偏移、limit 为每页条数。PageRequest 以页码为参数，
        // 换算 pageIndex = offset / limit（前端按 limit 倍数递增，语义精确）。
        // 排序（sort 参数，未知值回落默认 time_desc=添加时间倒序=最新在前）：
        //   time_desc / time_asc / title_asc / title_desc
        // 过滤：q 非空时按标题/标题日文匹配；regex=true 时 q 按正则解释
        // （SQLite 无 REGEXP：SQL 层仅按 label 投影，正则匹配+排序在服务端内存完成）。
        // 分页契约：limit 钳制 [1,500]，负载留在服务器（2026-09-06 回滚
        // 098f1c04 的一次拉全量，恢复 df382ee7 跳页分页形态）。
        val size = limit.coerceIn(1, 500)
        val sortObj = sortOf(sort)
        val pageable = PageRequest.of(offset.coerceAtLeast(0) / size, size, sortObj)
        // A7-2（D12）：标签列表过滤墓碑（downloadLabel 是同步软删实体）。
        val labels = labelRepository.findAll().filter { !it.deleted }

        val labelFilter = labelId?.takeIf { it != 0 }
        val qFilter = q?.takeIf { it.isNotBlank() }

        // A7-2（D1）：列表与 total 一律仅存活行（墓碑行是同步删除的传播载体，
        // 不列进 REST 列表、不计入 total——内容/total 在有墓碑时变小是修复）。
        val (rows, totalCount) = when {
            qFilter != null -> keywordPage(labelFilter, qFilter, regex, offset.coerceAtLeast(0), size, sortObj, pageable)
            labelFilter != null -> downloadRepository.findByLabelAndDeletedFalse(labelFilter, pageable).content to
                downloadRepository.countByLabelAndDeletedFalse(labelFilter)
            else -> downloadRepository.findAllByDeletedFalse(pageable).content to downloadRepository.countByDeletedFalse()
        }
        // S10: 对最终 rows（含 regexPage 路径）批量取历史行填 readProgress。
        val progressByGid = historyRepository.findByGidIn(rows.map { it.gid })
            .associateBy({ it.gid }) { it.page }
        return DownloadListResponse(
            downloads = rows.map { it.toItem(progressByGid[it.gid] ?: 0) },
            labels = labels.map { DownloadLabel(it.id, it.label, it.time) },
            total = totalCount.toInt()
        )
    }

    /**
     * 关键词页：标题、日文标题、标签统一可搜（对齐 Android
     * DownloadListInfosExecutor.searchingInBackground 的 title-or-tag 语义）。
     *
     * 三条路径：
     * - 普通单词/短语（无命名空间、无双空格）→ SQL LIKE（含 simpleTags 列），
     *   分页/排序/计数全交给数据库。
     * - 带命名空间的 `female:futanari` 或多标签（双空格分隔，须全部命中）→
     *   SQLite 无法表达 namespace 相等，走内存谓词页。
     * - regex=true → q 按正则解释，SQLite 无 REGEXP，同样走内存谓词页
     *   （SQL 层仅按 label 轻量投影，匹配+排序在服务端完成）。
     *
     * @throws IllegalArgumentException 正则非法（控制器转 400）
     */
    private fun keywordPage(
        label: Int?,
        q: String,
        regex: Boolean,
        offset: Int,
        size: Int,
        sort: Sort,
        pageable: Pageable,
    ): Pair<List<DownloadInfoEntity>, Long> {
        val predicate = keywordPredicate(q, regex) ?: run {
            val like = escapeLike(q)
            return downloadRepository.searchDownloads(label, like, pageable).content to
                downloadRepository.countSearchDownloads(label, like)
        }
        val matched = downloadRepository.findTitlesByLabel(label)
            .filter(predicate)
            .sortedWith(comparatorOf(sort))
        val pageIds = matched.drop(offset).take(size).map { it.id }
        val entities = if (pageIds.isEmpty()) emptyList() else downloadRepository.findAllById(pageIds)
        val byId = entities.associateBy { it.id }
        return (pageIds.mapNotNull { byId[it] }) to matched.size.toLong()
    }

    /**
     * 关键词匹配 id 集（批量 all 模式用）。
     * @throws IllegalArgumentException 正则非法（控制器转 400）
     */
    private fun keywordMatchedIds(label: Int?, q: String, regex: Boolean): List<Long> {
        val predicate = keywordPredicate(q, regex) ?: return downloadRepository
            .findAllIdsBy(label, escapeLike(q), PageRequest.of(0, MAX_BATCH_IDS))
            .content
        return downloadRepository.findTitlesByLabel(label).filter(predicate).map { it.id }
    }

    /**
     * 关键词谓词：`null` 表示 SQL LIKE 足够（调用方走数据库）；
     * 非空表示需内存判定（正则 / 命名空间 / 多标签）。
     * @throws IllegalArgumentException 正则非法（控制器转 400）
     */
    private fun keywordPredicate(q: String, regex: Boolean): ((TitleProjection) -> Boolean)? {
        if (regex) {
            val matcher = try {
                Regex(q)
            } catch (e: Exception) {
                throw IllegalArgumentException("正则表达式无效: ${e.message}")
            }
            return { proj -> MATCH_FIELDS(proj).any { matcher.containsMatchIn(it) } }
        }
        val tokens = splitSearchTags(q)
        // 单个无命名空间词：SQL LIKE 的 %word% 与命名空间无关，语义与内存一致。
        if (tokens.size <= 1 && (tokens.firstOrNull()?.contains(':') != true)) return null
        return { proj -> tokens.all { token -> matchesKeyword(proj, token) } }
    }

    /** 双空格分隔的多标签（Android `splitSearchTags` 兼容：单空格属标签名的一部分）。 */
    private fun splitSearchTags(key: String): List<String> =
        key.trim().split(MULTI_TAG_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }

    /** 单词谓词：标题/日文标题包含，或命中某个标签。 */
    private fun matchesKeyword(proj: TitleProjection, token: String): Boolean {
        val needle = token.lowercase()
        return MATCH_FIELDS(proj).any { it.lowercase().contains(needle) } ||
            matchesTag(proj.simpleTags, needle)
    }

    /**
     * 单标签匹配（Android `matchSingleTag`）：`namespace:name` 要求命名空间相等、
     * name 包含；无冒号则只比 name（此时等价于 LIKE 的裸子串）。
     */
    private fun matchesTag(simpleTags: String?, needle: String): Boolean {
        if (simpleTags.isNullOrBlank()) return false
        val sep = needle.indexOf(':')
        val namespace = if (sep >= 0) needle.substring(0, sep) else null
        val name = if (sep >= 0) needle.substring(sep + 1) else needle
        if (name.isEmpty()) return false
        return simpleTags.split(',').any { raw ->
            val tag = raw.trim().lowercase()
            if (tag.isEmpty()) return@any false
            val i = tag.indexOf(':')
            val tagNamespace = if (i >= 0) tag.substring(0, i) else null
            val tagName = if (i >= 0) tag.substring(i + 1) else tag
            (namespace == null || namespace == tagNamespace) && tagName.contains(name)
        }
    }

    /** sort → 内存比较器（内存页排序，与 SQL 层 Sort 语义一致）。 */
    private fun comparatorOf(sort: Sort): Comparator<DownloadInfoRepository.TitleProjection> {
        val order = sort.getOrderFor("title") ?: sort.getOrderFor("time")
        val byTitle = order?.property == "title"
        val desc = order?.direction == Sort.Direction.DESC
        val cmp = if (byTitle) {
            Comparator.comparing<TitleProjection, String?> { it.title ?: "" }
        } else {
            Comparator.comparingLong<TitleProjection> { it.time }
        }
        // P0（2026-12-12）：末位 id 键做 tie-break（主键升序，不随 desc 翻转），
        // 与 sortOf 的 SQL 层排序同口径——同一 time/title 的多行不再依输入顺序。
        return (if (desc) cmp.reversed() else cmp).thenComparingLong { it.id }
    }

    /**
     * sort 参数 → Spring Data Sort；未知取值回落默认（time_desc）。
     *
     * P0（2026-12-12）：每个分支都追加 `id` 升序 tie-break。`time` 是毫秒墙钟，
     * 同一毫秒批量加入的多行取值相同；只按 time 排序时 SQLite 不保证并列行的
     * 次序，翻页会漂移（同一行重复/漏出）。`id` 是自增主键、必然唯一且单调，
     * 作为末位键即可给出确定顺序，time/title 的主语义不变。
     */
    private fun sortOf(sort: String): Sort {
        val byId = Sort.by(Sort.Direction.ASC, "id")
        return when (sort) {
            "time_asc" -> Sort.by(Sort.Direction.ASC, "time").and(byId)
            "title_asc" -> Sort.by(Sort.Direction.ASC, "title").and(byId)
            "title_desc" -> Sort.by(Sort.Direction.DESC, "title").and(byId)
            else -> Sort.by(Sort.Direction.DESC, "time").and(byId)
        }
    }

    /** LIKE 通配符转义（与 repository 查询的 ESCAPE '\' 配对）。 */
    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    fun getDownloadInfo(id: Long): DownloadItem? {
        // A7-2（D4）：墓碑行不作为详情/活动下载返回。
        return downloadRepository.findById(id).orElse(null)?.takeUnless { it.deleted }?.toItem()
    }

    // ── lifecycle ───────────────────────────────────────────────

    /**
     * A7-2 复活语义（对齐 addFavorite F3 与 SyncService.mergeDownload 的 incoming live
     * 复活分支）：撞墓碑行不拒绝而是复活——download 是同步软删实体，列表已隐藏墓碑，
     * 物理删时代「删了可重加」的能力必须保留；否则 Web 永远无法重新下载该 gid。
     * 磁盘文件已随删除清掉：done 清零、state 回到 0（待开始），total 保留元数据。
     * 活行仍拒绝（幂等防重复添加）。
     */
    fun addDownload(request: DownloadAddRequest): Boolean {
        // A7-3（P1-1）：List 化防同 gid 多行炸单实体派生查询；firstOrNull 与原
        // findByGid 等价（单行模型下语义不变，多行脏数据不再毒化请求）。
        val existing = downloadRepository.findAllByGid(request.gid).firstOrNull()
        // time 是业务时间字段（加入下载的时刻），保留墙钟；lastModified 是同步水位，
        // v4 起由服务器打戳（syncClock）。
        val now = System.currentTimeMillis()
        // 打码边界（2026-10-11 用户裁决）：打码开关只应影响**响应展示**，绝不让
        // 脱敏数据落库——打码期间客户端只持有 `#gid` 形态的序列号标题，与历史
        // 回写同口径拒收（置空；目录名随之回落纯 gid，不再产生 `gid-#gid` 目录）；
        // 真标题由下载管线解析详情页时回填（title 空/脱敏的行）。
        val safeTitle = request.title?.takeIf { !PrivacyMaskFilter.isMaskedTitle(it) }
        // 2026-08-30：目录命名对齐 Android——`{gid}-{title}`（人读可辨），
        // 标题缺席回落纯 gid（旧布局兼容）。
        val downloadPath = File(config.download.path, DownloadDirs.dirName(request.gid, safeTitle))
        downloadPath.mkdirs()

        val entity = when {
            existing == null -> DownloadInfoEntity().apply {
                gid = request.gid
                token = request.token
                title = safeTitle
                // request 只带得到 title/thumb（App 推送与手动添加同形）。其余元数据
                // 一律等首次下载解析详情页时回填（runDownload 的 needsMeta 分支），
                // 这里给的是「未知」而非「空串」，免得把 '' 当成已同步值。
                titleJpn = if (request.titleJpn.isNullOrBlank()) "" else request.titleJpn
                thumb = request.thumb
                category = request.category
                posted = request.posted
                uploader = request.uploader
                rating = request.rating
                state = 0
                total = 0
                done = 0
                label = request.label
                auto = request.auto ?: false
                downloadDir = downloadPath.absolutePath
                time = now
                // A7-1 stamping：新行当场落属主与同步水位（请求线程才有 SecurityContext，
                // username 只在写入口落；worker 后续只 bump lastModified）。
                username = usernameProvider.currentUsername()
                lastModified = stamp()
            }
            existing.deleted -> existing.apply {
                token = request.token
                title = safeTitle
                thumb = request.thumb
                label = request.label
                auto = request.auto ?: false
                state = 0
                total = 0
                done = 0
                error = null
                downloadDir = downloadPath.absolutePath
                time = now
                deleted = false
                if (username == null) username = usernameProvider.currentUsername()
                lastModified = stamp()
            }
            else -> return false
        }
        downloadRepository.save(entity)
        return true
    }

    fun startDownload(id: Long): Boolean = startDownloadInternal(id, forcedPriority = null, yieldResume = false)

    /**
     * [startDownload] 的实现体。
     *
     * @param forcedPriority 非空时覆盖 [queuePriority]，分配新入队序号：长画廊分片
     *   让出后的重入队用 [PRIORITY_NEW]，排到当前所有等待任务之后（续跑优先级 0
     *   会在单槽池里让 yielded 任务立刻又被选中，等待中的新行永远轮不到）。
     * @param yieldResume 让出重入队语义：会话过期/EH 暂不可达/队列拒绝时保留行的
     *   待跑态（state=1）并记日志，绝不置失败或排自动重试；行在让出后被暂停/取消/
     *   删除（state 不是 1/2 或已墓碑化）则直接跳过不拉起。
     */
    private fun startDownloadInternal(id: Long, forcedPriority: Int?, yieldResume: Boolean): Boolean {
        // Expired Gallery Site logins surface as a 401 before any download begins.
        sessionManager.requireValidSession()

        val entity = downloadRepository.findById(id).orElse(null) ?: return false
        // 活动态（1 待跑/2 下载中）仅在**确有存活任务**时拒绝——服务重启/进程
        // 崩溃后 DB 里残留的活动态行没有任何任务（僵尸行），若按状态一律拒绝，
        // 「开始」与「全部下载」对它们全是空操作，行永远卡在 Wait/Downloading
        // （历史遗留「状态重建卡住」的一半根因）。已结束但尚未自 map 摘除的
        // 任务（finished 已计数）不阻止重启——它的终态写已完成，新任务按断点
        // 续传语义重扫磁盘即可。
        val live = tasks[id]
        if ((entity.state == 1 || entity.state == 2) && live != null && live.finished.count > 0L) {
            return false
        }
        if (yieldResume && (entity.deleted || (entity.state != 1 && entity.state != 2))) {
            // 让出后的重入队是内部续跑：行在让出后被暂停(0)/取消(4)/删除则绝不再拉起。
            logger.info(
                "Yielded download resume skipped: id={} gid={} state={} deleted={}",
                id, entity.gid, entity.state, entity.deleted,
            )
            return false
        }
        // 任何一次新的开始（手动/续跑/自动重试/批量）都取代尚未触发的自动重试定时器。
        retryScheduleTokens.remove(id)

        // EH DOWN 熔断（docs/plan-2026-08-30-eh-circuit-breaker.md §3.2）：
        // 启动检查——DOWN 时直接置 FAILED（用户手动 start 可重试），绝不静默
        // 挂起在 pending/paused（pending 不自动重试会永远卡住）。
        if (availability.isBlocked()) {
            if (yieldResume) {
                // 让出不是失败：EH 暂不可达时保留行的待跑态（state=1），
                // 不写 FAILED、不排自动重试。
                logger.warn("Yielded download resume deferred: id={} gid={} EH unavailable", id, entity.gid)
                return false
            }
            // 封禁（有明确到期时刻）与站点熔断（冷却期、瞬态）都与普通 DOWN 分开：
            // 二者都不是用户操作的结果，行退回待跑（state=0）并写各自标记，安排
            // 到期自动续跑。站点熔断不是旧「普通 DOWN 由用户手动重试」语义：冷却
            // 到期后半开探测成功即解除，定时器自动接回标记行续跑；普通 DOWN 维持
            // 旧语义（转 FAILED，由用户手动重试），避免永久挂起。
            val banned = availability.bannedUntilMs() > System.currentTimeMillis()
            val siteDown = availability.isSiteDown()
            logger.warn("Download start blocked for gid={}: EH unavailable (banned={}, siteDown={})", entity.gid, banned, siteDown)
            updateEntity(id) {
                it.state = if (banned || siteDown) 0 else 4
                it.error = when {
                    banned -> ERROR_BANNED
                    siteDown -> ERROR_SITE_DOWN
                    else -> "EH_UNAVAILABLE: EH 平台当前不可达"
                }
            }
            if (banned) scheduleResumeAfterBan()
            if (siteDown && !banned) scheduleResumeAfterSiteDown()
            return false
        }

        // Rows migrated from another host carry the old machine's absolute
        // paths; resolve against the current root and write the usable path
        // back so the row self-heals on every (re)start. 解析结果不存在但磁盘
        // 上有该 gid 的既有目录（`{gid}-{title}`：App 推送行 downloadDir 为空、
        // 旧机器路径失效）→ 采用既有目录：续传进原目录，而不是另建裸 `<gid>`
        // 目录把整套内容重复下载一遍。
        // 带 title 解析：DownloadDirs.resolve 会丢弃超长（>255 UTF-8 字节）的旧
        // downloadDir，按新 dirName 的截断 `{gid}-{title}` 重建，与 addDownload/
        // poolFile 的目录口径一致；不带 title 会落回裸 `<gid>`，旧超长行就换了布局。
        // 打码标题（存量 `#gid` 行）按无标题处理（与 addDownload 同一口径），避免
        // 生成 `gid-#gid` 目录。
        val resolvableTitle = entity.title?.takeIf { !PrivacyMaskFilter.isMaskedTitle(it) }
        var downloadDir = DownloadDirs.resolve(config.download.path, entity.gid, entity.downloadDir, resolvableTitle)
        if (!downloadDir.isDirectory) {
            DownloadDirs.findExisting(config.download.path, entity.gid)?.let { downloadDir = it }
        }
        // 优先级必须按「入队前」的行算：下面的状态写会把 error 清空，续跑/缺口
        // 标记（done>0 / Download incomplete / banned）会丢失。让出重入队例外：
        // forcedPriority 覆盖为 PRIORITY_NEW（+ 新序号）排到所有等待者之后。
        val priority = forcedPriority ?: queuePriority(entity)
        // 入队即把订阅缓存里已知的元数据带进下载行（排队/失败行不再长期 category=0）。
        // 只读本地 subscription_meta、不发网络；查询失败或无缓存均不影响入队。
        val subMeta = if (subscriptionMetaRepository != null && needsSubscriptionMeta(entity)) {
            runCatching { subscriptionMetaRepository?.findByGid(entity.gid) }.getOrNull()
        } else {
            null
        }
        if (yieldResume) {
            // 让出后行可能已被并发暂停(0)/取消(4)/删除：条件写，状态已变则跳过整次保存。
            updateEntity(id, skipIf = { e -> e.state != 1 && e.state != 2 }) {
                it.state = 1
                it.error = null
                if (it.downloadDir != downloadDir.path) it.downloadDir = downloadDir.path
                if (subMeta != null) applySubscriptionMeta(it, subMeta)
            }
        } else {
            updateEntity(id) {
                it.state = 1
                it.error = null
                if (it.downloadDir != downloadDir.path) it.downloadDir = downloadDir.path
                if (subMeta != null) applySubscriptionMeta(it, subMeta)
            }
        }

        val task = DownloadTask(
            id = entity.id,
            gid = entity.gid,
            token = entity.token,
            downloadDir = downloadDir.path,
            label = entity.label,
            maxConcurrentImages = config.download.maxConcurrentImages.coerceAtLeast(1)
        )
        tasks[id] = task
        try {
            val sequence = enqueueSequence.incrementAndGet()
            workerPool.execute(GalleryTask(id, priority, sequence) { executeDownload(task) })
        } catch (e: RejectedExecutionException) {
            tasks.remove(id, task)
            if (yieldResume) {
                // 让出重入队被拒（关停中）：行保持待跑态，不写 FAILED。
                logger.warn("Yielded download id={} left queued: worker pool rejected the task", id)
                return false
            }
            updateEntity(id) {
                it.state = 4
                it.error = "Download queue rejected the task"
            }
            return false
        }
        return true
    }

    private fun needsSubscriptionMeta(e: DownloadInfoEntity): Boolean =
        e.category == 0 || e.title.isNullOrBlank() || e.titleJpn.isNullOrBlank() ||
            e.thumb.isNullOrBlank() || e.uploader.isNullOrBlank() || e.posted.isNullOrBlank() ||
            e.simpleLanguage.isNullOrBlank() || e.simpleTags.isNullOrBlank() ||
            e.pages <= 0 || e.rating == 0f || e.token.isNullOrBlank()

    /**
     * 入队即用订阅缓存 [meta] 补齐下载行缺失元数据：只补空位/0，不覆盖已有真值；
     * 标题遵守打码不落库口径。下载详情页回填（runDownload 的 needsMeta 分支）
     * 仍是更权威的全量来源，这里只保证排队/失败行在排查整理时已有分类等信息。
     */
    private fun applySubscriptionMeta(target: DownloadInfoEntity, meta: SubscriptionMetaEntity) {
        meta.token?.takeIf { it.isNotBlank() }?.let { if (target.token.isNullOrBlank()) target.token = it }
        meta.title?.takeIf { it.isNotBlank() && !PrivacyMaskFilter.isMaskedTitle(it) }?.let { t ->
            if (target.title.isNullOrBlank() || PrivacyMaskFilter.isMaskedTitle(target.title)) target.title = t
        }
        meta.titleJpn?.takeIf { it.isNotBlank() }?.let { if (target.titleJpn.isNullOrBlank()) target.titleJpn = it }
        meta.thumb?.takeIf { it.isNotBlank() }?.let { if (target.thumb.isNullOrBlank()) target.thumb = it }
        meta.uploader?.takeIf { it.isNotBlank() }?.let { if (target.uploader.isNullOrBlank()) target.uploader = it }
        meta.posted?.takeIf { it.isNotBlank() }?.let { if (target.posted.isNullOrBlank()) target.posted = it }
        meta.simpleLanguage?.takeIf { it.isNotBlank() }?.let { if (target.simpleLanguage.isNullOrBlank()) target.simpleLanguage = it }
        meta.simpleTags?.takeIf { it.isNotBlank() }?.let { if (target.simpleTags.isNullOrBlank()) target.simpleTags = it }
        if (target.category == 0 && meta.category != 0) target.category = meta.category
        if (target.rating == 0f && meta.rating != 0f) target.rating = meta.rating
        if (target.pages <= 0 && meta.pages > 0) target.pages = meta.pages
    }

    fun pauseDownload(id: Long): Boolean {
        val entity = downloadRepository.findById(id).orElse(null) ?: return false
        if (entity.state == 0) return false

        // Cooperative stop: the worker checks the flag between page downloads
        // and stops writing; the row transitions to state 0 (WAIT/paused).
        // P-S8 批量：暂停态写包进 flush 锁——在途批量 flush（加载的是暂停前状态）
        // 先完成，暂停写随后落地，行状态绝不被旧进度帧复活。
        // P2-2（二期 Wave 2 E2E）：锁内**先 flush 再写 state=0**——drain 守卫跳过
        // 暂停(0)行，若不先落库，pending 的最新 done 帧会滞留内存（行 done 停在
        // 旧值，暂停瞬间进度丢失）；先 flush（此刻行状态仍是 1/2，合法写 done）
        // 再写暂停态，行 done 反映暂停瞬间的真实进度，且该 id 再无 pending 残帧。
        tasks[id]?.requestStop()
        progressPersister.locked {
            progressPersister.flush(id)
            updateEntity(id) { it.state = 0 }
        }
        return true
    }

    fun cancelDownload(id: Long): Boolean {
        val entity = downloadRepository.findById(id).orElse(null) ?: return false
        val task = tasks[id]
        task?.requestStop()
        // Wait for the worker to exit before marking the row cancelled so a
        // late worker save cannot resurrect it as finished.
        task?.awaitFinished(90_000)
        // P-S8 批量：worker 已退出，先强制 flush 待写进度再写终态（取消的 done
        // 必须是最后上报值，flush 后该 id 再无批量写、终态写无竞争）。
        progressPersister.flush(id)
        if (downloadRepository.existsById(id)) {
            updateEntity(id) {
                it.state = 4
                it.error = ERROR_CANCELLED
            }
        }
        tasks.remove(id)
        clearRetryState(id)
        downloadDirIndex.invalidate(entity.gid)
        return true
    }

    /**
     * A7-2：删除下载 = 磁盘内容目录移交回收站（v4/WP3：{dataDir}/trash/，7 天内可恢复），
     * DB 行墓碑化（deleted=true + lastModified bump）——行保留让删除经增量 pull 传播给
     * App；物理删会让删除永不传播（§1.1），且 App 下次 push 同 gid 时 union-merge 静默重建。
     * cancelDownload 的终态写不复活墓碑（updateEntity 跳墓碑行已覆盖）。
     *
     * v4 事务化（@Transactional）：目录移动走 DownloadTombstonedEvent 的 AFTER_COMMIT 监听
     * （TrashMoveHandler）——行墓碑化未提交前绝不移动文件，事务回滚时目录原样保留。
     * 该方法内自调（deleteDownloads 批量路径）不经过代理、无事务，监听器 fallbackExecution
     * 立即执行，行为等价「提交后」。
     */
    @Transactional
    fun deleteDownload(id: Long): Boolean {
        val entity = downloadRepository.findById(id).orElse(null) ?: return false
        val task = tasks[id]
        task?.requestStop()
        task?.awaitFinished(90_000)
        // v4（WP3）：内容目录不在此处物理删除——发布墓碑事件，由 TrashMoveHandler 在
        // 事务提交后移入回收站（跨机器迁移行由 handler 经 DownloadDirs.resolve 归一）。
        eventPublisher.publishEvent(DownloadTombstonedEvent(entity.gid, entity.downloadDir))
        // P-S8 批量：墓碑化前丢弃待写进度（行将删除，进度无意义；批量守卫本也
        // 跳过墓碑，这里只是把内存累计一并清掉）。
        progressPersister.discard(id)
        if (downloadRepository.existsById(id)) {
            entity.deleted = true
            entity.lastModified = stamp()
            if (entity.username == null) entity.username = usernameProvider.currentUsername()
            downloadRepository.save(entity)
        }
        tasks.remove(id)
        clearRetryState(id)
        downloadDirIndex.invalidate(entity.gid)
        return true
    }

    fun startAllDownloads() {
        val waiting = downloadRepository.findByStateAndDeletedFalse(0)
        waiting.forEach { startDownload(it.id) }
    }

    /**
     * 启动恢复：把数据库里停在「排队(1)/下载中(2)」、但内存里已没有对应任务的
     * 孤儿行重新入队。
     *
     * 为什么需要：worker 队列只在内存里，部署/重启后队列随进程消失，行却仍停在
     * state=1。线上实测每次部署都会留下 8 条这样的僵尸行——日志毫无动静、行永远
     * 停在 Wait，只能人工点「全部下载」才动。这些行本来就是「等待执行」的语义，
     * 启动时重建队列是唯一正确的收敛方向。
     *
     * 边界：
     * - 只处理 1/2。state=0 是用户主动暂停，启动不能擅自续跑。
     * - state=2（崩溃/重启时正在下）重置为 1 后按断点续传语义续跑；已有页会被跳过。
     * - EH 判定 DOWN 时整体跳过：`startDownload` 对 DOWN 会直接置 FAILED，批量把
     *   排队的行判死比让它们继续排队更糟（用户手动 probe 恢复后再开始即可）。
      * - 登录过期时中止并保留剩余排队行：这不是任务本身的问题，恢复登录后一条
      *   「全部下载」即可接上，不该把行标成失败。
     * - P0-2（2026-12-26）：每轮只重新入队排序后前 [RECOVERY_BATCH_LIMIT] 行，
     *   超出的行保持原态（不修改、不入队）；已处理行完成或失败离开孤儿集合后，
     *   下一批在下一轮自然浮现——防止 11k 行积压对死站点每次启动无限全量空转。
      *
      * @return 实际重新入队的行数（测试与日志断言用）
      */
    fun recoverOrphanedDownloads(): Int {
        if (availability.isBlocked()) {
            logger.warn("启动恢复跳过：EH 当前不可达，保留排队行等待手动恢复")
            // 封禁型/熔断型不可达都排定到期续跑，否则服务重启后没人再触发这批排队行。
            if (availability.bannedUntilMs() > System.currentTimeMillis()) {
                scheduleResumeAfterBan()
            } else if (availability.isSiteDown()) {
                scheduleResumeAfterSiteDown()
            }
            return 0
        }
        // A7-2：仅存活行；墓碑行不参与恢复。
        val orphans = downloadRepository.findByStateAndDeletedFalse(1) +
            downloadRepository.findByStateAndDeletedFalse(2) +
            // state=0 通常是用户主动暂停（不能自动续）；例外是系统触发的暂停：
            // 下载期封禁（ERROR_BANNED）、服务优雅关停中断（ERROR_SHUTDOWN_PAUSED）
            // 与 P0-1 后续的站点熔断门控（ERROR_SITE_DOWN_PREFIX）——都不是用户操作，
            // 重启后必须自动接回，否则在跑画廊会停在普通暂停态。
            downloadRepository.findByStateAndDeletedFalse(0)
                .filter {
                    val e = it.error.orEmpty()
                    e.contains("banned", ignoreCase = true) || e.contains(ERROR_SHUTDOWN_PAUSED) ||
                        e.startsWith(ERROR_SITE_DOWN_PREFIX)
                } +
            downloadRepository.findByStateAndDeletedFalse(4)
                .filter {
                    it.error?.contains("banned", ignoreCase = true) == true ||
                        // 「下载不完整」的失败行：重试计数仅内存，重启后本来就要给一次
                        // 重新计数的机会；不重新入队的话自动重试定时器随进程丢失，
                        // 这些优先续跑行会永远停在 state=4（9097/9223/9224 类）。
                        it.error?.startsWith(ERROR_INCOMPLETE_PREFIX) == true ||
                        // 「页数抓取失败」孤儿行：封禁窗口/上游瞬时故障导致页数抓取
                        // 失败（12-20 的 6055/8794/8996 类），进程内没有任何重试定时器，
                        // 旧口径下永远停在 state=4。启动时重新入队，由 runDownload
                        // 重试抓页数——成功则进入下载阶段；再失败则落回同前缀 state=4，
                        // 等下次重启或封禁解除后的自动续跑。
                        it.error?.startsWith(ERROR_PAGE_COUNT_PREFIX) == true
                }
        if (orphans.isEmpty()) return 0
        // 先按优先级排再逐条入队：workerPool 的前 corePoolSize 个任务由 execute
        // 直接交给新建的核心线程（不经优先队列），若按原始顺序（state=1 长队在前）
        // 提交，重启后最先开跑的反而是新行。
        // P0-2：同优先级层内改为「剩余页数（total-done）升序 → gid 升序」——
        // 确定性排序（不再依赖仓库返回顺序），且最接近完成的行先做；做完这批，
        // 下一批在同层内自然浮现。
        val ordered = orphans.sortedWith(
            compareBy<DownloadInfoEntity>(
                { queuePriority(it) },
                { (it.total - it.done).coerceAtLeast(0) },
                { it.gid },
            )
        )
        // P0-2：每轮只重新入队排序后前 RECOVERY_BATCH_LIMIT 行；超出的行保持
        // 原态（不修改、不入队），防止 11k 行积压对死站点无限空转。
        val batch = ordered.take(RECOVERY_BATCH_LIMIT)
        var resumed = 0
        for (row in batch) {
            // 已有内存任务的行走正常队列，不重复入队（并发调用/重启后二次触发时）。
            if (tasks.containsKey(row.id)) continue
            try {
                if (row.state == 2) {
                    updateEntity(row.id) { it.state = 1 }
                }
                if (startDownload(row.id)) resumed++
            } catch (e: SiteSessionExpiredException) {
                logger.warn(
                    "启动恢复中止：站点登录已过期，{} 条排队行保留待恢复登录后手动开始",
                    orphans.size - resumed
                )
                break
            } catch (e: Exception) {
                logger.warn("启动恢复单行失败 id={} gid={}: {}", row.id, row.gid, e.message)
            }
        }
        logger.info("启动恢复：孤儿排队行 {}/{} 已重新入队", resumed, orphans.size)
        if (batch.size < ordered.size) {
            logger.info(
                "启动恢复：本轮限量 {} 行，其余 {} 行保持原态待下轮（剩余页数升序→gid 升序）",
                RECOVERY_BATCH_LIMIT, ordered.size - batch.size,
            )
        }
        return resumed
    }

    /**
     * 应用就绪后延迟触发 [recoverOrphanedDownloads]。
     *
     * 为什么延迟而不是在 Bean 初始化时做：启动早期 SQLite 写锁还被 TOFU 回填/
     * 目录索引/配置回喂占着（历史 BUSY_SNAPSHOT 的教训），此刻批量写 row 状态
     * 会互相打架；等就绪事件后再给几秒，让这些一次性启动写先落地。
     */
    @EventListener(ApplicationReadyEvent::class)
    fun onApplicationReady() {
        try {
            delayedScheduler.schedule({
                try {
                    recoverOrphanedDownloads()
                } catch (e: Exception) {
                    logger.warn("启动恢复执行失败: {}", e.message, e)
                }
            }, STARTUP_RECOVERY_DELAY_MS, TimeUnit.MILLISECONDS)
            // P2-1：每 60s 刷新失败日志聚合器——对有计数的 key 各产出一条汇总
            // WARN 并清零计数，同时移除 5 分钟无新失败的 key（规则见
            // [DownloadAnomalyAggregator]）。
            delayedScheduler.scheduleWithFixedDelay({
                try {
                    for (line in anomalyAggregator.flush()) {
                        logger.warn(line)
                    }
                } catch (e: Exception) {
                    logger.warn("失败日志聚合刷新失败: {}", e.message)
                }
            }, DownloadAnomalyAggregator.FLUSH_INTERVAL_SECONDS,
                DownloadAnomalyAggregator.FLUSH_INTERVAL_SECONDS, TimeUnit.SECONDS)
        } catch (e: RejectedExecutionException) {
            // 关停过程中收到就绪事件（测试上下文/极端时序）：不恢复/不刷新即可，无需报错。
            logger.debug("启动恢复/聚合刷新未能排定: {}", e.message)
        }
    }

    /**
     * 2026-08-30（用户裁决）：「全部下载」——无视现有状态（含已完成 3 / 失败 4 /
     * 暂停 0）全部重新开始；磁盘上有完整页面文件的行直接标记完成并跳过
     * （state=3, done=total, 零网络），缺失/损坏行走正常下载管线补下。
     *
     * 2026-10-11 增补（线上实例「状态重建卡住」的完整反演）：App 同步行不带
     * 页数（total=0），旧逻辑对 total<=0 一律判「未决」→ 全部行走下载管线
     * 重新排队——一次点击把 8700+ 行扔进 worker 队列逐个回源取页数，请求线程
     * 自身也要在 8700 行的磁盘扫描/建表/落库上磨几分钟（实测 394s、准备对
     * 8700 个画廊发起网络请求）。现在 total 未决的行以**磁盘为权威封存**：
     * 索引页数（内存查表，零磁盘 IO）优先，索引未覆盖再直接列目录；磁盘有
     * 内容的行落 total=done=磁盘页数、state=3（内容已在盘上就是「下载完成」
     * ——用户对「状态重建」的期待；缺页由阅读路径的按需回源兜底），磁盘无
     * 内容的行才真正走下载管线。App 恢复推送后其权威状态经 union-merge 覆盖
     * 本封存（封存只动 mutable 字段，不碰墓碑语义）。
     *
     * 另：写入带差分短路（状态与目标一致时零落库）——重复点击「全部下载」
     * 不再对 8800 行各写一次，也避开启动期 TOFU 回填的 SQLITE_BUSY_SNAPSHOT
     * 写争用放大。
     */
    fun restartAllDownloads(): Int {
        // 2026-08-31：点击「全部下载」刷新导目录索引——用户复制/上传缓存后无需
        // 重启，随后读取/服务路径即读到刚落盘的文件。
        // 2026-10-11：改为**后台异步**重建。原先的同步全量 walk（9327 目录/
        // 64 万文件，实测 9.5s 起、冷盘分钟级）在请求线程上执行，前端 await
        // 该 POST 且无任何忙态反馈——用户观感即「全部下载卡住」。本方法的磁盘
        // 校验直接列目录/查索引、不依赖这次调度，异步不影响其正确性；索引早
        // 一轮晚一轮只影响读取/服务路径的缓存新鲜度。
        // 索引刷新是只读感知；**不**为磁盘-only 目录建 DB 行（数据库是行数据
        // 的权威，只能由 App 推送/WebUI 添加/导入 .db 产生，磁盘文件夹不得
        // 反向写库——2026-08-31 用户裁决）。total 未决行的封存只更新既有行。
        downloadDirIndex.refreshAsync()
        // 磁盘目录映射一次建表（gid → 既有目录）：行 downloadDir 为空/失效时
        // 校验按映射找回 `{gid}-{title}` 目录——否则 292MB/1984 页已落盘的行
        // 永远校验不过、且重启被状态守卫拒绝，卡死在 Wait（2026-10-11 线上实例）。
        val diskDirs = DownloadDirs.listOurDirs(config.download.path)
        var restarted = 0
        var skippedVerified = 0
        var sealedFromDisk = 0
        // A7-2（D6）：「全部下载」遍历仅存活行，墓碑不参与重启/完成化。
        downloadRepository.findAllByDeletedFalseOrderById().forEach { entity ->
            val total = entity.total
            if (total > 0 &&
                isVerifiedOnDisk(entity.gid, entity.downloadDir, total, diskDirs[entity.gid])
            ) {
                // 差分短路：已是目标态的行零落库（8800 行全量写会与启动期
                // TOFU 回填争 SQLite 写锁，放大 BUSY_SNAPSHOT）。
                if (entity.state != 3 || entity.done != total || entity.error != null) {
                    updateEntity(entity.id) {
                        it.state = 3
                        it.done = total
                        it.error = null
                    }
                }
                skippedVerified++
                return@forEach
            }
            if (total <= 0) {
                // total 未决（App 同步行）：磁盘有内容即封存，零网络。
                val diskPages = diskPageCount(entity.gid, diskDirs[entity.gid])
                if (diskPages > 0) {
                    if (entity.state != 3 || entity.total != diskPages ||
                        entity.done != diskPages || entity.error != null
                    ) {
                        updateEntity(entity.id) {
                            it.state = 3
                            it.total = diskPages
                            it.done = diskPages
                            it.error = null
                        }
                    }
                    sealedFromDisk++
                    return@forEach
                }
            }
            // 磁盘无内容，或 total 已知但校验未过（真实缺页/损坏）：正常管线补下。
            if (startDownload(entity.id)) restarted++
        }
        logger.info(
            "restartAllDownloads: restarted={}, skippedVerified={}, sealedFromDisk={}",
            restarted, skippedVerified, sealedFromDisk
        )
        return restarted
    }

    /**
     * 磁盘校验：目录存在且 `%04d.*` 文件数 >= total（total<=0 视为未决，不判定完成）。
     *
     * [fallbackDir]：行自身路径解析不到目录时的磁盘既有目录（gid 映射/索引）——
     * App 推送行 downloadDir 为空、旧机器绝对路径失效等形态下，内容目录以
     * `{gid}-{title}` 命名在盘上，不回落就永远校验不过。
     */
    private fun isVerifiedOnDisk(
        gid: Long,
        storedDir: String?,
        total: Int,
        fallbackDir: File? = null,
    ): Boolean {
        if (total <= 0) return false
        val resolved = DownloadDirs.resolve(config.download.path, gid, storedDir)
        val dir = when {
            resolved.isDirectory -> resolved
            fallbackDir?.isDirectory == true -> fallbackDir
            else -> return false
        }
        return countPageFiles(dir) >= total
    }

    /**
     * 磁盘页数（封存口径）：索引页数（内存查表；索引每 30s 至多一次根指纹
     * 检查）优先，索引无条目时对该 gid 的磁盘目录直接列一次。
     */
    private fun diskPageCount(gid: Long, fallbackDir: File?): Int {
        val indexed = downloadDirIndex.pageCount(gid)
        if (indexed > 0) return indexed
        return fallbackDir?.let { countPageFiles(it) } ?: 0
    }

    /** 目录内 `%04d.*` 非空页文件计数（索引未覆盖时的直读口径，与 isVerifiedOnDisk 同式）。 */
    private fun countPageFiles(dir: File): Int {
        if (!dir.isDirectory) return 0
        return dir.listFiles { f -> f.isFile && f.name.matches(VERIFY_PAGE_NAME) }
            ?.count { it.length() > 0 } ?: 0
    }

    /**
     * 目录一次扫描 → 已有非空页号集合（任意白名单扩展名，与索引口径同源）。
     * 断点续传快路径专用：原子写的 temp（`.{name}.{uuid}.tmp`，点前缀）
     * 不匹配 [POOL_PAGE_NAME]，不会被误判为已有页。
     */
    private fun collectExistingPages(dir: File): Set<Int> =
        dir.listFiles()
            ?.mapNotNull { f ->
                if (!f.isFile || f.length() <= 0L) return@mapNotNull null
                POOL_PAGE_NAME.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()
            }
            ?.toSet()
            .orEmpty()

    /**
     * 阅读命中存储池推送文件后的「完成化」（需求 1）：下载行存在、当前非完成态、
     * 且磁盘校验（%04d.* 文件数 == total）通过 → 置 3（已完成）。
     * 调用点：ImageProxyController.servePushedPage（阅读器读到推送文件即标记）。
     */
    fun completeIfVerified(gid: Long) {
        // A7-2（D9）：墓碑行不做磁盘校验「完成化」（复活表象）。
        // A7-3（P1-1）：查找 List 化（firstOrNull 等价，多行脏数据不再毒化请求）。
        val entity = downloadRepository.findAllByGid(gid).firstOrNull()?.takeUnless { it.deleted } ?: return
        if (entity.state == 3) return
        val total = entity.total
        if (total <= 0) return
        // 单行路径用索引做目录回落（索引启动即载入，逐目录扫描交给巡检/TTL 维护），
        // 与 restartAllDownloads 的 gid 映射同语义：downloadDir 为空/失效而内容
        // 目录以 `{gid}-{title}` 在盘上时不漏判完成化。
        if (isVerifiedOnDisk(gid, entity.downloadDir, total, downloadDirIndex.dirFor(gid))) {
            // P-S8 批量：完成化前强制 flush 对应任务的待写进度（完成化是终态写，
            // flush 后该 id 的内存累计清空，后续再无旧帧可写）。
            progressPersister.flush(entity.id)
            updateEntity(entity.id) {
                it.state = 3
                it.done = total
                it.error = null
            }
            downloadDirIndex.invalidate(gid)
            logger.info("Download gid={} marked complete after disk verification", gid)
        }
    }

    fun pauseAllDownloads() {
        // A7-2（D7）：仅存活行。
        val active = downloadRepository.findByStateAndDeletedFalse(1) + downloadRepository.findByStateAndDeletedFalse(2)
        active.forEach { pauseDownload(it.id) }
    }

    // ── 批量操作（Android 多选模式 Start/Stop/Delete/Move 的 WebUI 对等物）──
    // all=true 时忽略 ids，按 (label, q) 过滤条件在服务端解析全集（跨页全选）。

    /** 批量开始：返回成功开始的数量。 */
    fun startDownloads(ids: List<Long>?, all: Boolean, label: Int?, q: String?, regex: Boolean): Int {
        var started = 0
        resolveBatchIds(ids, all, label, q, regex).forEach { if (startDownload(it)) started++ }
        return started
    }

    /** 批量停止（暂停）：返回成功暂停的数量。 */
    fun pauseDownloads(ids: List<Long>?, all: Boolean, label: Int?, q: String?, regex: Boolean): Int {
        var paused = 0
        resolveBatchIds(ids, all, label, q, regex).forEach { if (pauseDownload(it)) paused++ }
        return paused
    }

    /** 批量删除：返回已删除的数量（含下载目录文件）。 */
    fun deleteDownloads(ids: List<Long>?, all: Boolean, label: Int?, q: String?, regex: Boolean): Int {
        var removed = 0
        resolveBatchIds(ids, all, label, q, regex).forEach { if (deleteDownload(it)) removed++ }
        return removed
    }

    /** 批量移动标签：labelId=0 表示移回默认标签；返回成功更新的数量。 */
    fun moveDownloads(ids: List<Long>?, all: Boolean, label: Int?, q: String?, regex: Boolean, labelId: Int): Int {
        if (labelId != 0 && !labelRepository.existsById(labelId.toLong())) return 0
        var moved = 0
        resolveBatchIds(ids, all, label, q, regex).forEach { id ->
            updateEntity(id) { it.label = labelId }
            moved++
        }
        return moved
    }

    /**
     * 批量目标解析：all=true → 按 (label, q[, regex]) 过滤全集取 id
     * （LIKE 走 SQL 投影；regex 走内存匹配投影），否则直接用 ids。
     */
    private fun resolveBatchIds(ids: List<Long>?, all: Boolean, label: Int?, q: String?, regex: Boolean): List<Long> {
        if (!all) return ids.orEmpty()
        val labelFilter = label?.takeIf { it != 0 }
        val qFilter = q?.takeIf { it.isNotBlank() }
        return if (qFilter != null) {
            keywordMatchedIds(labelFilter, qFilter, regex)
        } else {
            downloadRepository
                .findAllIdsBy(labelFilter, null, PageRequest.of(0, MAX_BATCH_IDS))
                .content
        }
    }

    // ── labels ──────────────────────────────────────────────────

    fun createLabel(label: String): Boolean {
        val existing = labelRepository.findByLabel(label)
        // A7-2：同名墓碑标签复活（downloadLabel 按 label 名联合合并且 findByLabel
        // 是单实体查询——墓碑旁再插同名行会让 mergeDownloadLabel 命中两行直接抛
        // IncorrectResultSizeDataAccessException）；活行仍拒绝。
        if (existing != null && !existing.deleted) return false
        // time 是业务时间字段，保留墙钟；lastModified 是同步水位（v4 服务器打戳）。
        val now = System.currentTimeMillis()
        val entity = if (existing != null) {
            existing.apply {
                deleted = false
                lastModified = stamp()
                if (username == null) username = usernameProvider.currentUsername()
            }
        } else {
            DownloadLabelEntity().apply {
                this.label = label
                time = now
                // A7-1 stamping：新行当场落属主与同步水位。
                username = usernameProvider.currentUsername()
                lastModified = stamp()
            }
        }
        labelRepository.save(entity)
        return true
    }

    /** A7-2（D12）：删除标签 = 墓碑化（downloadLabel 是同步软删实体，物理删不传播且会被 push 重建）。 */
    fun deleteLabel(id: Long): Boolean {
        val row = labelRepository.findById(id).orElse(null) ?: return false
        if (row.deleted) return true
        row.deleted = true
        row.lastModified = stamp()
        if (row.username == null) row.username = usernameProvider.currentUsername()
        labelRepository.save(row)
        return true
    }

    // ── filter slots（筛选槽位：命名正则预设，serverConfig KV 持久化）──

    /**
     * 读取筛选槽位：JSON 解析容错——未配置或内容损坏一律返回空数组，
     * 绝不因坏数据让 GET 500。
     */
    fun getFilterSlots(): List<FilterSlotDto> {
        val raw = serverConfigService.get(KEY_FILTER_SLOTS)
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            mapper.readValue(raw, object : TypeReference<List<FilterSlotDto>>() {})
        } catch (e: Exception) {
            logger.warn("Corrupt filter slots config ignored: {}", e.message)
            emptyList()
        }
    }

    /**
     * 整体替换筛选槽位：逐槽位校验 → 序列化为 JSON → set 持久化（随备份导出）→
     * 返回规范化后的结果（name 去首尾空白）。
     * @throws IllegalArgumentException 任一校验失败（控制器转 400 VALIDATION_ERROR）
     */
    fun putFilterSlots(slots: List<FilterSlotDto>): List<FilterSlotDto> {
        if (slots.size > MAX_FILTER_SLOTS) {
            throw IllegalArgumentException("at most 20 filter slots")
        }
        slots.forEach { slot ->
            val name = slot.name.trim()
            if (name.isEmpty()) throw IllegalArgumentException("slot name must not be blank")
            if (name.length > MAX_SLOT_NAME_LENGTH) {
                throw IllegalArgumentException("slot name must be at most 32 characters")
            }
            if (slot.pattern.isBlank()) throw IllegalArgumentException("slot pattern must not be blank")
            if (slot.pattern.length > MAX_SLOT_PATTERN_LENGTH) {
                throw IllegalArgumentException("slot pattern must be at most 256 characters")
            }
            try {
                Pattern.compile(slot.pattern)
            } catch (e: PatternSyntaxException) {
                throw IllegalArgumentException("invalid regex: ${e.message}")
            }
        }
        val normalized = slots.map { it.copy(name = it.name.trim()) }
        serverConfigService.set(KEY_FILTER_SLOTS, mapper.writeValueAsString(normalized))
        return normalized
    }

    // ── stats ───────────────────────────────────────────────────

    fun getActiveDownloadCount(): Int = tasks.size

    fun getCompletedDownloadCount(): Long = downloadRepository.countByStateAndDeletedFalse(3)

    fun getFailedDownloadCount(): Long = downloadRepository.countByStateAndDeletedFalse(4)

    fun getActiveDownloads(): List<DownloadItem> {
        return tasks.keys.mapNotNull { id ->
            getDownloadInfo(id)
        }
    }

    // ── worker ──────────────────────────────────────────────────

    /** 该任务仍是 tasks 里登记的当前任务（未被同 id 的新任务、取消或删除取代）。 */
    private fun isCurrentTask(task: DownloadTask): Boolean = tasks[task.id] === task

    private fun executeDownload(task: DownloadTask) {
        if (!isCurrentTask(task)) {
            // 排队项已被同 id 的新任务取代，或行已取消/删除（tasks 已摘除）：旧任务
            // 不得再碰行状态（否则会把新任务的下载中/已完成覆写回暂停或失败）。
            logger.info("Download task superseded before start: id={} gid={}", task.id, task.gid)
            task.pageExecutor.shutdown()
            task.finished.countDown()
            return
        }
        var yieldedForRequeue = false
        try {
            yieldedForRequeue = runDownload(task)
        } catch (e: Exception) {
            if (!isCurrentTask(task)) {
                logger.info("Superseded download task failed; skipping terminal state id={}: {}", task.id, e.message)
            } else {
                logger.error("Download failed for gid=${task.gid}", e)
                // P-S8 批量：异常兜底终态写前强制 flush 待写进度。
                progressPersister.flush(task.id)
                if (task.banDetected.get() || availability.onDownloadBan(e.message) || isBanActive()) {
                    // EH IP 封禁不是用户/文件错误：退回待跑，封禁到期自动续跑，
                    // 避免整批下载行被永久标红（旧行为：state=4 只能手动重试）。
                    updateEntity(task.id) {
                        it.state = 0
                        it.error = ERROR_BANNED
                    }
                    val done = downloadRepository.findById(task.id).map { it.done }.orElse(0)
                    publishProgress(task, 0, done, 0)
                    scheduleResumeAfterBan()
                } else if (task.shutdownRequested.get()) {
                    // 关停中断逃逸到兜底异常（如 sleep/IO 中断）：按关停暂停落标记而非失败，
                    // 重启由启动恢复自动续跑，不能写成 state=4 导致恢复筛选漏掉。
                    progressPersister.flush(task.id)
                    updateEntity(task.id) {
                        it.state = 0
                        it.error = ERROR_SHUTDOWN_PAUSED
                    }
                    val done = downloadRepository.findById(task.id).map { it.done }.orElse(0)
                    publishProgress(task, 0, done, 0)
                } else {
                    updateEntity(task.id) {
                        it.state = 4
                        it.error = e.message ?: "Download failed"
                    }
                    publishProgress(task, 4, 0, 0)
                    clearRetryState(task.id)
                }
            }
        } finally {
            task.pageExecutor.shutdown()
            tasks.remove(task.id, task)
            // 任务终态（完成/失败/取消/暂停）后索引可能过期：失效强制下一次访问重扫。
            downloadDirIndex.invalidate(task.gid)
            audit?.log("gallery_download_end", "gid" to task.gid, "taskId" to task.id)
            // 让出重入队必须在旧任务从 tasks 摘除之后（startDownload 的 live 守卫
            // 依赖这一点），且必须在 finished 计数之前：cancel/delete 的
            // awaitFinished 等完后再写终态/删任务，不会与重入队交错。
            if (yieldedForRequeue) {
                try {
                    reenqueueYielded(task)
                } catch (e: Exception) {
                    logger.warn("Yielded download requeue failed id={}: {}", task.id, e.message)
                }
            }
            task.finished.countDown()
        }
    }

    /**
     * 队列里是否有其它有效等待任务：过滤陈旧排队项（tasks 里已无活跃任务的
     * 旧 [GalleryTask]，如已取消/删除但尚未出队的元素），并排除自身。用
     * [PriorityBlockingQueue.toArray] 的线程安全快照读取。
     */
    private fun hasOtherQueuedDownload(task: DownloadTask): Boolean {
        val queue = workerPool.queue as? PriorityBlockingQueue<*> ?: return false
        return queue.toArray().any { element ->
            element is GalleryTask && element.id != task.id && tasks.containsKey(element.id)
        }
    }

    /**
     * 长画廊让出槽位后的重新入队（旧任务已从 [tasks] 摘除后调用）：用
     * [PRIORITY_NEW] + 新入队序号排到当前所有等待任务之后，避免续跑优先级 0
     * 在单槽池里让 yielded 任务立刻又被选中而饿死等待中的新行；日后任何普通
     * [startDownload]/启动恢复仍按 [queuePriority] 算续跑优先级（语义不变）。
     *
     * 让出不是失败：行在让出后若已被暂停/取消/删除则不重入队；会话过期、
     * EH 暂不可达或队列拒绝时保留行在 state=1 待跑态，只记日志、不置失败、
     * 不排自动重试，也不动 retryAttempts / lastFailedCompletedPages。
     */
    private fun reenqueueYielded(task: DownloadTask) {
        if (task.stopRequested.get() || task.banDetected.get()) return
        val id = task.id
        try {
            val row = downloadRepository.findById(id).orElse(null)
            if (row == null || row.deleted || (row.state != 1 && row.state != 2)) {
                logger.info(
                    "Yielded download id={} not requeued: row state={} deleted={}",
                    id, row?.state, row?.deleted,
                )
                return
            }
            val requeued = startDownloadInternal(id, forcedPriority = PRIORITY_NEW, yieldResume = true)
            if (requeued) {
                logger.info("Long gallery yielded its slot and was requeued at the tail: id={} gid={}", id, task.gid)
            }
        } catch (e: SiteSessionExpiredException) {
            logger.warn("Yielded download id={} kept queued: site session expired", id)
        } catch (e: Exception) {
            logger.warn("Yielded download id={} requeue failed: {}", id, e.message)
        }
    }

    /**
     * 下载期检测到 EH 封禁时的收尾：退回待跑（state=0）并写入 [ERROR_BANNED]，
     * 已落盘的页数记入 done（不改文件），封禁到期后由 [scheduleResumeAfterBan]
     * 自动续跑。
     */
    private fun finishBanned(task: DownloadTask, done: Int, totalPages: Int) {
        if (!isCurrentTask(task)) return
        progressPersister.flush(task.id)
        updateEntity(task.id) {
            it.state = 0
            it.done = done
            it.error = ERROR_BANNED
        }
        publishProgress(task, 0, done, totalPages)
        scheduleResumeAfterBan()
        logger.warn(
            "Download paused by EH ban: id={} gid={} done={}/{}",
            task.id, task.gid, done, totalPages,
        )
    }

    /**
     * 用户暂停（或取消/删除触发的停止）收尾：退回待跑 state=0，不记页失败、不排重试。
     * 入队等待或取页数/元数据阶段就已被停的任务走这里，绝不写成「页数获取失败」。
     */
    private fun finishStopped(task: DownloadTask) {
        if (!isCurrentTask(task)) return
        progressPersister.flush(task.id)
        updateEntity(task.id) {
            it.state = 0
            if (task.shutdownRequested.get()) it.error = ERROR_SHUTDOWN_PAUSED
        }
    }

    /**
     * 运行一轮画廊下载。返回 true 表示本轮在分片边界让出了画廊槽位（行已退回
     * state=1 待跑），调用方须在旧任务从 [tasks] 摘除后重新入队。
     */
    private fun runDownload(task: DownloadTask): Boolean {
        val entryRow = downloadRepository.findById(task.id).orElse(null)
        if (entryRow == null || entryRow.deleted || (entryRow.state != 1 && entryRow.state != 2)) {
            // 排队期间行已被暂停(0)/取消(4)/删除：不再启动下载，也不覆写行状态。
            logger.info(
                "Download task skipped before start: id={} gid={} state={} deleted={}",
                task.id, task.gid, entryRow?.state, entryRow?.deleted,
            )
            return false
        }

        val downloadDir = File(task.downloadDir)
        downloadDir.mkdirs()

        if (task.stopRequested.get()) {
            // 排队期间已被暂停（或取消/删除）：不排画廊节拍、不取页数/元数据、不写失败。
            finishStopped(task)
            return false
        }

        // 画廊级节奏：批量下载也要按「一分钟一部」的真人节奏错开开始。
        if (governor?.acquireGallery(task.gid) == false) {
            // 关停时 workerPool.shutdownNow 会中断节奏等待：按关停暂停落标记，重启自动续跑；
            // 普通中断保留旧文案（用户暂停语义，启动恢复不自动拉起）。
            val shutdown = task.shutdownRequested.get()
            progressPersister.flush(task.id)
            updateEntity(task.id) {
                it.state = 0
                it.error = if (shutdown) ERROR_SHUTDOWN_PAUSED else "crawl pacing interrupted"
            }
            publishProgress(task, 0, 0, 0)
            return false
        }
        audit?.log("gallery_download_start", "gid" to task.gid, "taskId" to task.id)

        val existingTotal = entryRow.total
        val totalPages = if (existingTotal > 0) existingTotal else fetchPageCount(task)
        if (task.banDetected.get()) {
            // 保留行里已有的 done（续跑行可能在取页数阶段被封禁打断），不要清零。
            val done = downloadRepository.findById(task.id).map { it.done }.orElse(0)
            finishBanned(task, done, totalPages ?: existingTotal)
            return false
        }
        if (task.stopRequested.get()) {
            // fetchPageCount 因暂停短路返回 null：保持暂停态，不能落进下面的「页数获取失败」。
            finishStopped(task)
            return false
        }

        // 元数据回填（打码边界 2026-10-11 + 元数据补全 2026-12-06）：打码期客户端
        // 只送得到 `#gid` 形态的脱敏标题——add 入口已拒收，但存量行可能残留序列号/
        // 空标题/空上传者/空标签；详情页与页数同源（10 分钟缓存，通常零额外请求），
        // 顺手把真元数据补齐。行内已有的非空值一律不改（App 推送/正常添加是权威）。
        val metaRow = downloadRepository.findById(task.id).orElse(null)
        val needsMeta = metaRow != null && (
            metaRow.title.isNullOrBlank() || PrivacyMaskFilter.isMaskedTitle(metaRow.title) ||
                metaRow.titleJpn.isNullOrBlank() || metaRow.uploader.isNullOrBlank() ||
                metaRow.simpleTags.isNullOrBlank() || metaRow.category == 0 || metaRow.pages <= 0
            )
        if (needsMeta) {
            val detail = galleryLookup.bestEffortDetail(task.gid, task.token)
            val realTitle = detail?.title?.takeIf {
                it.isNotBlank() && !PrivacyMaskFilter.isMaskedTitle(it)
            }
            if (detail != null) {
                updateEntity(task.id) {
                    // 标题：只有空/脱敏才覆盖（罗马字与原文都算真标题，但本地原文优先）
                    if (realTitle != null &&
                        (it.title.isNullOrBlank() || PrivacyMaskFilter.isMaskedTitle(it.title))
                    ) {
                        it.title = realTitle
                    }
                    if (it.titleJpn.isNullOrBlank()) it.titleJpn = detail.titleJpn ?: ""
                    if (it.uploader.isNullOrBlank()) it.uploader = detail.uploader ?: ""
                    if (it.posted.isNullOrBlank()) it.posted = detail.posted ?: ""
                    if (it.rating == 0f) it.rating = detail.rating
                    if (it.category == 0) it.category = detail.category
                    if (it.simpleLanguage.isNullOrBlank()) it.simpleLanguage = detail.simpleLanguage
                    if (it.simpleTags.isNullOrBlank()) {
                        it.simpleTags = detail.simpleTags?.joinToString(",")
                    }
                    if (it.pages <= 0 && detail.pages > 0) it.pages = detail.pages
                }
                // 标签回填是非关键元数据：GalleryTagService 侧已做有界锁重试，
                // 最终仍锁失败/中断时只告警，不能让整行下载失败（已下页文件仍在）。
                try {
                    galleryTagService?.replaceTags(task.gid, detail.simpleTags?.asList())
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    logger.warn("Gallery tag replace failed for gid={}: {}", task.gid, e.message)
                }
            }
        }

        if (task.stopRequested.get()) {
            // 元数据回填（详情/标签）期间被暂停：同上，保持暂停态且不再进入下载阶段。
            finishStopped(task)
            return false
        }

        if (totalPages == null || totalPages <= 0) {
            // A failed page-count fetch must NEVER masquerade as a 1-page
            // completed download — mark the task failed instead.
            updateEntity(task.id) {
                it.state = 4
                it.total = 0
                it.error = "$ERROR_PAGE_COUNT_PREFIX for gallery ${task.gid}"
            }
            publishProgress(task, 4, 0, 0)
            clearRetryState(task.id)
            return false
        }

        // 断点续传判据：目录一次扫描 → 已有非空页号集合（任意扩展名）。
        // 旧快路径只认 `%08d.jpg` 名——App/站点下载的 `.webp` 页被误判缺失，
        // 「开始/全部下载」会把整册慢速全网重下，并在 .webp 旁写 .jpg 重复体
        // （2026-10-11 线上：1984 页的库已有 1932 个 .webp，done 长时间为 0）。
        // done 从已有页数起算、只对缺页发起网络请求：让出/重启后的下一轮不会
        // 先掉回 0，也不会把已有页再放进分片预算（越界页号不计入）。
        val existingPages = collectExistingPages(downloadDir)
        val initialDone = existingPages.count { it in 1..totalPages }
        val missingPages = (1..totalPages).filter { it !in existingPages }

        updateEntity(task.id) {
            it.state = 2
            it.total = totalPages
            it.done = initialDone
            it.error = null
        }
        publishProgress(task, 2, initialDone, totalPages)

        val done = AtomicInteger(initialDone)

        // 速率要有独立节拍：页进度帧只在**每页完成**时发一次，慢页（或页数很少
        // 的画廊）会让「当前速度」长时间停在旧值甚至显示 Fetching。这里在 worker
        // 存活期间按固定间隔补发一帧纯采样帧（done 取当前值），让 UI 的速率持续
        // 刷新。节流器仍会合帧，因此不会放大推送量。
        val ticker = scheduleProgressTicker(task, done, totalPages)

        // 分片预算：一次取得画廊槽位最多提交 [SLICE_PAGE_BUDGET] 页并等它们全部
        // 结束，再在片边界决定继续下一片还是让出槽位（见下方片边界判断）。
        // pageExecutor 跨片复用、不在片间 shutdown；整轮结束才统一 shutdown/await。
        val waitMinutes = pageExecutorWaitMinutes(totalPages)
        val waitDeadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(waitMinutes)
        val roundStartedNanos = System.nanoTime()
        var wantYield = false
        try {
            var offset = 0
            while (offset < missingPages.size) {
                if (isStopped(task)) break
                val sliceEnd = minOf(offset + SLICE_PAGE_BUDGET, missingPages.size)
                val slice = ArrayList<Future<*>>(sliceEnd - offset)
                var rejected = false
                for (i in offset until sliceEnd) {
                    if (isStopped(task)) break
                    val page = missingPages[i]
                    try {
                        slice.add(task.pageExecutor.submit {
                            downloadPage(task, downloadDir, page, done, totalPages, existingPages)
                        })
                    } catch (e: RejectedExecutionException) {
                        // cancel/delete 的 awaitFinished 会先 shutdown pageExecutor：不再提交，
                        // 已提交的页任务继续等完（停止标志已置位，它们会尽快退出）。
                        rejected = true
                        break
                    }
                }
                offset = sliceEnd
                var interrupted = false
                var timedOut = false
                for (future in slice) {
                    try {
                        val remaining = waitDeadlineNanos - System.nanoTime()
                        if (remaining <= 0L) {
                            timedOut = true
                            break
                        }
                        future.get(remaining, TimeUnit.NANOSECONDS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        interrupted = true
                        break
                    } catch (e: TimeoutException) {
                        timedOut = true
                        break
                    } catch (e: ExecutionException) {
                        // 页任务内部（downloadPage）已兜底异常；这里只记录意外抛出，不中断整轮。
                        logger.warn("Page task failed unexpectedly for gid={}", task.gid, e.cause)
                    } catch (e: CancellationException) {
                        interrupted = true
                        break
                    }
                }
                if (interrupted || timedOut) {
                    task.pageExecutor.shutdownNow()
                    break
                }
                if (rejected || isStopped(task)) break
                if (offset >= missingPages.size) break
                // 片边界：还有未处理页、未停止/未封禁，且队列里确有其它有效等待
                // 任务时才让出槽位（保存进度、尾部重入队）。没有等待者就继续下一片，
                // 避免空转重排。本轮一页都没完成（如整片永久失败）时也不让出：
                // 继续把缺页在本轮内试完，让既有的 incomplete/自动重试策略兜底，
                // 防止「零进展 → 让出 → 下轮再重试失败页」的无限循环。
                val elapsedMs = (System.nanoTime() - roundStartedNanos) / 1_000_000L
                val madeProgress = done.get() > initialDone
                if (madeProgress &&
                    (slice.size >= SLICE_PAGE_BUDGET || elapsedMs >= SLICE_TIME_BUDGET_MS) &&
                    hasOtherQueuedDownload(task)
                ) {
                    wantYield = true
                    break
                }
            }
        } finally {
            task.pageExecutor.shutdown()
            // 等待预算按页数放大：10 秒/张的抓取节拍下单页约 10-20s，固定 10 分钟
            // 只够约 50 页；几百页的画廊会在收尾前被 shutdownNow 打断，state=4 后
            // 60s 又重试，形成「每 10 分钟失败一次」的死循环（2026-12-13 线上）。
            try {
                val remaining = waitDeadlineNanos - System.nanoTime()
                if (remaining <= 0L) {
                    task.pageExecutor.shutdownNow()
                } else if (!task.pageExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    task.pageExecutor.shutdownNow()
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                task.pageExecutor.shutdownNow()
            } finally {
                ticker.cancel(false)
            }
        }

        // Final state decision — only after every page worker has exited.
        // P-S8 批量：三个终态分支都先 flush 待写进度再写终态行——页 worker 此刻
        // 已全部退出，flush 是该 id「此后再无批量写」的屏障，终态 updateEntity
        // 绝无并发 flush 竞争。
        if (!isCurrentTask(task)) {
            // 运行期间被同 id 的新任务取代（暂停后再开始）：旧任务不得覆写新任务的终态。
            logger.info("Download task superseded; skipping terminal state: id={} gid={}", task.id, task.gid)
            return false
        }
        if (task.banDetected.get()) {
            finishBanned(task, done.get(), totalPages)
            return false
        }

        if (task.stopRequested.get()) {
            progressPersister.flush(task.id)
            updateEntity(task.id) {
                it.state = 0
                it.done = done.get()
                if (task.shutdownRequested.get()) it.error = ERROR_SHUTDOWN_PAUSED
            }
            return false
        }

        if (wantYield && done.get() < totalPages) {
            // 分片让出：保存进度、行退回待跑（state=1；不置失败、不清/不排自动重试、
            // 不动 retryAttempts）。与 pauseDownload 共用 persister 锁并在锁内复核
            // 停止/封禁：并发暂停的 state=0 写绝不会被这里的 state=1 覆盖。
            val yielded = progressPersister.locked {
                if (isCurrentTask(task) && !isStopped(task)) {
                    progressPersister.flush(task.id)
                    val snapshot = done.get()
                    task.yieldedSlot.set(true)
                    updateEntity(task.id) {
                        it.state = 1
                        it.done = snapshot
                        it.error = null
                    }
                    publishProgress(task, 1, snapshot, totalPages)
                    true
                } else {
                    false
                }
            }
            if (yielded) {
                logger.info(
                    "Long gallery yields gallery slot after {}/{} pages: id={} gid={}",
                    done.get(), totalPages, task.id, task.gid,
                )
                return true
            }
            // 锁内复核发现停止/封禁/被取代：落回对应的收尾分支。
            if (!isCurrentTask(task)) {
                logger.info("Download task superseded before yield; skipping: id={} gid={}", task.id, task.gid)
                return false
            }
            if (task.banDetected.get()) {
                finishBanned(task, done.get(), totalPages)
                return false
            }
            if (task.stopRequested.get()) {
                progressPersister.flush(task.id)
                updateEntity(task.id) {
                    it.state = 0
                    it.done = done.get()
                    if (task.shutdownRequested.get()) it.error = ERROR_SHUTDOWN_PAUSED
                }
                return false
            }
        }

        val completed = done.get()
        if (completed >= totalPages) {
            progressPersister.flush(task.id)
            updateEntity(task.id) {
                it.state = 3
                it.done = completed
                it.error = null
            }
            publishProgress(task, 3, completed, totalPages)
            // 成功即清零重试计数：下次失败重新从第 1 次算起（额度不跨成功累积）。
            clearRetryState(task.id)
            // 评论随下载完成抓一次（2026-12-06）：刚下载完的作品此前一条评论都不会
            // 有，详情页永远空着。评论是元数据的一部分，但下载路径手里没有详情页，
            // 只能自己补一次——异步独立线程，绝不拖慢收尾。失败无害，巡检会再接住。
            val token = metaRow?.token?.takeIf { it.isNotBlank() } ?: task.token
            scheduleCommentCapture(task.gid, token)
        } else {
            progressPersister.flush(task.id)
            val error = incompleteErrorMessage(completed, totalPages, task.failedPages)
            updateEntity(task.id) {
                it.state = 4
                it.done = completed
                it.error = error
            }
            publishProgress(task, 4, completed, totalPages)
            // 自动续传：失败的页留在磁盘上，下次启动会跳过已有页（collectExistingPages），
            // 所以重跑等于「接着下」。手动重试对几百页的大画廊太痛，这里自动排一次。
            logger.warn("Download incomplete: id={} gid={} {}", task.id, task.gid, error)
            scheduleAutoRetry(task.id, completed, totalPages)
        }
        return false
    }

    /**
     * 失败后自动重排一次下载。
     *
     * 为什么需要：下载失败（连接中断/509/超时）会把整行置为 state=4 停在那里，
     * 而页级断点续传的机制其实已经具备（已有页会被跳过）——缺的只是「谁来再跑一次」。
     * 上千页的库靠人手点重试不现实。
     *
     * 退避：第 N 次重试等 N × [AUTO_RETRY_BASE_DELAY_MS]，最多 [MAX_AUTO_RETRIES] 次。
     * 用独立的调度器而不是 workerPool，避免重试排队把正在下载的任务挤掉。
     * 每次重试前重置错误与页计数，并重新扫描目录（新的页会算进 done）。
     */
    private fun scheduleAutoRetry(id: Long, completedPages: Int, totalPages: Int) {
        val attempt = nextAutoRetryAttempt(id, completedPages)
        val delay = AutoRetryPolicy.delayFor(attempt)
        if (delay == null) {
            clearRetryState(id)
            // P2-1：只改日志输出方式（首次原样打印、窗口内重复只计数进汇总）；
            // 重试/放弃语义不变。
            if (anomalyAggregator.report("downloadId=$id", DownloadAnomalyAggregator.FORM_AUTO_RETRY_EXHAUSTED)) {
                logger.info(
                    "Download id={} exhausted auto-retry limit ({} attempts), giving up",
                    id, AutoRetryPolicy.MAX_RETRIES,
                )
            }
            return
        }
        val token = retryScheduleSequence.incrementAndGet()
        retryScheduleTokens[id] = token
        logger.info(
            "Download id={} failed at {}/{} pages; auto-retry #{} scheduled in {} ms",
            id, completedPages, totalPages, attempt, delay,
        )
        try {
            delayedScheduler.schedule({
                try {
                    if (retryScheduleTokens[id] != token) {
                        // 已有更晚的排定 / 手动开始 / 清理：旧定时器作废，不得重复复活同一 id。
                        logger.info("Auto-retry superseded id={}", id)
                    } else {
                        // 只在仍是「下载不完整」的失败态时重跑：用户可能已经手动删除/取消
                        // 了（两者也是 state=4，但 error 不再是 Download incomplete 前缀）。
                        val row = downloadRepository.findById(id).orElse(null)
                        if (row != null && !row.deleted && row.state == 4 &&
                            row.error?.startsWith(ERROR_INCOMPLETE_PREFIX) == true
                        ) {
                            if (startDownload(id)) {
                                logger.info("Auto-retry enqueued id={}", id)
                            } else {
                                logger.info("Auto-retry could not start id={} (row state changed)", id)
                            }
                        } else {
                            logger.info("Auto-retry skipped id={} (row no longer incomplete)", id)
                        }
                    }
                } catch (e: Exception) {
                    logger.warn("Auto-retry failed id={}: {}", id, e.message)
                }
            }, delay, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            logger.warn("Unable to schedule auto-retry id={}: {}", id, e.message)
        }
    }

    /**
     * 进度感知自动重试计数：记录本次失败尝试的完成页数并返回它应算第几次重试。
     *
     * 上次失败时完成 X 页，这次到 Y 页（Y > X）再失败 → 重试确实在往前推，清零
     * [retryAttempts] 让它从第 1 次（60s）重新排——否则几百页的库每 60/120/180s
     * 一轮、每轮只补一两页也会耗尽额度停死。无进展（含首次失败）照旧累计次数。
     * 成功、取消、删除由 [clearRetryState] 清理两份内存状态。
     */
    internal fun nextAutoRetryAttempt(id: Long, completedPages: Int): Int {
        val previousCompleted = lastFailedCompletedPages.put(id, completedPages)
        if (previousCompleted != null && completedPages > previousCompleted) {
            retryAttempts.remove(id)
            logger.info(
                "Download id={} made progress on retry ({} -> {} pages); resetting auto-retry attempt counter",
                id, previousCompleted, completedPages,
            )
        }
        return retryAttempts.merge(id, 1, Int::plus) ?: 1
    }

    /** 清理自动重试内存状态（重试计数 + 上次失败完成页数 + 待触发回调令牌）：成功、取消、删除或额度耗尽时调用。 */
    internal fun clearRetryState(id: Long) {
        retryAttempts.remove(id)
        lastFailedCompletedPages.remove(id)
        retryScheduleTokens.remove(id)
    }

    /**
     * 下载完成后补一次评论（后台线程，吞异常）。
     *
     * 为什么下载路径要单独补：巡检查的是「打开过/到期的行」，刚下载完的作品既没
     * 被打开过、也不在旧水位里，只等巡检第一次打开详情会是空的。走 `?hc=1` 详情页
     * （评论全量）与巡检详情通道同源。
     *
     * P2-8：抓取成功后推进该行 `commentsCheckedAt` 水位——否则刚下载完的行戳停在 0，
     * 下一轮巡检评论支（DownloadInfoRepository.findMetadataGapsAfter）会把它再选进
     * 候选，每新下载一行白打一次昂贵详情页。失败不推戳：留给巡检评论支下轮接住重试；
     * 巡检自身失败会按它的语义打戳（MetadataRepairService.fetchDetailPage），重试有界，
     * 不与巡检的重试机制打架。
     */
    private fun scheduleCommentCapture(gid: Long, token: String?) {
        val svc = galleryCommentService ?: return
        if (token.isNullOrBlank()) return
        try {
            COMMENT_EXECUTOR.execute {
                try {
                    val detail = SiteEngine.getGalleryDetail(
                        null,
                        okHttpClient,
                        SiteUrl.getGalleryDetailUrl(gid, token, 0, true),
                    )
                    detail.comments?.comments?.toList()?.let { svc.replace(gid, it) }
                    // 详情页拿到手就算查过评论（页面可能根本没有评论区）：打戳口径
                    // 与巡检成功支一致（MetadataRepairService 成功时无条件推评论戳）。
                    markCommentsChecked(gid)
                } catch (e: Exception) {
                    logger.debug("comment capture failed gid={}: {}", gid, e.message)
                }
            }
        } catch (e: Exception) {
            logger.debug("comment capture submit failed gid={}: {}", gid, e.message)
        }
    }

    /**
     * P2-8：把该 gid 全部存活行的评论水位推到 now。
     *
     * 评论是 gid 维度的（GalleryCommentService.replace 也按 gid 写），巡检成功后对
     * 共享同 gid 的所有行都推戳，口径一致；墓碑行不推（状态写不得复活墓碑，A7-2）。
     * 不碰 lastModified：评论水位不是元数据变更，推它会让行重新掉进巡检的字段缺口窗口。
     * 下载完成到本任务执行之间行可能已被删/状态变迁：查空或全墓碑时静默跳过。
     */
    private fun markCommentsChecked(gid: Long) {
        val rows = downloadRepository.findAllByGid(gid).filter { !it.deleted }
        if (rows.isEmpty()) return
        val now = stamp()
        rows.forEach { it.commentsCheckedAt = now }
        downloadRepository.saveAll(rows)
    }

    /**
     * Download a single page. The stop flag is checked before resolving the
     * image URL and immediately before writing the file, so a paused task
     * never writes additional files.
     *
     * [existingPages]：任务启动时一次性扫描的已有非空页号集合（任意扩展名）
     * ——断点续传快路径的 O(1) 判据。已有页的 done 起点已在 runDownload 的
     * initialDone 里计入，缺页列表也已把它们排除，绝不再提交或重复计数。
     */
    private fun downloadPage(
        task: DownloadTask,
        downloadDir: File,
        page: Int,
        done: AtomicInteger,
        totalPages: Int,
        existingPages: Set<Int>,
    ) {
        try {
            if (isStopped(task)) return

            // 防御分支：已有页不参与提交，命中也不得再 increment（否则 done 双计）。
            if (page in existingPages) return

            val fileName = "%08d.jpg".format(page)
            val file = File(downloadDir, fileName)

            // Wave 3b 物化：阅读页内存池已预热的页直接写入下载池（内存 → 池文件），
            // 零上游请求——上游软阻断/DOWN 期也能完成下载。池文件已存在的情形由
            // existingPages 排除（上方防御分支）；池 miss / V 门拒收 / 原子写失败
            // 一律落回下方上游取页环，部分命中天然按页支持。
            if (!isStopped(task)) {
                // 键口径映射（findPage 先例）：本函数 page 为 1-based（文件名/下载环
                // 口径），内存池键为 0-based（阅读 API/缓存口径）→ page - 1。
                val poolBytes = imageCacheService.getCachedPageBytesInMemory(task.gid, page - 1)
                if (poolBytes != null) {
                    when (val outcome = writePageWithOutcome(task.gid, page, file, poolBytes)) {
                        PageWriteOutcome.Written -> {
                            // 与上游取页成功路径同一记账口径（transfer/done/failedPages/
                            // persistProgress/publishProgress）；唯一差异：物化没有
                            // imageUrl，_url/ URL-keyed 缓存属 L3，不在此回填（下次
                            // 真实下载或 /proxy 命中时自然补齐）。
                            task.transfer.record(poolBytes.size)
                            val current = done.incrementAndGet()
                            task.failedPages.remove(page)
                            persistProgress(task, current)
                            publishProgress(task, 2, current, totalPages)
                            logger.debug("Page {} materialized from memory pool for gid={}", page, task.gid)
                            return
                        }
                        is PageWriteOutcome.Rejected ->
                            logger.warn(
                                "Memory-pool page {} for gid={} failed V gate ({}); falling back to upstream",
                                page, task.gid, outcome.gate.reason
                            )
                        PageWriteOutcome.WriteFailed ->
                            logger.warn(
                                "Memory-pool page {} for gid={} atomic write failed; falling back to upstream",
                                page, task.gid
                            )
                    }
                }
            }

            // V 门拒收时同页内再取一次 URL + 字节：新 URL 可能换到另一个
            // H@H 节点并返回完整页。只在本次页任务内多给一次机会，不改
            // [AutoRetryPolicy] 的轮级上限；每次重取仍走 fetchImageUrl /
            // downloadImage 自己的节奏、封禁短路与 4xx 永久失败语义（重取绕过
            // URL 字节缓存，同一 URL 也要拿新鲜字节）。
            for (attempt in 0 until V_GATE_PAGE_ATTEMPTS) {
                val imageUrl = fetchImageUrl(task, page)
                if (imageUrl == null) {
                    if (isStopped(task)) return
                    recordPageFailure(task, page, "image URL unavailable")
                    return
                }
                if (isStopped(task)) return

                val imageData = downloadImage(task, imageUrl, useCache = attempt == 0)
                if (imageData == null) {
                    if (isStopped(task)) return
                    recordPageFailure(task, page, "image download failed")
                    return
                }
                if (isStopped(task)) return

                // S3 写入钩子（文件完整性 Wave 2）：落盘前过 V 门——拒收 = 该页下载
                // 失败（不落盘、不计 done、不建基线）；文件缺席让下一次重启/重跑按
                // 既有断点续传语义自然重试该页。
                when (val outcome = writePageWithOutcome(task.gid, page, file, imageData)) {
                    PageWriteOutcome.Written -> {
                        // 速率按「本次真正写入的图片字节」累计：断点续传跳过的页没有流量，
                        // 不应计入（file.length() 会把历史页也算进来）。
                        task.transfer.record(imageData.size)
                        val current = done.incrementAndGet()
                        imageCacheService.cacheImage(imageUrl, imageData)
                        task.failedPages.remove(page)
                        persistProgress(task, current)
                        publishProgress(task, 2, current, totalPages)
                        return
                    }
                    is PageWriteOutcome.Rejected -> {
                        recordPageFailure(task, page, outcome.gate.reason.name)
                        if (attempt + 1 < V_GATE_PAGE_ATTEMPTS && !isStopped(task)) {
                            logger.info(
                                "Page rejected by V gate; refetching once: gid={} page={} reason={} format={}",
                                task.gid, page, outcome.gate.reason, outcome.gate.format,
                            )
                            if (!sleepQuietly(config.download.downloadDelay.toLong())) return
                            continue
                        }
                        return
                    }
                    PageWriteOutcome.WriteFailed -> {
                        recordPageFailure(task, page, "write failed")
                        return
                    }
                }
            }
        } catch (e: Exception) {
            if (availability.onDownloadBan(e.message) || isBanActive()) {
                task.banDetected.set(true)
                logger.warn("EH banned while downloading gid={} page={}", task.gid, page)
                return
            }
            recordPageFailure(task, page, "error: ${e.message ?: e.javaClass.simpleName}")
            logger.warn("Page download failed for gid={} page={}: {}", task.gid, page, e.message)
        }
    }

    /**
     * S3 写入钩子：V 门校验 → 原子落盘（P1-1：temp + rename，见 [atomicWrite]）→
     * SHA-256 基线 upsert。
     *
     * - V 门拒收（contracts/integrity-vgate.md §2/§3）：不落盘、不建/不刷基线，
     *   返回 false——调用方按该页下载失败处理（不计 done，终态走既有 FAILED
     *   语义，下次运行按断点续传重试该页）。
     * - 落盘：原子写保证目标文件要么是旧完整内容、要么是新完整内容——写中途
     *   失败不留半截文件冒充已完成页（断点续传快路径 `file.exists() &&
     *   length() > 0` 因此不会被残渣误判）。写失败返回 false，调用方按该页
     *   失败处理。通过后对落盘字节计算 SHA-256 → [PageFileHashRepository]
     *   upsert（origin=[writeOrigin]，下载钩子恒为 downloader、修复覆写传 heal）。
     *   下载字节本已全量驻内存（[downloadImage] 返回 ByteArray），单遍
     *   `MessageDigest.digest(bytes)` 与流式聚合等价，无额外常驻。覆盖已有基线
     *   （重下/重传/修复同一页）= 刷新 hash/size/ext，并把 verdict/last_verified_at
     *   复位为未巡检（内容已变，旧巡检结论作废）。哈希落库失败不影响该页成功
     *   （基线 best-effort，可由巡检/TOFU 回填）。
     *
     * @param page 1-based（下载循环/文件名口径）；基线行按 0-based 口径落库（page-1）。
     * @return true = 已落盘并建基线；false = V 门拒收或写失败（未落盘/目标未动）。
     */
    internal fun writePageWithBaseline(
        gid: Long,
        page: Int,
        file: File,
        bytes: ByteArray,
        writeOrigin: String = ORIGIN_DOWNLOADER,
    ): Boolean = writePageWithOutcome(gid, page, file, bytes, writeOrigin) == PageWriteOutcome.Written

    /**
     * [writePageWithBaseline] 的详细结果版：下载页需要区分 V 门拒收（可换 URL
     * 重取）与原子写失败（同一次运行不必重取），修复覆写等调用方仍用布尔版。
     */
    private fun writePageWithOutcome(
        gid: Long,
        page: Int,
        file: File,
        bytes: ByteArray,
        writeOrigin: String = ORIGIN_DOWNLOADER,
    ): PageWriteOutcome {
        val gate = VGate.check(bytes)
        if (gate is VGateResult.Reject) {
            logger.warn(
                "V gate rejected page for gid={} page={}: reason={} format={}",
                gid, page, gate.reason, gate.format
            )
            return PageWriteOutcome.Rejected(gate)
        }
        if (!atomicWrite(file, bytes)) {
            logger.warn("Atomic page write failed for gid={} page={}: target={}", gid, page, file.absolutePath)
            return PageWriteOutcome.WriteFailed
        }
        upsertPageHash(gid, page - 1, file, bytes, writeOrigin)
        return PageWriteOutcome.Written
    }

    /**
     * 记录本次任务真正失败的页（1-based 页号 → 简短原因）。
     *
     * 只存内存、随任务结束丢弃；incomplete 终态据此生成摘要，之后成功重取的页
     * 在成功分支移除。用户暂停 / 封禁短路不算页失败，不调用这里。
     */
    private fun recordPageFailure(task: DownloadTask, page: Int, reason: String) {
        task.failedPages[page] = reason
        // P2-1：页级失败记录是烧队列的日志大头之一——首次原样打印，窗口内重复只计数。
        if (anomalyAggregator.report("gid=${task.gid}", DownloadAnomalyAggregator.FORM_PAGE_FAILED, page)) {
            logger.info("Page failed for gid={} page={}: {}", task.gid, page, reason)
        }
    }

    /**
     * P1-1 原子写：先写同目录 temp 文件（隐藏前缀 + 随机后缀，绝不命中任何
     * 页文件名模式 `^\d{4,}\..*`），成功后 `Files.move(ATOMIC_MOVE)` 原子换名——
     * 半截内容只会出现在 temp 里，目标文件要么是旧完整内容、要么是新完整内容，
     * 绝不出现半截文件冒充已完成页。
     *
     * 失败路径（写入异常 / 换名异常）一律删除 temp，目标文件保持原样：本路径
     * 触碰目标的唯一方式是换名成功，因此修复覆写场景下旧的完整文件不受影响。
     * ATOMIC_MOVE 不被文件系统支持时回退同目录普通 move（同目录 move 即
     * rename，语义仍等价原子）。
     *
     * @return true = 目标已替换为本次内容；false = 失败（无 temp 残留、目标未动）。
     */
    internal fun atomicWrite(target: File, bytes: ByteArray): Boolean =
        atomicWrite(target) { out -> out.write(bytes) }

    /** [atomicWrite] 的注入缝：[writer] 负责把内容写进 temp 输出流（测试注入中途失败）。 */
    internal fun atomicWrite(target: File, writer: (OutputStream) -> Unit): Boolean {
        val dir = target.parentFile ?: return false
        val temp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            try {
                temp.outputStream().use(writer)
            } catch (e: Exception) {
                logger.warn("Atomic write failed while writing {}: {}", temp.absolutePath, e.toString())
                temp.delete()
                return false
            }
            try {
                Files.move(
                    temp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return true
        } catch (e: Exception) {
            logger.warn(
                "Atomic write failed while moving {} -> {}: {}",
                temp.absolutePath, target.absolutePath, e.toString()
            )
            temp.delete()
            return false
        }
    }

    /**
     * SHA-256 基线 upsert（Wave 1 契约）：字段改写与「先取旧行再 save」的覆盖
     * 语义统一在 integrity 包共享实现 [PageHashWriter.upsert]（Wave 3 / S7 上取，
     * downloader 钩子与 heal 覆写共用同一条刷新路径）。任何异常只记日志不上抛：
     * 基线是 best-effort 附属产物，不得让已落盘的页被记为失败。
     */
    private fun upsertPageHash(gid: Long, page0: Int, file: File, bytes: ByteArray, writeOrigin: String) {
        val hashRepository = pageFileHashRepository
        if (hashRepository == null) {
            // 仅可能出现在未注入仓库的直构测试构造里；Spring 装配恒注入。
            logger.warn("PageFileHashRepository not wired; skipping baseline for gid={} page={}", gid, page0)
            return
        }
        PageHashWriter.upsert(hashRepository, gid, page0, file, bytes, writeOrigin)
    }

    // ── 文件完整性 Wave 3（S7）：单页强制重取与整本复验 ────────────────────

    /**
     * 单页强制重取（修复）：绕过「池内有文件就先 serve 池文件、下载器跳过已
     * 存在文件」的现状，从 EH 源重新拉取该页并覆写。
     *
     * 流程：解析该页源 URL（1-based [page]）→ **绕过 URL 缓存**直连源拉取 →
     * V 门 → 覆写池文件（保留既有文件名）→ 哈希基线刷新（origin=heal，
     * verdict/last_verified_at 复位）→ 清该页各层缓存（imageCache page-keyed
     * 内存/磁盘 + enhanced 派生 + downloadDirIndex）→ 重灌 URL 缓存为新鲜字节 →
     * 记修复日志（source=refresh）。
     *
     * 归因（仅 healed）：覆写字节哈希 == 旧基线 → local_corrupt（本地劣化）；
     * 不同 → source_changed（源已变）；无旧基线 → null（无法归因，处置相同）。
     * 失败（源不可得 / V 门拒收）→ status=failed，本地文件与基线不动。
     * 并发护栏（P2-2）：该 gid 有活跃下载任务时直接 failed（提示画廊下载中），
     * 绝不与下载管线并发覆写同一池文件。
     *
     * @param page API 口径 1-based 页号。
     */
    fun forceRefetchPage(gid: Long, page: Int): RepairResult =
        forceRefetchPageInternal(gid, page, RepairLogService.SOURCE_REFRESH)

    /**
     * 整本复验：逐页「读盘哈希 vs 基线」，只修坏页（按需深度校验，不拉源验证
     * 好页——「源变更」探测是 forceRefetchPage 归因的副产品）。
     *
     * 逐页范围 = **磁盘页文件 ∪ 基线行**（契约原义 "re-reads every page file on
     * disk"；P1-2：不再把行 total 的 1..total 并进来——部分下载的画廊只检查
     * 磁盘上实际存在的页，缺失的未下载页零拉源，不误报为坏页）。判定：
     * - 文件缺失 / 读不出 → 坏 → 修复；
     * - 基线非空且读盘哈希 == 基线 → 好（跳过，零网络）；
     * - 基线非空且哈希不符 → 坏 → 修复；
     * - 无基线（含 BackfillService 落的 struct_bad 空哈希行）→ 只做 V 门结构
     *   判定（零网络）：过 → 好跳过（基线补建归 BackfillService）；拒 → 坏 → 修复。
     *
     * 并发护栏（P2-2）：开始时检查一次该 gid 是否有活跃下载任务，有则整本拒绝
     * （零页检查，零网络）——修复覆写不得与下载管线并发写同一池文件。
     *
     * 每页修复走 [forceRefetchPage] 同款管线，日志 source=reverify。
     * [isCancelled] 每页检查；中断时返回已检查页的部分统计（interrupted=true）。
     * 建议画廊空闲时调用。
     */
    fun reverifyGallery(gid: Long, isCancelled: () -> Boolean = { false }): ReverifyStats {
        // P2-2：整本开始时检查一次（逐页修复在 forceRefetchPageInternal 里还有
        // 兜底拒绝，覆盖复验进行中才开始的下载任务）。
        if (hasActiveDownloadTask(gid)) {
            logger.warn(
                "Reverify refused for gid={}: a download task is active for this gallery", gid
            )
            return ReverifyStats(0, 0, 0, 0, interrupted = false)
        }
        val dir = downloadDirIndex.dirFor(gid)
        val baselines = pageFileHashRepository?.findByGid(gid).orEmpty().associateBy { it.page }

        val pages = sortedSetOf<Int>()
        dir?.listFiles()?.forEach { f ->
            val pageNo = POOL_PAGE_NAME.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()
            if (pageNo != null && pageNo >= 1) pages += pageNo
        }
        pages += baselines.keys.map { it + 1 }.filter { it >= 1 }

        var ok = 0
        var bad = 0
        var refreshed = 0
        for (page in pages) {
            if (isCancelled()) {
                logger.info(
                    "Reverify interrupted for gid={}: ok={} bad={} refreshed={}", gid, ok, bad, refreshed
                )
                return ReverifyStats(ok + bad, ok, bad, refreshed, interrupted = true)
            }
            val bytes = dir?.let { findPoolFile(gid, it, page) }
                ?.takeIf { it.isFile }
                ?.let { f -> runCatching { f.readBytes() }.getOrNull() }
            val oldHash = baselines[page - 1]?.hash?.takeIf { it.isNotBlank() }
            val isGood = when {
                // 文件缺失 / 读不出 → 坏。
                bytes == null -> false
                // 无基线：只做 V 门结构判定（零网络）。
                oldHash == null -> VGate.check(bytes) is VGateResult.Accept
                // 哈希 vs 基线。
                else -> oldHash == PageHashWriter.sha256Hex(bytes)
            }
            if (isGood) {
                ok++
                continue
            }
            bad++
            if (forceRefetchPageInternal(gid, page, RepairLogService.SOURCE_REVERIFY).status ==
                RepairResult.STATUS_HEALED
            ) {
                refreshed++
            }
        }
        logger.info("Reverify done for gid={}: total={} ok={} bad={} refreshed={}", gid, ok + bad, ok, bad, refreshed)
        return ReverifyStats(ok + bad, ok, bad, refreshed, interrupted = false)
    }

    /**
     * P2-2 并发护栏：该 gid 是否存在活跃（运行中/排队中）下载任务。修复覆写
     * （forceRefetchPage / reverifyGallery 的逐页 heal）会与下载管线对同一池
     * 文件并发写——有活跃任务时拒绝修复动作（调用方拿到 failed，message 提示
     * 画廊下载中，稍后重试），比等待/加锁简单且安全。
     */
    internal fun hasActiveDownloadTask(gid: Long): Boolean = tasks.values.any { it.gid == gid }

    /** [forceRefetchPage] 的实现体；[source] 区分修复日志的来源（refresh|reverify）。 */
    private fun forceRefetchPageInternal(gid: Long, page: Int, source: String): RepairResult {
        // P2-2：修复动作开始前拒绝与活跃下载并发写（reverify 整本开始时另有
        // 一次性检查，这里兜底覆盖「复验进行中才开始的下载任务」）。
        if (hasActiveDownloadTask(gid)) {
            return repairFailed(
                gid, page, null, source,
                "gallery download in progress: repair refused (retry after the download finishes)",
            )
        }
        if (page < 1) {
            return repairFailed(gid, page, null, source, "page must be >= 1 (API page is 1-based)")
        }
        val row = downloadRepository.findAllByGid(gid).firstOrNull()?.takeUnless { it.deleted }
        val token = row?.token ?: galleryLookup.findToken(gid)
        if (token.isNullOrBlank()) {
            return repairFailed(gid, page, null, source, "no source token: gallery unknown to this server")
        }
        val oldHash = pageFileHashRepository
            ?.findByGidAndPage(gid, page - 1)?.hash?.takeIf { it.isNotBlank() }

        val imageUrl = resolvePageUrl(gid, token, page) ?: run {
            return repairFailed(gid, page, oldHash, source, "source URL unavailable (upstream error or EH blocked)")
        }
        val fetched = fetchImageFromSource(imageUrl)
        val bytes = fetched.bytes ?: run {
            return repairFailed(gid, page, oldHash, source, "source fetch failed: ${fetched.detail}")
        }
        // 失败消息带上 V 门拒因（writePageWithBaseline 内部的重检恒一致）。
        val gate = VGate.check(bytes)
        if (gate is VGateResult.Reject) {
            return repairFailed(gid, page, oldHash, source, "V gate rejected refetched page (${gate.reason.name})")
        }
        if (!writePageWithBaseline(gid, page, poolFile(gid, row, page), bytes, ORIGIN_HEAL)) {
            return repairFailed(gid, page, oldHash, source, "V gate rejected refetched page")
        }

        val newHash = PageHashWriter.sha256Hex(bytes)
        val attribution = when {
            oldHash == null -> null
            oldHash == newHash -> RepairResult.ATTR_LOCAL_CORRUPT
            else -> RepairResult.ATTR_SOURCE_CHANGED
        }

        // 清该页各层缓存（page-keyed 内存/磁盘 + enhanced 派生 + URL-keyed 旧字节），
        // 重灌 URL 条目为新鲜字节（与下载管线 cacheImage 行为一致），索引失效强制重扫。
        imageCacheService.evictPage(gid, page - 1, listOf(imageUrl))
        imageCacheService.cacheImage(imageUrl, bytes)
        downloadDirIndex.invalidate(gid)
        repairLogService?.record(gid, page - 1, attribution, oldHash, newHash, source)
        logger.info(
            "Repair healed gid={} page={} attribution={} oldHash={} newHash={} source={}",
            gid, page, attribution ?: "-", oldHash ?: "-", newHash, source
        )
        return RepairResult(RepairResult.STATUS_HEALED, attribution)
    }

    /** 失败路径：本地文件与基线不动，记失败日志行（attribution/new_hash 均空）。 */
    private fun repairFailed(
        gid: Long,
        page: Int,
        oldHash: String?,
        source: String,
        message: String,
    ): RepairResult {
        logger.warn("Repair failed gid={} page={} source={} oldHash={}: {}", gid, page, source, oldHash ?: "-", message)
        repairLogService?.record(gid, page - 1, null, oldHash, null, source)
        return RepairResult(RepairResult.STATUS_FAILED, null, message)
    }

    /**
     * 该页的池文件：目录经 [DownloadDirIndex]（缺目录时按下载行解析并创建）；
     * 文件选择统一走 [DownloadDirIndex.findPage]（P2-5：与阅读/索引路径同一份
     * pageFiles 映射，同 (gid,page) 多文件时取索引的确定胜者）；缺席时按
     * 下载器写入口径新建 `%08d.jpg`。
     */
    private fun poolFile(gid: Long, row: DownloadInfoEntity?, page: Int): File {
        val safeTitle = row?.title?.takeIf { !PrivacyMaskFilter.isMaskedTitle(it) }
        val dir = downloadDirIndex.dirFor(gid)
            ?: DownloadDirs.resolve(config.download.path, gid, row?.downloadDir, safeTitle).apply { mkdirs() }
        return findPoolFile(gid, dir, page) ?: File(dir, "%08d.jpg".format(page))
    }

    /**
     * 定位目录内页号 == [page] 的页文件（[page] 1-based 文件名口径）。
     *
     * P2-5 唯一选择：优先 [DownloadDirIndex.findPage]（0-based 入参）的索引胜者
     * ——基线回填、复验比对与修复覆写三处因此恒选中同一物理文件；索引返回的
     * 文件已消失（扫描后被动过）或索引缺席（直构测试 mock / 目录刚建）时，
     * 回落同一规则 [DownloadDirIndex.selectPageFile] 做确定性挑选，绝不依赖
     * listFiles 的顺序碰运气。
     */
    private fun findPoolFile(gid: Long, dir: File, page: Int): File? {
        downloadDirIndex.findPage(gid, page - 1)?.let { ref ->
            return File(dir, ref.fileName).takeIf { it.isFile }
        }
        val candidates = dir.listFiles()
            ?.filter { f ->
                f.isFile && POOL_PAGE_NAME.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull() == page
            }
            .orEmpty()
        return DownloadDirIndex.selectPageFile(candidates)
    }

    /**
     * 解析修复用源页 URL（[page] 1-based）：与 [fetchImageUrl] 同款 3 次退避重试
     * （Gallery Site 509 / 上游异常）。失败返回 null。
     */
    private fun resolvePageUrl(gid: Long, token: String, page: Int): String? {
        for (attempt in 0 until 3) {
            if (attempt > 0 && !sleepQuietly(config.download.downloadDelay.toLong())) return null
            try {
                return galleryLookup.fetchImageUrl(gid, token, page)
            } catch (e: Exception) {
                logger.warn(
                    "Failed to resolve image URL for repair gid={} page={} (attempt {}): {}",
                    gid, page, attempt + 1, e.message
                )
            }
        }
        return null
    }

    /**
     * 修复拉取的字节结果：[bytes] 非 null = HTTP 成功；null 时 [detail] 说明原因
     * （HTTP 状态码或网络错误）。**绕过 URL 缓存**——修复必须拿源的新鲜字节，
     * 缓存里的可能正是待修复的损坏副本。
     */
    private class SourceFetch(val bytes: ByteArray?, val detail: String)

    /** 与 [downloadImage] 同款链路（共享会话 client、Referer、per-request 超时、509 退避），仅去缓存探针。 */
    private fun fetchImageFromSource(url: String): SourceFetch {
        // 与 ImageProxyController.siteReferer 同形：带尾斜杠的 origin 形态被
        // EH 图片宿主严格 Referer 校验接受，裸形态会 403。
        val referer = SiteUrl.getReferer() + "/"
        for (attempt in 0 until 3) {
            if (attempt > 0 && !sleepQuietly(config.download.downloadDelay.toLong())) {
                return SourceFetch(null, "interrupted during backoff")
            }
            try {
                val request = SiteRequestBuilder(url, referer).build()
                val call = okHttpClient.newCall(request)
                call.timeout().timeout(config.download.downloadTimeout, TimeUnit.MILLISECONDS)
                call.execute().use { response ->
                    if (response.code == 509) continue
                    if (response.isSuccessful) {
                        return SourceFetch(response.body?.bytes(), "ok")
                    }
                    return SourceFetch(null, "HTTP ${response.code}")
                }
            } catch (e: Exception) {
                return SourceFetch(null, e.message ?: e.javaClass.simpleName)
            }
        }
        return SourceFetch(null, "rate limited (509) after retries")
    }

    /**
     * P-S8 进度批量：页级进度只做内存累计（taskId → 最新 done），由
     * [DownloadProgressPersister] 每 1s 合并落库（每任务 findById+save 一次，
     * 守卫语义与旧逐页落库逐字一致：墓碑行跳过、暂停(0)/失败(4) 行跳过）。
     * 终态（完成/失败/取消/暂停收尾）、画廊完成化、删除、关停等路径在
     * [DownloadService] 各写盘点显式 flush/discard——进度绝不滞留内存跨终态。
     *
     * 断点续传/重启恢复语义不变：重启后从最近一次落库的 done 续跑，崩溃至多
     * 丢 1s 窗口的内存进度（受磁盘页文件断点续传兜底，无正确性影响）。
     */
    private fun persistProgress(task: DownloadTask, done: Int) {
        progressPersister.record(task.id, done)
    }

    /**
     * Idempotent entity update through a fresh load — guards the final save so
     * a finished worker cannot resurrect a deleted row.
     *
     * A7-1 worker 规则（§3.4）：墓碑行（deleted=true）一律跳过（含 cancelDownload
     * 的终态写——状态写不得复活墓碑）；worker 线程无 SecurityContext，只 bump
     * lastModified（state/error 是同步可见字段），绝不写 username。
     *
     * [skipIf]：条件写守卫（对最新加载的行求值，命中则整次跳过保存）。让出后的
     * 重入队用它防「已暂停(0)/取消(4)的行被重新写成待跑(1)」的并发覆盖。
     */
    private fun updateEntity(
        id: Long,
        skipIf: (DownloadInfoEntity) -> Boolean = { false },
        transform: (DownloadInfoEntity) -> Unit,
    ) {
        // SQLITE_BUSY_SNAPSHOT 重试：WAL 下只允许一个写者，读事务快照升级为写事务
        // 时另一连接已经写过就立即失败——busy_timeout 只等纯写锁，对这类冲突无效。
        // 并发写场景（启动恢复批量入队、进度落库、EH 探测写配置、定时任务）里这
        // 种失败是瞬时的，重试即可落地。**不能只打日志**：2026-12-10 实测重启后
        // 正在下载的行因 state=2 这一写撞上快照锁而没落库，UI 一直显示 Wait，
        // 看起来就像僵尸行没恢复——状态写失败必须兜住。
        var attempt = 0
        while (true) {
            try {
                downloadRepository.findById(id).ifPresent { e ->
                    if (e.deleted || skipIf(e)) return@ifPresent
                    transform(e)
                    // v4：worker 线程无 SyncClock 依赖问题（clock 是进程级单例、线程安全），
                    // 水位一律走服务器打戳。
                    e.lastModified = stamp()
                    downloadRepository.save(e)
                }
                return
            } catch (e: Exception) {
                if (e is CannotAcquireLockException && attempt < LOCK_RETRY_ATTEMPTS) {
                    attempt++
                    logger.debug(
                        "Transient lock updating download row id={}; retry {}/{}",
                        id, attempt, LOCK_RETRY_ATTEMPTS
                    )
                    Thread.sleep(30L * attempt)
                    continue
                }
                logger.warn("Failed to update download row id={}", id, e)
                return
            }
        }
    }

    /**
     * Transfer-rate sampler for one download task.
     *
     * Accumulates image bytes as pages land, then reports a sliding-window
     * average in **bytes/second** — the unit the WebSocket contract fixes for
     * `DownloadProgress.speed` (contracts/websocket-protocol.md §3.1). The
     * frontend used to fall back to pages/second because the server always
     * sent 0; pages are not a measure of transfer speed (page size varies by
     * an order of magnitude), so the number was meaningless.
     *
     * Window semantics: bytes are folded into the estimate once per
     * [WINDOW_MS]; a stale window (no traffic for [RESET_MS]) reports 0
     * instead of the last known rate, so a stalled download does not keep
     * claiming throughput. Thread-safe: page workers add concurrently from a
     * fixed pool, readers only take the accumulators.
     */
    internal class TransferRateSampler(
        /** Monotonic clock in milliseconds; injectable so the window logic is testable. */
        private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    ) {
        /** Total bytes written since the task started (monotonic). */
        private val totalBytes = AtomicLong(0)

        /** When [record] last ran — the only signal that distinguishes a slow page from an idle task. */
        private val lastActivity = AtomicLong(clock())

        /** Baseline for the current measurement window. */
        private val lastSampleTime = AtomicLong(clock())
        private val lastSampleBytes = AtomicLong(0)

        private val rate = AtomicLong(0)

        /** Records [count] freshly written image bytes. */
        fun record(count: Int) {
            if (count <= 0) return
            totalBytes.addAndGet(count.toLong())
            lastActivity.set(clock())
        }

        /**
         * Returns the throughput estimate in bytes/second.
         *
         * Idleness is judged by **time since the last [record]**, not by the
         * window span: progress frames are emitted once per completed page, so
         * a slow page legitimately spans many seconds and must still produce a
         * rate. An earlier version reset on window span and therefore threw
         * away every byte of any page slower than the reset threshold,
         * reporting 0 forever ("Fetching…" stuck in the UI).
         */
        fun sample(): Long {
            val now = clock()
            val total = totalBytes.get()

            // Truly idle: nothing written for RESET_MS → the previous rate no
            // longer describes the transfer, so stop claiming throughput.
            if (now - lastActivity.get() >= RESET_MS) {
                lastSampleTime.set(now)
                lastSampleBytes.set(total)
                rate.set(0)
                return 0
            }

            val span = now - lastSampleTime.get()
            if (span < WINDOW_MS) return rate.get()

            val delta = total - lastSampleBytes.get()
            lastSampleTime.set(now)
            lastSampleBytes.set(total)

            val computed = delta * 1000 / span
            // Seed with the first real measurement; smooth afterwards so the
            // label does not flicker between frames.
            val previous = rate.get()
            val smoothed = if (previous == 0L) computed else (previous + computed) / 2
            rate.set(smoothed)
            return smoothed
        }

        private companion object {
            /** Minimum span before a new estimate is folded in. */
            const val WINDOW_MS = 500L

            /** No page written for this long → report 0 rather than a stale rate. */
            const val RESET_MS = 5_000L
        }
    }

    /**
     * 启动速率采样节拍器：worker 存活期间每 [PROGRESS_TICK_MS] 补发一帧
     * `state=2` 采样帧（done 取当前累计值），让 UI 的「当前速度」持续刷新。
     *
     * 为什么需要：页进度帧由 [downloadPage] 在**每页完成**时发布。慢页或页数很少
     * 的画廊可能数秒才有一帧，速率标签会长时间停在旧值；更糟的是首帧之前
     * 界面只能显示占位文案。节拍器把「采样」与「页完成」解耦。
     *
     * 帧仍走 [DownloadProgressThrottler] 合帧，因此不会放大实际推送量；任务停止
     * 或结束时由调用方取消（`finally` 段），无遗留定时任务。
     */
    private fun scheduleProgressTicker(
        task: DownloadTask,
        done: AtomicInteger,
        totalPages: Int,
    ): ScheduledFuture<*> = PROGRESS_TICKER.scheduleWithFixedDelay({
        try {
            // 停止/让出后不再上报（终态与让出进度帧由收尾路径负责，避免竞态覆盖）。
            if (!task.isAborted() && !task.yieldedSlot.get()) {
                publishProgress(task, 2, done.get(), totalPages)
            }
        } catch (e: Exception) {
            // 采样帧失败绝不能影响下载本身。
            logger.debug("Progress ticker failed for gid={}: {}", task.gid, e.message)
        }
    }, PROGRESS_TICK_MS, PROGRESS_TICK_MS, TimeUnit.MILLISECONDS)

    private fun publishProgress(task: DownloadTask, state: Int, done: Int, total: Int) {
        eventPublisher.publishEvent(DownloadProgress(
            gid = task.gid,
            state = state,
            downloaded = done,
            total = total,
            // state 2 = DOWNLOADING (same literals used throughout this file);
            // only a live transfer has a meaningful throughput figure.
            speed = if (state == 2) task.transfer.sample() else 0,
            label = task.label
        ))
    }

    /**
     * Fetches the total page count via anotherviewer-core's GalleryDetailParser
     * (SiteEngine.getGalleryDetail). Returns null when the upstream call fails —
     * callers must NOT treat that as a 1-page gallery.
     */
    /**
     * 页面请求节流：交由全局 [EhTrafficGovernor] 按真实用户节奏放行。
     * 返回 false 表示等待被中断（调用方应尽快退出）。
     */
    private fun pacePageRequest(kind: String, gid: Long): Boolean =
        governor?.acquirePage(kind, gid) ?: true

    /** 图片字节流节流：风控期固定 10 秒一张（[EhTrafficGovernor.acquireImage]）。 */
    private fun paceImageRequest(gid: Long, url: String): Boolean =
        governor?.acquireImage(gid, url) ?: true

    private fun isBanActive(): Boolean =
        availability.bannedUntilMs() > System.currentTimeMillis()

    /** 页任务/请求前快速短路：用户暂停、本任务已见封禁或全局封禁期内都不再打上游。 */
    private fun isStopped(task: DownloadTask): Boolean {
        if (task.isAborted()) return true
        if (isBanActive()) {
            task.banDetected.set(true)
            return true
        }
        return false
    }

    private fun scheduleResumeAfterBan() {
        if (!banResumeScheduled.compareAndSet(false, true)) return
        val delay = (availability.bannedUntilMs() - System.currentTimeMillis())
            .coerceIn(15_000L, 24L * 60 * 60 * 1000)
        try {
            delayedScheduler.schedule({
                banResumeScheduled.set(false)
                resumeDownloadsAfterBan()
            }, delay, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // 关停过程中（delayedScheduler 已 shutdown）：复位标志，别让后续封禁再也排不上续跑。
            banResumeScheduled.set(false)
            logger.debug("Post-ban resume not scheduled: {}", e.message)
            return
        }
        logger.info("EH 封禁：{} ms 后自动续跑排队下载", delay)
    }

    /**
     * P0-1 后续：站点熔断冷却到期后自动排定续跑被门控的下载（镜像 [scheduleResumeAfterBan]，
     * 独立 [siteResumeScheduled] 单飞）。延迟取 [EhAvailabilityService.siteDownUntilMs] 减当前
     * 时刻，钳制在 15s~24h。注意：冷却可能被半开探测失败延长——定时器提前到期时，
     * [resumeDownloadsAfterBan] 的 isBlocked 重排分支会接住（按新到期时刻重排）。
     */
    private fun scheduleResumeAfterSiteDown() {
        if (!siteResumeScheduled.compareAndSet(false, true)) return
        val delay = (availability.siteDownUntilMs() - System.currentTimeMillis())
            .coerceIn(15_000L, 24L * 60 * 60 * 1000)
        try {
            delayedScheduler.schedule({
                siteResumeScheduled.set(false)
                resumeDownloadsAfterBan()
            }, delay, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // 关停过程中（delayedScheduler 已 shutdown）：复位标志，别让后续熔断再也排不上续跑。
            siteResumeScheduled.set(false)
            logger.debug("Post-site-down resume not scheduled: {}", e.message)
            return
        }
        logger.info("站点熔断：{} ms 后自动续跑排队下载", delay)
    }

    /**
     * 封禁/熔断到期后自动续跑：重启带封禁/熔断标记的行与页数抓取失败的孤儿行，
     * 不碰用户手动暂停/取消的行。internal 供单测直接调用。
     *
     * P0-1 后续：仍被阻断时按类型重排——封禁用 [scheduleResumeAfterBan]、站点熔断用
     * [scheduleResumeAfterSiteDown]（续跑定时器可能因冷却被半开探测失败延长而提前
     * 到期，此分支接住并按新到期时刻重排）。
     */
    internal fun resumeDownloadsAfterBan() {
        if (availability.isBlocked()) {
            if (availability.bannedUntilMs() > System.currentTimeMillis()) {
                scheduleResumeAfterBan()
            } else {
                scheduleResumeAfterSiteDown()
            }
            return
        }
        val rows = (downloadRepository.findByStateAndDeletedFalse(0) +
            downloadRepository.findByStateAndDeletedFalse(4))
            .filter {
                it.error?.contains("banned", ignoreCase = true) == true ||
                    // P0-1 后续：熔断冷却期被门控的行（state=0 + 前缀标记）——熔断
                    // 到期解除的时刻就是天然续跑点，与封禁标记行一起接回。注意刻意
                    // 不含 "Download incomplete" 前缀：熔断解除时点 state=4 的
                    // incomplete 行可能成批存在，此路径无上限，喂大族会对死站点重燃
                    // 全量空转（P0-2 启动恢复限量 500 行的哲学）；incomplete 行由
                    // [recoverOrphanedDownloads] 既有 state=4 过滤在下次重启接回。
                    it.error?.startsWith(ERROR_SITE_DOWN_PREFIX) == true ||
                    // 页数抓取失败的孤儿行：失败若发生在封禁窗口内，封禁解除的
                    // 时刻就是天然重试点——与带封禁标记的行一起重抓页数。再失败
                    // 则落回同前缀 state=4；定时器每次封禁到期只触发一次，不成环。
                    it.error?.startsWith(ERROR_PAGE_COUNT_PREFIX) == true
            }
        if (rows.isEmpty()) return
        logger.info("EH 恢复可达：自动续跑 {} 个下载（封禁/熔断中断、页数抓取失败）", rows.size)
        for (row in rows) {
            runCatching { startDownload(row.id) }
                .onFailure { logger.warn("自动续跑下载 {} 失败：{}", row.id, it.message) }
        }
    }

    private fun fetchPageCount(task: DownloadTask): Int? {
        val gid = task.gid
        val token = task.token
        for (attempt in 0 until 3) {
            if (isStopped(task)) return null
            if (attempt > 0 && !sleepQuietly(config.download.downloadDelay.toLong())) return null
            if (!pacePageRequest("page_count", gid)) return null
            val count = try {
                galleryLookup.fetchPageCount(gid, token)
            } catch (e: Exception) {
                if (availability.onDownloadBan(e.message) || isBanActive()) {
                    task.banDetected.set(true)
                    logger.warn("EH banned while fetching page count for gid={}", gid)
                    return null
                }
                // 软阻断自愈：空 200 签名 → 清除残留 igneous，下次重试改身份-only 重新 bootstrap。
                sessionManager.purgeIgneousOnSoftBlock(e.message)
                // P2-1：首次原样打印（含异常栈），窗口内重复只计数进汇总。
                if (anomalyAggregator.report("gid=$gid", DownloadAnomalyAggregator.FORM_PAGE_COUNT)) {
                    logger.warn("Failed to fetch page count for gid=$gid (attempt ${attempt + 1})", e)
                }
                null
            }
            if (count != null && count > 0) return count
        }
        return null
    }

    /**
     * Fetches the image URL for a 1-based gallery page via GalleryPageParser.
     * Backs off on Gallery Site 509 rate limiting.
     */
    private fun fetchImageUrl(task: DownloadTask, page: Int): String? {
        var lastError: String? = null
        for (attempt in 0 until IMAGE_URL_FETCH_ATTEMPTS) {
            if (isStopped(task)) return null
            if (attempt > 0 && !sleepQuietly(config.download.downloadDelay.toLong())) return null
            if (!pacePageRequest("page_url", task.gid)) return null
            val url = try {
                galleryLookup.fetchImageUrl(task.gid, task.token, page)
            } catch (e: Exception) {
                if (availability.onDownloadBan(e.message) || isBanActive()) {
                    task.banDetected.set(true)
                    logger.warn("EH banned while fetching image URL for gid={} page={}", task.gid, page)
                    return null
                }
                lastError = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                // 软阻断自愈：空 200 签名 → 清除残留 igneous，下次重试改身份-only 重新 bootstrap。
                sessionManager.purgeIgneousOnSoftBlock(e.message)
                // P2-1：attempt n/N 与 after-N-attempts 共用同一 key（gid+fetchImageUrl），
                // 首次原样打印，窗口内重复只计数进汇总。
                if (anomalyAggregator.report("gid=${task.gid}", DownloadAnomalyAggregator.FORM_IMAGE_URL, page)) {
                    logger.warn(
                        "Failed to fetch image URL for gid={} page={} (attempt {}/{}): {}",
                        task.gid, page, attempt + 1, IMAGE_URL_FETCH_ATTEMPTS, lastError,
                    )
                }
                // 保留异常作为最后一次失败原因，不能被下面的「无 URL」占位覆盖。
                continue
            }
            if (url != null) return url
            lastError = "galleryLookup returned no URL"
        }
        // 之前这里静默返回 null：整页丢失且没有页级原因（线上 9223 那种最后
        // 一页消失无日志）。3 次都失败时必须留下带 gid/page 与最后原因的 WARN。
        // P2-1：与上面 attempt WARN 同 key（同一页的 attempt 耗尽是同一失败的延续），
        // 首次原样打印，窗口内重复只计数。
        if (anomalyAggregator.report("gid=${task.gid}", DownloadAnomalyAggregator.FORM_IMAGE_URL, page)) {
            logger.warn(
                "Failed to fetch image URL for gid={} page={} after {} attempts (last: {})",
                task.gid, page, IMAGE_URL_FETCH_ATTEMPTS, lastError ?: "unknown error",
            )
        }
        return null
    }

    /**
     * Downloads image bytes with the shared session client. Honors
     * [SiteCoreConfigProperties.DownloadProperties.downloadTimeout] per request
     * and backs off on 509 responses.
     *
     * 瞬时失败（超时/EOF/SSL/socket reset/curl exited 等 IOException、HTTP 429、
     * 5xx、509、空 body）都走到 [IMAGE_DOWNLOAD_ATTEMPTS] 次；其余 4xx 与封禁
     * 立即返回 null，绝不把异常抛给上层页任务。每次尝试前仍检查暂停/封禁标志，
     * 并经过 [paceImageRequest] 节拍。
     */
    private fun downloadImage(task: DownloadTask, url: String, useCache: Boolean = true): ByteArray? {
        val gid = task.gid
        if (useCache) {
            val cached = imageCacheService.getCachedImage(url)
            if (cached != null) return cached
        }

        var lastError: String? = null
        for (attempt in 0 until IMAGE_DOWNLOAD_ATTEMPTS) {
            if (isStopped(task)) return null
            if (attempt > 0) {
                val backoff = maxOf(config.download.downloadDelay.toLong(), IMAGE_RETRY_BACKOFF_MS)
                if (!sleepQuietly(backoff)) return null
            }
            // 风控期：每张图片字节流（含重试）都过 10s/张的全局闸。
            if (!paceImageRequest(gid, url)) return null
            try {
                val request = SiteRequestBuilder(url, SiteUrl.getReferer()).build()
                val call = okHttpClient.newCall(request)
                call.timeout().timeout(config.download.downloadTimeout, TimeUnit.MILLISECONDS)
                call.execute().use { response ->
                    if (response.code == 509) {
                        lastError = "HTTP 509"
                        logger.warn(
                            "Image download rate limited HTTP 509 from {} (attempt {}/{})",
                            url, attempt + 1, IMAGE_DOWNLOAD_ATTEMPTS,
                        )
                        continue
                    }
                    if (response.isSuccessful) {
                        val bytes = response.body?.bytes()
                        // 空响应体在 OkHttp 里是 ByteArray(0) 而不是 null：同样按瞬时失败重试，
                        // 否则会被 V 门直接拒收（V1_MAGIC）而拿不到下一次重试机会。
                        if (bytes == null || bytes.isEmpty()) {
                            lastError = "empty response body (HTTP ${response.code})"
                            logger.warn(
                                "Image download from {} had empty body (attempt {}/{})",
                                url, attempt + 1, IMAGE_DOWNLOAD_ATTEMPTS,
                            )
                            return@use
                        }
                        return bytes
                    }
                    if (response.code == 429 || response.code >= 500) {
                        lastError = "HTTP ${response.code}"
                        logger.warn(
                            "Transient image download HTTP {} from {} (attempt {}/{})",
                            response.code, url, attempt + 1, IMAGE_DOWNLOAD_ATTEMPTS,
                        )
                        return@use
                    }
                    // 其余 4xx（403/404 等）是永久错误：同一 URL 原地重试没有意义。
                    logger.warn("Permanent image download HTTP {} from {}; not retrying", response.code, url)
                    return null
                }
            } catch (e: Exception) {
                if (availability.onDownloadBan(e.message) || isBanActive()) {
                    task.banDetected.set(true)
                    logger.warn("EH banned while downloading image for gid={}", gid)
                    return null
                }
                if (isStopped(task)) return null
                // 超时 / Socket closed / unexpected EOF / SSL / "curl exited NN"
                // 等瞬时异常都走完剩余尝试；有界 3 次，绝不向上抛。
                lastError = "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
                logger.warn(
                    "Failed to download image from {} (attempt {}/{}): {}",
                    url, attempt + 1, IMAGE_DOWNLOAD_ATTEMPTS, lastError, e,
                )
            }
        }
        logger.warn(
            "Failed to download image from {} after {} attempts for gid={} (last: {})",
            url, IMAGE_DOWNLOAD_ATTEMPTS, gid, lastError ?: "unknown error",
        )
        return null
    }

    private fun sleepQuietly(ms: Long): Boolean {
        if (ms <= 0) return true
        return try {
            Thread.sleep(ms)
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** [readProgress] 由 [listDownloads] 经 history 行批量填入；单行读（getDownloadInfo）保持 null。 */
    private fun DownloadInfoEntity.toItem(readProgress: Int? = null) = DownloadItem(
        id = id,
        gid = gid,
        token = token,
        title = title,
        titleJpn = titleJpn,
        thumb = thumb,
        category = category,
        state = state,
        total = total,
        done = done,
        label = label,
        // The server's absolute download path is never exposed to clients.
        downloadDir = null,
        error = error,
        readProgress = readProgress,
        uploader = uploader,
        pages = pages
    )

    override fun destroy() {
        // 先标记系统关停：停止收尾把 state=0 写成可自动恢复的关停暂停，与用户手动暂停区分。
        tasks.values.forEach { it.shutdownRequested.set(true) }
        tasks.values.forEach { it.requestStop() }
        workerPool.shutdownNow()
        // 停掉延迟动作（自动重试/启动恢复）：关停后不该再有任务被排进来。
        delayedScheduler.shutdownNow()
        tasks.values.forEach { it.pageExecutor.shutdownNow() }
        // P-S8 批量：关停兜底——把全部在途内存进度立即落库（批量件自身 destroy
        // 亦会 flushAll，双保险幂等）。
        progressPersister.flushAll()
    }

    companion object {
        /**
         * 取消后写入的 error 标记。
         *
         * 取消把行置为 `state = 4`（与「失败」同值），因此这个字符串是唯一能区分
         * 「用户主动取消、文件仍在盘上」与「下载真失败」的信号。拉黑清理依赖它，
         * 避免把刚取消的行再次提议删除。
         */
        const val ERROR_CANCELLED = "Cancelled"

        /** 下载期 EH 封禁暂停写入的 error 标记（含 "banned"，恢复/续跑据此筛选）。 */
        const val ERROR_BANNED = "EH temporarily banned; auto-resume after ban"

        /**
         * P0-1 后续：站点熔断冷却期被门控的行（state=0）写入的 error 固定前缀。
         * [scheduleResumeAfterSiteDown] 续跑定时器与 [resumeDownloadsAfterBan] /
         * [recoverOrphanedDownloads] 启动恢复的过滤据此前缀识别可自动续跑的行——
         * 熔断期被门控的行在冷却到期后由定时器/启动恢复接回，不再等用户手动重试。
         */
        internal const val ERROR_SITE_DOWN_PREFIX = "EH_SITE_DOWN:"

        /** 熔断冷却期被门控行的完整 error 文本（带 [ERROR_SITE_DOWN_PREFIX] 前缀，恢复过滤按前缀匹配）。 */
        internal const val ERROR_SITE_DOWN = "$ERROR_SITE_DOWN_PREFIX site circuit cooldown; auto-resume"

        /**
         * 服务优雅关停（SIGTERM/systemctl stop/重启部署）中断在跑任务时写入的暂停标记；
         * 启动恢复据此自动续跑。用户手动暂停（pauseDownload）不写 error、不带此标记。
         */
        const val ERROR_SHUTDOWN_PAUSED = "EH_SHUTDOWN_PAUSED: service stopping; auto-resume on restart"

        /**
         * 「下载不完整」终态 error 的固定前缀。自动重试的延迟回调只认这个前缀
         * （state=4 也可能是用户取消 ERROR_CANCELLED，不能被重试复活）。
         * 无失败页记录时 error 仍是完整旧文案
         * `Download incomplete: X of Y pages completed`。
         */
        internal const val ERROR_INCOMPLETE_PREFIX = "Download incomplete: "

        /**
         * 「页数抓取失败」终态 error 的固定前缀。下载期页数抓取失败（封禁窗口/
         * 超时等上游瞬时故障）时 runDownload 写入 `此前缀 + " for gallery " + gid`。
         * 启动恢复（[recoverOrphanedDownloads]）与封禁解除自动续跑
         * （[resumeDownloadsAfterBan]）都按这个前缀认定该行可重新入队、恢复时
         * 重抓页数。
         *
         * 与 [ERROR_INCOMPLETE_PREFIX] 系的区分：页数失败行 total=0/done=0、
         * 从未进入下载阶段（页数本身未知），无法用「Download incomplete: X of
         * Y pages completed」表达；两类失败保持各自签名，各走各的恢复路径。
         */
        internal const val ERROR_PAGE_COUNT_PREFIX = "Failed to fetch page count"

        /** incomplete error 摘要的总长度上限（error 列 1024，留足余量给日志/UI）。 */
        private const val INCOMPLETE_ERROR_MAX_LENGTH = 200

        /**
         * 生成 incomplete 终态的 error：始终保持 [ERROR_INCOMPLETE_PREFIX] 旧前缀；
         * 仅当有页级失败记录时追加 `; failed pages: 1(V2_TAIL), 3(write failed)`。
         * 失败页按页号排序，整串超过 [INCOMPLETE_ERROR_MAX_LENGTH] 时截断并以
         * "..." 结尾（避免异常消息过长撑爆 error 列/UI）。
         */
        internal fun incompleteErrorMessage(
            completed: Int,
            totalPages: Int,
            failedPages: Map<Int, String>,
        ): String {
            val base = "$ERROR_INCOMPLETE_PREFIX$completed of $totalPages pages completed"
            if (failedPages.isEmpty()) return base
            val details = failedPages.entries
                .sortedBy { it.key }
                .joinToString(", ") { (page, reason) ->
                    "$page(${reason.replace(Regex("\\s+"), " ").trim()})"
                }
            val suffix = "; failed pages: $details"
            if (base.length + suffix.length <= INCOMPLETE_ERROR_MAX_LENGTH) return base + suffix
            val budget = INCOMPLETE_ERROR_MAX_LENGTH - base.length - 3
            if (budget <= "; failed pages: ".length + 3) return base
            return base + suffix.take(budget).trimEnd() + "..."
        }

        /** V 门拒收时同页内最多尝试次数（首次 + 换 URL 重取一次）。 */
        private const val V_GATE_PAGE_ATTEMPTS = 2

        /** 获取页图片 URL 的尝试次数。 */
        private const val IMAGE_URL_FETCH_ATTEMPTS = 3

        /** 下载单页图片字节的尝试次数（瞬时错误/429/5xx/509）。 */
        private const val IMAGE_DOWNLOAD_ATTEMPTS = 3

        /** 图片下载两次尝试之间的最小退避（毫秒）；与 download_delay 取较大者。 */
        private const val IMAGE_RETRY_BACKOFF_MS = 1_000L

        /** 队列优先级：续跑/缺口行（done>0、Download incomplete、banned）优先。 */
        internal const val PRIORITY_RESUME = 0

        /** 队列优先级：新入队行排在续跑行之后。 */
        internal const val PRIORITY_NEW = 1

        /**
         * P0-2：启动恢复每轮实际重新入队的孤儿排队行上限。
         *
         * 11k 行生产积压对死站点空转：无限全量重排意味着每次重启都把几千行
         * 注定再失败的行扔进队列，每行又烧一遍页级失败日志，队列永不收敛。
         * 每轮只取排序（同层剩余页数升序→gid 升序）后前这么多行，超出的行
         * 保持原态；已完成行离开孤儿集合后，下一批在下一轮自然浮现。
         */
        internal const val RECOVERY_BATCH_LIMIT = 500

        /**
         * 长画廊分片页数预算：一次取得画廊槽位最多提交并等待这么多页，片内任务
         * 全部完成后才在片边界决定继续下一片还是让出槽位（让出条件、状态机见
         * [runDownload]）。20 页在「一张约 10s」的节拍下约 1 分钟量级，长画廊因此
         * 不会独占唯一画廊槽数小时。
         */
        internal const val SLICE_PAGE_BUDGET = 20

        /**
         * 长画廊分片时长预算（毫秒）：片边界检查的后备上限，与页数预算取先到者
         * （典型节拍下页数预算先生效；慢页场景下由本上限约束单轮占用时长）。
         */
        internal const val SLICE_TIME_BUDGET_MS = 180_000L

        /** 跨页全选/批量单次解析的全集上限（9000+ 级规模安全；超限取前 N 条）。 */
        const val MAX_BATCH_IDS = 100_000

        /**
         * 页 worker 收尾的等待预算（分钟）。
         *
         * 每页 1 分钟、下限 10 分钟：10 秒/张的抓取节拍下单页约 10-20s，旧固定
         * 10 分钟只够约 50 页，几百页的画廊会被 `shutdownNow` 在收尾前打断，
         * 变成「每 10 分钟失败一次 + 60s 自动重试」的死循环（2026-12-13 线上）。
         * 页请求本身有 OkHttp 超时兜底，因此这里不需要额外上限。
         */
        internal fun pageExecutorWaitMinutes(totalPages: Int): Long =
            maxOf(10L, totalPages.toLong())

        /**
         * 启动恢复的延迟。
         *
         * 就绪事件之后还要给启动期的一次性写（TOFU 回填、目录索引、配置回喂）
         * 让几秒路，避免在同一时刻抢 SQLite 写锁。
         */
        private const val STARTUP_RECOVERY_DELAY_MS = 5_000L

        /** 多标签分隔（Android `splitSearchTags` 兼容：双空格起算，单空格属标签名）。 */
        private val MULTI_TAG_SEPARATOR = Regex("\\s{2,}")

        /** 关键词命中字段（标题/日文标题/标签串），正则与单词路径共用。 */
        private val MATCH_FIELDS: (TitleProjection) -> List<String> = {
            listOf(it.title ?: "", it.titleJpn ?: "", it.simpleTags ?: "")
        }

        /** 评论补抓单线程：串行，不与下载/巡检抢连接。 */
        private val COMMENT_EXECUTOR: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "download-comment-capture").apply { isDaemon = true }
        }

        /**
         * 速率采样节拍器：页进度帧只在每页完成时发一次，慢页会让「当前速度」
         * 长时间不刷新。这个调度器按 [PROGRESS_TICK_MS] 给活跃任务补发采样帧。
         */
        private val PROGRESS_TICKER: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "download-progress-ticker").apply { isDaemon = true }
            }

        /** 速率刷新间隔：比节流窗口（500ms）略长，避免与合帧互抢。 */
        private const val PROGRESS_TICK_MS = 1_000L

        /** 页文件基线 origin：服务端自己下载（文件完整性 Wave 2 S3）。 */
        private const val ORIGIN_DOWNLOADER = "downloader"
        /** 页文件基线 origin：修复覆写（文件完整性 Wave 3 S7）。 */
        private const val ORIGIN_HEAL = "heal"

        /** 池页文件名：`{4,}位数字.{扩展}`，与 DownloadDirIndex/BackfillService 索引口径一致。 */
        private val POOL_PAGE_NAME = Regex("^(\\d{4,})\\.(jpg|jpeg|png|gif|webp)$", RegexOption.IGNORE_CASE)

        /** 校验/封存口径的页文件：`{4,}位数字.任意扩展`（比 POOL_PAGE_NAME 宽——旧下载的异扩展名页也算数）。 */
        private val VERIFY_PAGE_NAME = Regex("^\\d{4,}\\..+")

        /** 筛选槽位持久化键（serverConfig KV，随备份自动导出）。 */
        const val KEY_FILTER_SLOTS = "download.filterSlots"

        const val MAX_FILTER_SLOTS = 20
        const val MAX_SLOT_NAME_LENGTH = 32
        const val MAX_SLOT_PATTERN_LENGTH = 256

        // 画廊并发边界：与 DownloadSettings 的 maxConcurrentGalleries 校验一致。
        private const val MIN_GALLERY_CONCURRENCY = 1
        private const val MAX_GALLERY_CONCURRENCY = 20

        /** 状态写撞上 SQLITE_BUSY_SNAPSHOT 时的重试次数（瞬时冲突，重试即落地）。 */
        private const val LOCK_RETRY_ATTEMPTS = 2
    }
}

/**
 * 下载失败后的自动重试策略。
 *
 * 抽成纯对象而非埋在 [DownloadService] 里，是为了让「第几次等多久、什么时候放弃」
 * 这条规则能直接被单测验证——它决定了几百页的大画廊会不会无限重试。
 *
 * 退避取线性（第 N 次等 N × 基准），不是指数：下载失败多半是瞬时的网络抖动或
 * 短时限流，1/2/3 分钟的梯度已经足够，指数退避会让第三次等到十几分钟后才跑。
 */
internal object AutoRetryPolicy {

    /** 基准退避：第 N 次重试等 N × 此值。 */
    const val BASE_DELAY_MS = 60_000L

    /**
     * 单行最多自动重试几次。
     *
     * 3 次足够扛过短暂抖动与限流，又不至于让一个真坏的文件无限重试、
     * 反复占满下载队列。
     */
    const val MAX_RETRIES = 3

    /**
     * 第 [attempt] 次重试的延迟；超出上限返回 null（调用方据此停止）。
     *
     * @param attempt 从 1 开始。
     */
    fun delayFor(attempt: Int): Long? {
        if (attempt < 1 || attempt > MAX_RETRIES) return null
        return BASE_DELAY_MS * attempt
    }
}

/**
 * P2-1：DownloadService 页级失败日志聚合器。
 *
 * DownloadService.kt 文件内的自包含类（不新增主源文件；类名刻意区别于同包
 * CurlSiteExecutor.kt 里的 CurlSiteAnomalyAggregator）。
 *
 * 线上背景：死站点空转 + 11k 行积压时，每个失败页会刷 3+ 条
 * "Failed to fetch image URL"（attempt 1/3..3/3、after 3 attempts）等 WARN，
 * 约 18 行/min 烧日志。聚合规则（全部确定性、可直接单测）：
 * - key = identity（如 "gid=1234567"）+ '|' + 失败形态（如 "fetchImageUrl"）；
 * - 5 分钟窗口内同一 key 首次出现：[report] 返回 true，调用方原样打印原始
 *   日志（原文不动、仍可 grep）；窗口内后续出现：返回 false，只计数不打印；
 * - 宿主周期刷新（DownloadService.onApplicationReady 挂 delayedScheduler
 *   每 60s 一次）：[flush] 为每个有计数的 key 产出一条汇总行（identity /
 *   页码范围 / 失败形态 / 累计次数）并清零计数；
 * - 过期：5 分钟无新失败的 key 在 [flush] 时移除（防内存无限增长）；过期后
 *   「复活」的 key 按全新 key 处理（首条重新全量打印）。
 *
 * 并发：report 可能被多个 workerPool 线程并发调用、flush 在 delayedScheduler
 * 单线程调用；所有状态变更都在 synchronized(entries) 内，无其它共享状态。
 * 注入时钟（[nowMs]）仅为单测能确定性地验证窗口/过期。
 */
internal class DownloadAnomalyAggregator(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /** 单 key 聚合条目：窗口锚点 + 最近出现时间 + 计数 + 出现过的页码范围。 */
    private class Entry(
        val windowStartMs: Long,
        var lastSeenMs: Long,
        var count: Int,
        var minPage: Int?,
        var maxPage: Int?,
    )

    private val entries = HashMap<String, Entry>()

    /**
     * 报告一次失败日志出现。
     *
     * @param identity key 成分一：业务标识（如 "gid=1234567" / "downloadId=123"）。
     * @param form 失败形态标识（见 companion 的 FORM_* 常量），与 identity 共同定 key。
     * @param page 本次失败涉及的页码（1-based）；画廊级失败（如抓页数）传 null。
     * @return true=本 key 窗口内首次出现，调用方应原样打印原始日志；
     *         false=窗口内后续出现，已只计数，调用方不要打印。
     */
    fun report(identity: String, form: String, page: Int? = null): Boolean {
        val now = nowMs()
        val key = "$identity|$form"
        synchronized(entries) {
            val existing = entries[key]
            if (existing == null || now - existing.windowStartMs >= WINDOW_MS) {
                // 新 key 或窗口已跨过 5 分钟：本条是「首次全量」，由调用方原样打印。
                entries[key] = Entry(now, now, 1, page, page)
                return true
            }
            existing.count++
            existing.lastSeenMs = now
            if (page != null) {
                val min = existing.minPage
                val max = existing.maxPage
                if (min == null || page < min) existing.minPage = page
                if (max == null || page > max) existing.maxPage = page
            }
            return false
        }
    }

    /**
     * 周期刷新（宿主每 60s 调一次）：为每个有计数的 key 产出一条汇总行并清零
     * 计数；同时移除已静默 [WINDOW_MS] 的 key（自然过期，防内存增长）。
     *
     * @return 待打印的汇总行；空列表表示本轮无事可做。
     */
    fun flush(): List<String> {
        val now = nowMs()
        val lines = mutableListOf<String>()
        synchronized(entries) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (key, entry) = iterator.next()
                if (now - entry.lastSeenMs >= WINDOW_MS) {
                    // 5 分钟无新失败：自然过期移除。
                    iterator.remove()
                    continue
                }
                if (entry.count > 0) {
                    lines.add(summaryLine(key, entry))
                    entry.count = 0
                }
            }
        }
        return lines
    }

    /** 测试观测口：当前存活的 key 数。 */
    internal fun keyCount(): Int = synchronized(entries) { entries.size }

    private fun summaryLine(key: String, entry: Entry): String {
        val identity = key.substringBefore('|')
        val form = key.substringAfter('|')
        val min = entry.minPage
        val max = entry.maxPage
        val pages = when {
            min == null || max == null -> "-"
            min == max -> min.toString()
            else -> "$min-$max"
        }
        return "失败汇总(5min窗): $identity 页 $pages 形态=$form 累计 ${entry.count} 条"
    }

    companion object {
        /** 聚合窗口（毫秒）：窗口内每 key 至多一条原始全量日志。 */
        const val WINDOW_MS = 5 * 60_000L

        /** 刷新周期（秒）：宿主挂 delayedScheduler 周期排定。 */
        const val FLUSH_INTERVAL_SECONDS = 60L

        /** 失败形态：抓页数失败（Failed to fetch page count）。 */
        const val FORM_PAGE_COUNT = "fetchPageCount"

        /** 失败形态：页图片 URL 抓取失败（含 attempt n/N 与 after-N-attempts 两种形态）。 */
        const val FORM_IMAGE_URL = "fetchImageUrl"

        /** 失败形态：页级失败记录（Page failed for）。 */
        const val FORM_PAGE_FAILED = "pageFailed"

        /** 失败形态：自动重试耗尽放弃（Download ... giving up）。 */
        const val FORM_AUTO_RETRY_EXHAUSTED = "autoRetryExhausted"
    }
}
