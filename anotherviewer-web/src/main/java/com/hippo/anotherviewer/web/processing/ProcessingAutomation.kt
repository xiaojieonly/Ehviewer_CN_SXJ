package com.hippo.anotherviewer.web.processing

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.DownloadProgress
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.processing.ep.CapabilityMapper
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.service.DownloadDirIndex
import com.hippo.anotherviewer.web.service.ServerConfigService
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * 处理自动化编排（W2 C4，手册 §2/§5/§11 D7/D9）：
 *
 * - **下载完成触发**：[onDownloadProgress] 监听 `DownloadProgress(state=3)`，
 *   总闸 = `processing.enabled` && `processing.automation_enabled`（D7）；默认类型
 *   取 `processing.default_type`，经 [CapabilityMapper.resolve] 无映射 → INFO 跳过；
 *   该 gid 已有活跃任务 → INFO 跳过；随后整页区间 submitGallery（DOWNLOAD_AUTO）。
 * - **定期补跑**：[periodicScan] 心跳（yml scan-interval-ms，默认 60s，D9），距
 *   serverConfig `processing.automation_last_scan` ≥ `periodic_interval_minutes`
 *   才执行，执行前先写 lastScan=now；扫下载库 state=3 存活行，逐 gallery 估算页数、
 *   算未处理页（store.findCompletedPages ∪ enhanced 文件存在），空缺才提交
 *   （SCHEDULED）；**每轮至多提交 3 个 gallery**（[MAX_SUBMITS_PER_SCAN]，防雪崩）。
 * - **启动对账**（手册 §5.4）：[reconcileAtStartup] 调 store.markInterruptedAtStartup()
 *   把遗留 PENDING/PROCESSING 行诚实标失败（EP_INTERRUPTED），补跑交给定时器。
 *
 * 线程上下文（A7/D17）：两个入口都跑在下载 worker / 调度线程——**不触碰
 * SecurityContext**；处理器整体吞异常（catch INFO/WARN），绝不毒化下载完成路径
 * 与调度线程。
 */
@Component
class ProcessingAutomation(
    private val service: ImageProcessingService,
    private val store: ProcessingTaskStore,
    private val serverConfig: ServerConfigService,
    private val downloadRepository: DownloadInfoRepository,
    private val config: SiteCoreConfigProperties,
    private val mapper: CapabilityMapper,
    /** App 推送下载目录索引（页数估算的最可靠来源）；测试可注入 mock/null。 */
    private val downloadDirIndex: DownloadDirIndex? = null,
) {
    private val logger = LoggerFactory.getLogger(ProcessingAutomation::class.java)

    /**
     * 已因「输入缺失」跳过提交的 gid → 最近一次判定时间。仅在状态变化
     * （开始跳过/恢复可提交）时打日志，避免每轮扫描重复刷屏；上限
     * [MAX_MISSING_INPUT_LOG_ENTRIES] 防长期运行无限增长（超限时整体清空重来，
     * 最坏多打一轮日志，无正确性影响）。
     */
    private val missingInputSkippedAt = ConcurrentHashMap<Long, Long>()

    /** 启动对账（手册 §5.4）：对账失败只 WARN，不得阻断应用启动。 */
    @PostConstruct
    fun reconcileAtStartup() {
        try {
            val interrupted = store.markInterruptedAtStartup()
            if (interrupted > 0) {
                logger.info(
                    "Processing startup reconciliation: {} interrupted task(s) marked FAILED/EP_INTERRUPTED",
                    interrupted,
                )
            }
        } catch (e: Exception) {
            logger.warn("Processing startup reconciliation failed (non-fatal): {}", e.message)
        }
    }

    /**
     * 下载完成（state==3）自动处理。DownloadService 的 worker 线程发布事件——
     * 本处理器整体吞异常（含 submitGallery 的 "No pages to process"），不毒化
     * 下载完成路径。
     */
    @EventListener
    fun onDownloadProgress(event: DownloadProgress) {
        try {
            if (event.state != DOWNLOAD_STATE_FINISHED) return
            if (event.total <= 0) return
            // D7 总闸：处理总开关 && 下载完成自动处理开关（并入一个键，不单设）。
            if (!serverConfig.getBoolean(PROCESSING_ENABLED_KEY, false)) return
            if (!serverConfig.getBoolean(ServerConfigService.KEY_AUTOMATION_ENABLED, false)) return
            val type = resolveDefaultType() ?: return
            if (service.getActiveTasks().any { it.galleryId == event.gid }) {
                logger.info("Processing automation: gallery {} already has an active task; skipping", event.gid)
                return
            }
            val options = defaultOptions(type)
            val taskId = service.submitGallery(
                galleryId = event.gid,
                pages = 0 until event.total,
                options = options,
                trigger = ProcessingTrigger.DOWNLOAD_AUTO,
                force = false,
            )
            logger.info(
                "Processing automation: gallery {} download finished → task {} ({}×{} pages)",
                event.gid, taskId, event.total, options.type,
            )
        } catch (e: Exception) {
            logger.info(
                "Processing automation: auto submit for gallery {} skipped ({}: {})",
                event.gid, e.javaClass.simpleName, e.message,
            )
        }
    }

    /**
     * 定期补跑心跳（D9）：fixedDelay 心跳便宜，真正触发频率由 serverConfig
     * last_scan + interval_minutes 控制。任何异常只 WARN，不毒化调度线程。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.processing.automation.scan-interval-ms:60000}")
    fun periodicScan() {
        try {
            if (!serverConfig.getBoolean(ServerConfigService.KEY_PERIODIC_ENABLED, false)) return
            val now = System.currentTimeMillis()
            // D9：间隔分钟数下限 15（手册 §4 settings 契约 min 15）。
            val intervalMinutes = serverConfig
                .getLong(ServerConfigService.KEY_PERIODIC_INTERVAL, DEFAULT_INTERVAL_MINUTES)
                .coerceAtLeast(15)
            val lastScan = serverConfig.getLong(ServerConfigService.KEY_AUTOMATION_LAST_SCAN, 0L)
            if (now - lastScan < intervalMinutes * 60_000L) return
            // 执行前先写 lastScan=now：即使本轮中途抛错，下轮也要等完整 interval
            // （防连续失败时疯狂重扫）。
            serverConfig.set(ServerConfigService.KEY_AUTOMATION_LAST_SCAN, now.toString())
            scanAndSubmit()
        } catch (e: Exception) {
            logger.warn("Processing periodic scan failed (non-fatal): {}", e.message)
        }
    }

    /** 一轮补跑扫描：逐 gallery 提交，至多 [MAX_SUBMITS_PER_SCAN] 个（防雪崩）。 */
    private fun scanAndSubmit() {
        val type = resolveDefaultType() ?: return
        val options = defaultOptions(type)
        val finished = downloadRepository.findByStateAndDeletedFalse(DOWNLOAD_STATE_FINISHED)
        var submitted = 0
        for (row in finished) {
            if (submitted >= MAX_SUBMITS_PER_SCAN) break
            try {
                val gid = row.gid
                if (service.getActiveTasks().any { it.galleryId == gid }) continue
                val total = estimatePageCount(row)
                if (total <= 0) continue
                // D8：历史 COMPLETED 页 ∪ enhanced 文件已存在，任一命中即已处理；
                // 全部已处理 → 零提交（不产生空任务行）。
                val done = runCatching { store.findCompletedPages(gid, type) }
                    .onFailure {
                        logger.warn("Dedup lookup failed for gallery {} (fail-open): {}", gid, it.message)
                    }
                    .getOrDefault(emptySet())
                val hasGap = (0 until total).any { page ->
                    page !in done && !Files.exists(enhancedPageFile(gid, page, options.outputFormat))
                }
                if (!hasGap) {
                    // 全部页已处理：清掉「输入缺失」去重标记（不打 re-enabled 日志，
                    // 避免无提交的噪声）；以后若再次出现缺口且输入仍缺失，还能再报一次。
                    missingInputSkippedAt.remove(gid)
                    continue
                }
                // 问题 C：下载行 state=3 并不保证输入页文件还在磁盘上（被清理/从未
                // 推送成功）。输入不可用却提交，只会生成一个必然立刻失败的 proc 任务
                // 并持续制造写穿噪声——提交前先确认确有可处理输入。
                if (!hasProcessableInput(gid, total)) {
                    noteMissingInputSkipped(gid, total)
                    continue
                }
                if (missingInputSkippedAt.remove(gid) != null) {
                    logger.info("Processing periodic scan: gallery {} has processable input again; re-enabled", gid)
                }
                val taskId = service.submitGallery(
                    galleryId = gid,
                    pages = 0 until total,
                    options = options,
                    trigger = ProcessingTrigger.SCHEDULED,
                    force = false,
                )
                submitted++
                logger.info(
                    "Processing periodic scan: gallery {} → task {} ({} pages, {} pending)",
                    gid, taskId, total, type,
                )
            } catch (e: Exception) {
                logger.info(
                    "Processing periodic scan: gallery {} skipped ({}: {})",
                    row.gid, e.javaClass.simpleName, e.message,
                )
            }
        }
    }

    /**
     * 默认处理类型（serverConfig `processing.default_type`）：枚举名未知或
     * [CapabilityMapper.resolve] 无映射 → INFO 跳过（D7，null = 不触发）。
     */
    private fun resolveDefaultType(): ProcessingType? {
        val name = serverConfig.get(KEY_DEFAULT_TYPE, DEFAULT_TYPE).trim()
        val type = runCatching { ProcessingType.valueOf(name) }.getOrNull()
        if (type == null) {
            logger.info("Processing automation: unknown default_type '{}'; skipping", name)
            return null
        }
        if (mapper.resolve(type) == null) {
            logger.info("Processing automation: default type {} has no EntryPoint mapping; skipping", type)
            return null
        }
        return type
    }

    /** 提交选项：类型 + serverConfig 的 output_format / output_quality。 */
    private fun defaultOptions(type: ProcessingType): ProcessingOptions = ProcessingOptions(
        type = type,
        outputFormat = serverConfig.get(KEY_OUTPUT_FORMAT, DEFAULT_OUTPUT_FORMAT).trim()
            .ifEmpty { DEFAULT_OUTPUT_FORMAT },
        quality = serverConfig.get(KEY_OUTPUT_QUALITY, DEFAULT_OUTPUT_QUALITY).trim()
            .toIntOrNull() ?: DEFAULT_QUALITY,
    )

    /**
     * 页数估算（手册 §5.2）：最可靠来源是磁盘上实际存在的推送页文件数
     * （[DownloadDirIndex.pageCount]——处理输入正是这些文件）；索引未命中回落
     * 下载行快照（GalleryInfoBase.pages 画廊页数，其次 total 下载进度总数）。
     */
    private fun estimatePageCount(row: DownloadInfoEntity): Int {
        val indexed = downloadDirIndex?.pageCount(row.gid) ?: 0
        return when {
            indexed > 0 -> indexed
            row.pages > 0 -> row.pages
            else -> row.total
        }
    }

    /**
     * 输入是否存在守卫（问题 C）。判定：
     * - [downloadDirIndex] 为 null（未接入索引的旧装配/单测）→ 无从得知磁盘输入，
     *   按旧行为放行（不误伤）；
     * - 索引里已有页（`pageCount > 0`）→ 处理输入正是这些推送文件，必有输入；
     * - 索引未命中页数（0）→ 只有「下载根目录下存在该 gid 目录且其中有
     *   ≥4 位数字前缀、常见扩展名的页文件」才算有输入。这里覆盖索引尚未刷新
     *   （例如下载刚完成、索引 TTL 未到）但文件已落盘的正常场景，避免误跳过。
     * - 另外 [ImageProcessingService.resolveInputImage] 还支持回落到
     *   `{cachePath}/{gid}/{page}.{ext}`（0-based、无前导零）的缓存原图；这类
     *   输入也算数，避免「索引为空 + 只有缓存原图」时误跳过。
     */
    private fun hasProcessableInput(gid: Long, total: Int): Boolean {
        val index = downloadDirIndex ?: return true
        if (index.pageCount(gid) > 0) return true
        val dir = index.dirFor(gid)
        if (dir != null && countPushedPageFiles(dir, total) > 0) return true
        return hasCachedOriginalInput(gid, total)
    }

    /**
     * 统计本地下载目录里可被 [ImageProcessingService.resolveInputImage] 识别的
     * 页文件数（只数不解析内容）：文件名 `^(\\d{4,})\\.(jpg|jpeg|png|gif|webp)$`
     * （大小写不敏感，与 DownloadDirIndex 的 `^(\\d{4,})\\.(.+)$` + EXT_ORDER 同口径），
     * 文件名页号是 1-based 且落在本次提交区间 `1..total` 内，且必须是普通文件
     * （同名子目录不算）；目录不存在/不可读返回 0。
     */
    private fun countPushedPageFiles(dir: File, total: Int): Int {
        if (total <= 0) return 0
        val names = try {
            dir.list()
        } catch (e: SecurityException) {
            return 0
        } ?: return 0
        var count = 0
        for (name in names) {
            val pageNo = PUSHED_PAGE_FILE.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (pageNo in 1..total && File(dir, name).isFile) count++
        }
        return count
    }

    /**
     * 缓存原图回落：`{cachePath}/{gid}/{page}.{jpg|jpeg|png|webp|gif}`（与
     * ImageProcessingService.resolveInputImage 的候选名逐字一致：0-based、无前导零、
     * 小写扩展名，page ∈ `0 until total`）。
     *
     * 目录只 list 一次再按文件名匹配（原逐页 ×5 次 Files.exists 对大画廊会放大成
     * 上万次 stat；periodic 扫描每条 finished 行都会过这里）。非普通文件（如名为
     * `0.jpg` 的子目录）不算输入。
     */
    private fun hasCachedOriginalInput(gid: Long, total: Int): Boolean {
        if (total <= 0) return false
        val cacheDir = Path.of(config.download.cachePath, gid.toString())
        if (!Files.isDirectory(cacheDir)) return false
        val names = try {
            cacheDir.toFile().list()
        } catch (e: SecurityException) {
            return false
        } ?: return false
        for (name in names) {
            val match = CACHE_ORIGINAL_FILE.matchEntire(name) ?: continue
            val page = match.groupValues[1].toIntOrNull() ?: continue
            if (page in 0 until total && Files.isRegularFile(cacheDir.resolve(name))) return true
        }
        return false
    }

    /** 输入缺失：跳过提交；仅首次（或上限清空后的首轮）打 INFO，后续轮静默。 */
    private fun noteMissingInputSkipped(gid: Long, total: Int) {
        if (missingInputSkippedAt.size >= MAX_MISSING_INPUT_LOG_ENTRIES) {
            missingInputSkippedAt.clear()
        }
        if (missingInputSkippedAt.putIfAbsent(gid, System.currentTimeMillis()) == null) {
            logger.info(
                "Processing periodic scan: gallery {} skipped — no input image files on disk " +
                    "(estimated {} page(s); disk download dir empty/missing and no indexed pages)",
                gid, total,
            )
        }
    }

    /** D18 产物路径：`{cachePath}/enhanced/{gid}/{page}.{format}`。 */
    private fun enhancedPageFile(gid: Long, page: Int, format: String): Path =
        Path.of(config.download.cachePath, "enhanced", gid.toString(), "$page.$format")

    companion object {
        /** DownloadProgress.state 的「下载完成」值（DownloadService 状态机）。 */
        const val DOWNLOAD_STATE_FINISHED = 3

        /**
         * 每轮定期扫描最多提交的 gallery 数——**写死防雪崩**（手册 §5.2/R4：
         * EntryPoint 模块内单 worker 串行，提交风暴只会堆队列）。
         */
        const val MAX_SUBMITS_PER_SCAN = 3

        const val PROCESSING_ENABLED_KEY = "processing.enabled"
        const val KEY_DEFAULT_TYPE = "processing.default_type"
        const val KEY_OUTPUT_FORMAT = "processing.output_format"
        const val KEY_OUTPUT_QUALITY = "processing.output_quality"

        const val DEFAULT_TYPE = "UPSCALE_2X"
        const val DEFAULT_OUTPUT_FORMAT = "png"
        const val DEFAULT_OUTPUT_QUALITY = "90"
        const val DEFAULT_QUALITY = 90

        /** D9：periodic_interval_minutes 默认值（分钟）。 */
        const val DEFAULT_INTERVAL_MINUTES = 60L

        /** 输入缺失跳过日志的 gid 去重表上限（超过即整体清空，防长期增长）。 */
        const val MAX_MISSING_INPUT_LOG_ENTRIES = 1024

        /** 可识别的推送页文件名（与 DownloadDirIndex 的页文件命名规则一致）；group 1 = 1-based 页号。 */
        private val PUSHED_PAGE_FILE = Regex("^(\\d{4,})\\.(jpg|jpeg|png|gif|webp)$", RegexOption.IGNORE_CASE)

        /** 缓存原图候选文件名（与 ImageProcessingService.resolveInputImage 的 `$page.$ext` 一致）。 */
        private val CACHE_ORIGINAL_FILE = Regex("^(0|[1-9]\\d*)\\.(jpg|jpeg|png|webp|gif)$")
    }
}
