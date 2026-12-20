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
 * P2-a 输入守卫（2026-12-20 线上症状：stale 索引条目/缺页文件的画廊每小时被全量
 * 重提交，processed=0 全 FAILED 且无退避，累计上千条 "Input image not found" WARN）：
 * - **逐页输入校验**：缺口页逐页验证输入存在性（口径镜像 [resolveInputImage]：
 *   索引 findPage → 下载目录页文件 → 缓存原图）；缺口页全部无输入 → 跳过提交，
 *   不再以「索引有页」当作「有输入」。
 * - **stale 索引自愈**：索引声称 pageCount>0 但解析目录在提交区间内 0 个页文件
 *   → [DownloadDirIndex.invalidate] 摘除条目，下次查询经 findDir 重解析目录。
 * - **连续失败退避**：扫描提交的任务以 FAILED 且 pagesDone=0（无进展）收场连续
 *   [NO_PROGRESS_BACKOFF_ROUNDS] 轮 → 指数退避（窗口 = 扫描间隔 × 2^n，封顶
 *   [MAX_BACKOFF_MINUTES]）；「有输入的缺口页」集合变化（输入恢复）或窗口到期
 *   提前放行。启动对账（EP_INTERRUPTED）与用户取消（EP_CANCELLED）不计入签名。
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
     * [MAX_STATE_MAP_ENTRIES] 防长期运行无限增长（超限时整体清空重来，
     * 最坏多打一轮日志，无正确性影响）。
     */
    private val missingInputSkippedAt = ConcurrentHashMap<Long, Long>()

    /**
     * 已因「stale 索引条目摘除」打过日志的 gid → 最近一次时间；去重/封顶语义与
     * [missingInputSkippedAt] 相同（索引恢复健康后清除标记，再次 stale 可再报）。
     */
    private val staleIndexDroppedAt = ConcurrentHashMap<Long, Long>()

    /** 每 gid 连续失败退避状态（P2-a）；仅定期扫描提交路径读写。 */
    private val backoffStates = ConcurrentHashMap<Long, BackoffState>()

    /** 测试缝（P2-a）：退避窗口计算用的可注入时钟（epoch 毫秒）；默认墙钟。 */
    internal var nowMillis: () -> Long = System::currentTimeMillis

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
            scanAndSubmit(intervalMinutes)
        } catch (e: Exception) {
            logger.warn("Processing periodic scan failed (non-fatal): {}", e.message)
        }
    }

    /**
     * 一轮补跑扫描：逐 gallery 提交，至多 [MAX_SUBMITS_PER_SCAN] 个（防雪崩）。
     *
     * P2-a 三层输入守卫（线上症状 2026-12-20：stale 索引条目的画廊每小时被全量
     * 重提交，processed=0 全 FAILED 无退避）：
     * 1. stale 索引自愈——[dropStaleIndexEntryIfNeeded]；
     * 2. 逐页输入校验——[inputPagesForGap]：缺口存在 ≠ 输入存在；
     * 3. 连续失败退避——[shouldSuppressForBackoff]。
     */
    private fun scanAndSubmit(intervalMinutes: Long) {
        val type = resolveDefaultType() ?: return
        val options = defaultOptions(type)
        val finished = downloadRepository.findByStateAndDeletedFalse(DOWNLOAD_STATE_FINISHED)
        pruneStateMapsIfNeeded()
        var submitted = 0
        for (row in finished) {
            if (submitted >= MAX_SUBMITS_PER_SCAN) break
            try {
                val gid = row.gid
                if (service.getActiveTasks().any { it.galleryId == gid }) continue
                val total = estimatePageCount(row)
                if (total <= 0) continue
                // D8：历史 COMPLETED 页 ∪ enhanced 文件已存在，任一命中即已处理；
                // 全部已处理 → 零提交（不产生空任务行）；同时清掉本 gallery 的全部
                // 守卫状态（缺失输入去重/stale 索引去重/退避）——episode 已完整结束。
                val done = runCatching { store.findCompletedPages(gid, type) }
                    .onFailure {
                        logger.warn("Dedup lookup failed for gallery {} (fail-open): {}", gid, it.message)
                    }
                    .getOrDefault(emptySet())
                val gapPages = (0 until total).filter { page ->
                    page !in done && !Files.exists(enhancedPageFile(gid, page, options.outputFormat))
                }
                if (gapPages.isEmpty()) {
                    // 全部页已处理：不打 re-enabled 日志（避免无提交的噪声）；以后若
                    // 再次出现缺口且输入仍缺失，还能再报一次。
                    missingInputSkippedAt.remove(gid)
                    staleIndexDroppedAt.remove(gid)
                    backoffStates.remove(gid)
                    continue
                }
                // P2-a 守卫 1：索引声称有页、但解析目录在提交区间 1..total 内 0 个页
                // 文件（索引条目指向 stale 目录）→ 摘除条目，下次查询重解析目录。
                dropStaleIndexEntryIfNeeded(gid, total)
                // P2-a 守卫 2：逐页输入校验——下载行 state=3 不保证页文件还在磁盘上
                // （被清理/从未推送成功/索引指向 stale 目录）。至少一个缺口页有输入才
                // 提交；全缺 → 跳过（不占 MAX_SUBMITS_PER_SCAN 名额）。
                val inputPages = inputPagesForGap(gid, total, gapPages)
                if (inputPages.isEmpty()) {
                    noteMissingInputSkipped(gid, total, gapPages.size)
                    continue
                }
                if (missingInputSkippedAt.remove(gid) != null) {
                    logger.info("Processing periodic scan: gallery {} has processable input again; re-enabled", gid)
                }
                // P2-a 守卫 3：评估上一轮扫描提交的任务结果并更新退避状态；退避窗口
                // 内抑制提交（「有输入的缺口页」集合变化时提前放行）。
                if (shouldSuppressForBackoff(gid, inputPages.toSet(), intervalMinutes)) continue
                val taskId = service.submitGallery(
                    galleryId = gid,
                    pages = 0 until total,
                    options = options,
                    trigger = ProcessingTrigger.SCHEDULED,
                    force = false,
                )
                submitted++
                noteSubmitted(gid, taskId, inputPages.toSet())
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
     * P2-a 守卫 1——stale 索引自愈：索引声称该 gid `pageCount > 0`，但其解析目录
     * 在提交区间 `1..total` 内 **0 个页文件**（线上形态：索引条目指向残留的
     * `{gid}-{title}` stale 目录，其中只有少量远位页文件，pageCount 误报小值，
     * 每轮扫描提交的 0 until total 全落空）。调 [DownloadDirIndex.invalidate]
     * 摘除条目，下次查询经 findDir 重解析目录；去重日志（每 episode 一条 INFO），
     * 索引恢复健康时清除去重标记。
     *
     * 只处理「区间内无页文件」形态；「索引页数 < 实际文件数」由逐页校验容忍
     * （可见页正常校验提交，其余页在本轮 [estimatePageCount] 口径之外，留给
     * P2-B 的多目录语义）。
     */
    private fun dropStaleIndexEntryIfNeeded(gid: Long, total: Int) {
        val index = downloadDirIndex ?: return
        val indexed = runCatching { index.pageCount(gid) }.getOrDefault(0)
        if (indexed <= 0) return
        val dir = runCatching { index.dirFor(gid) }.getOrNull() ?: return
        if (pushedPageNumbersInDir(dir, total).isNotEmpty()) {
            staleIndexDroppedAt.remove(gid) // 索引健康：结束本 episode 的去重。
            return
        }
        runCatching { index.invalidate(gid) }.onFailure {
            logger.warn("Processing periodic scan: index invalidate failed for gallery {}: {}", gid, it.message)
        }
        if (staleIndexDroppedAt.putIfAbsent(gid, System.currentTimeMillis()) == null) {
            logger.info(
                "Processing periodic scan: gallery {} index entry points at a directory with no page files " +
                    "in range 1..{} (indexed {} page(s)); index entry dropped for re-resolution",
                gid, total, indexed,
            )
        }
    }

    /**
     * P2-a 守卫 2——逐页输入校验：缺口页中哪些确有可用输入。口径逐项镜像
     * [ImageProcessingService.resolveInputImage] 的三级回落（索引 findPage →
     * dirFor → Files.exists；下载目录页文件扫描；缓存原图）。
     * [downloadDirIndex] 为 null（未接入索引的旧装配/单测）→ 无从得知磁盘输入，
     * 按旧行为放行全部缺口页（不误伤）。
     *
     * 部分有输入 → 返回非空：仍提交全区间 0 until total——[ImageProcessingService.submitGallery]
     * 的 D8 页级去重会收窄到 pending 页，无输入页逐页失败（既有诚实行为），不再
     * 让整画廊的提交决策依赖「每页都有输入」。
     */
    private fun inputPagesForGap(gid: Long, total: Int, gapPages: List<Int>): List<Int> {
        val index = downloadDirIndex ?: return gapPages
        val cachedPages = cachedOriginalPages(gid, total)
        val dir = runCatching { index.dirFor(gid) }.getOrNull()
        if (dir == null) {
            // 无下载目录：resolveInputImage 的索引分支必然未命中，只有缓存原图可作输入。
            return gapPages.filter { it in cachedPages }
        }
        val dirPath = dir.toPath()
        val pushedPages = pushedPageNumbersInDir(dir, total)
        return gapPages.filter { page ->
            val indexed = runCatching {
                val ref = index.findPage(gid, page)
                ref != null && Files.exists(dirPath.resolve(ref.fileName))
            }.getOrDefault(false)
            indexed || (page + 1) in pushedPages || page in cachedPages
        }
    }

    /**
     * 本地下载目录 [dir] 中可被识别为推送页文件的页号集合（1-based）。文件名
     * `^(\d{4,})\.(jpg|jpeg|png|gif|webp)$`（大小写不敏感，与 DownloadDirIndex 同
     * 口径），页号落在 `1..total` 内，且必须是普通文件（同名子目录不算）；目录
     * 不存在/不可读返回空集。目录只 list 一次（逐页 ×N 次 stat 对大画廊会放大）。
     */
    private fun pushedPageNumbersInDir(dir: File, total: Int): Set<Int> {
        if (total <= 0) return emptySet()
        val names = try {
            dir.list()
        } catch (e: SecurityException) {
            return emptySet()
        } ?: return emptySet()
        val pages = HashSet<Int>()
        for (name in names) {
            val pageNo = PUSHED_PAGE_FILE.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (pageNo in 1..total && File(dir, name).isFile) pages.add(pageNo)
        }
        return pages
    }

    /**
     * 有缓存原图的页号集合（0-based）：`{cachePath}/{gid}/{page}.{jpg|jpeg|png|
     * webp|gif}`（与 [ImageProcessingService.resolveInputImage] 的候选名逐字一致：
     * 0-based、无前导零、小写扩展名，page ∈ `0 until total`）。目录只 list 一次
     * 再按文件名匹配（原逐页 ×5 次 Files.exists 对大画廊会放大成上万次 stat）。
     * 非普通文件（如名为 `0.jpg` 的子目录）不算输入。
     */
    private fun cachedOriginalPages(gid: Long, total: Int): Set<Int> {
        if (total <= 0) return emptySet()
        val cacheDir = Path.of(config.download.cachePath, gid.toString())
        if (!Files.isDirectory(cacheDir)) return emptySet()
        val names = try {
            cacheDir.toFile().list()
        } catch (e: SecurityException) {
            return emptySet()
        } ?: return emptySet()
        val pages = HashSet<Int>()
        for (name in names) {
            val match = CACHE_ORIGINAL_FILE.matchEntire(name) ?: continue
            val page = match.groupValues[1].toIntOrNull() ?: continue
            if (page in 0 until total && Files.isRegularFile(cacheDir.resolve(name))) pages.add(page)
        }
        return pages
    }

    /**
     * P2-a 守卫 3——连续失败退避。先评估上一轮扫描提交任务的结果并更新
     * 「无进展失败」计数，再决定本轮是否抑制该 gallery 的提交：
     *
     * - DONE、或 FAILED 但 pagesDone>0（有进展）→ 计数清零；
     * - FAILED 且 pagesDone=0 且 errorCode 为 EP_INTERRUPTED / EP_CANCELLED
     *   （启动对账/用户取消）→ 中性，不计（不是输入问题）；
     * - FAILED 且 pagesDone=0（无进展失败）→ 计数 +1；若「有输入的缺口页」集合
     *   与提交时快照不同，视为输入已变化，清零而非计数；
     * - 连续 [NO_PROGRESS_BACKOFF_ROUNDS] 轮 → 进入退避：窗口 = 扫描间隔 ×
     *   2^(streak-K+1) 分钟（指数延长，封顶 [MAX_BACKOFF_MINUTES]）；
     * - 窗口到期放行探测提交（计数保留——再失败即按更长窗口延长）；窗口内
     *   「有输入的缺口页」集合变化（输入恢复）→ 提前放行并清零。
     *
     * store 记录缺失或仍 PENDING/PROCESSING（写穿滞后）→ 无证据，不改计数、
     * 不抑制（fail-open，保持旧行为）。
     */
    private fun shouldSuppressForBackoff(gid: Long, currentInputPages: Set<Int>, intervalMinutes: Long): Boolean {
        val state = backoffStates.computeIfAbsent(gid) { BackoffState() }
        val taskId = state.pendingTaskId
        if (taskId != null) {
            state.pendingTaskId = null
            val record = runCatching { store.findByTaskId(taskId) }.getOrNull()
            when {
                record == null -> Unit // 无证据（写穿滞后/记录丢失）：不改计数。
                record.state == TaskState.DONE -> resetBackoffState(state)
                record.state == TaskState.FAILED && record.pagesDone > 0 -> resetBackoffState(state)
                record.state == TaskState.FAILED && record.errorCode == ERROR_CODE_INTERRUPTED -> Unit
                record.state == TaskState.FAILED && record.errorCode == ERROR_CODE_CANCELLED -> Unit
                record.state == TaskState.FAILED -> {
                    val previous = state.lastSubmitInputPages
                    if (previous != null && previous != currentInputPages) {
                        resetBackoffState(state) // 输入已变化：不属同一失败签名。
                    } else {
                        state.noProgressStreak++
                        if (state.noProgressStreak >= NO_PROGRESS_BACKOFF_ROUNDS) {
                            val windowMinutes = backoffWindowMinutes(state.noProgressStreak, intervalMinutes)
                            state.backoffUntilMs = nowMillis() + windowMinutes * 60_000L
                            logger.info(
                                "Processing periodic scan: gallery {} failed {} consecutive round(s) with no " +
                                    "progress; backing off for {} minute(s)",
                                gid, state.noProgressStreak, windowMinutes,
                            )
                        }
                    }
                }
                else -> state.pendingTaskId = taskId // PENDING/PROCESSING（store 滞后）：下轮再评估。
            }
        }
        if (state.noProgressStreak < NO_PROGRESS_BACKOFF_ROUNDS) return false
        if (nowMillis() >= state.backoffUntilMs) return false // 窗口到期：放行探测（计数保留）。
        val previous = state.lastSubmitInputPages
        if (previous != null && previous != currentInputPages) {
            resetBackoffState(state)
            logger.info("Processing periodic scan: gallery {} input changed during backoff; re-enabled", gid)
            return false
        }
        return true // 仍在退避窗口且输入未变：抑制（静默，避免每轮刷屏）。
    }

    /** 记录刚提交的任务 id 与其「有输入的缺口页」快照（退避评估与输入变化检测用）。 */
    private fun noteSubmitted(gid: Long, taskId: String, inputPages: Set<Int>) {
        backoffStates.computeIfAbsent(gid) { BackoffState() }.apply {
            pendingTaskId = taskId
            lastSubmitInputPages = inputPages
        }
    }

    private fun resetBackoffState(state: BackoffState) {
        state.noProgressStreak = 0
        state.backoffUntilMs = 0L
        state.lastSubmitInputPages = null
    }

    /** 退避窗口（分钟）：扫描间隔 × 2^(streak-K+1)，指数延长，封顶 [MAX_BACKOFF_MINUTES]。 */
    private fun backoffWindowMinutes(streak: Int, intervalMinutes: Long): Long {
        val exponent = (streak - NO_PROGRESS_BACKOFF_ROUNDS + 1).coerceIn(1, 20)
        return (intervalMinutes.coerceAtLeast(1L) * (1L shl exponent)).coerceAtMost(MAX_BACKOFF_MINUTES)
    }

    /** 输入缺失：跳过提交；仅首次（或上限清空后的首轮）打 INFO，后续轮静默。 */
    private fun noteMissingInputSkipped(gid: Long, total: Int, gapCount: Int) {
        if (missingInputSkippedAt.putIfAbsent(gid, System.currentTimeMillis()) == null) {
            logger.info(
                "Processing periodic scan: gallery {} skipped — no input image found for any of its {} " +
                    "missing page(s) (estimated {} page(s); index/download-dir/cache all miss)",
                gid, gapCount, total,
            )
        }
    }

    /** 三张每-gid 状态表统一封顶：超限整体清空重来（最坏多打一轮日志/多重试，无正确性影响）。 */
    private fun pruneStateMapsIfNeeded() {
        if (missingInputSkippedAt.size >= MAX_STATE_MAP_ENTRIES) missingInputSkippedAt.clear()
        if (staleIndexDroppedAt.size >= MAX_STATE_MAP_ENTRIES) staleIndexDroppedAt.clear()
        if (backoffStates.size >= MAX_STATE_MAP_ENTRIES) backoffStates.clear()
    }

    /** D18 产物路径：`{cachePath}/enhanced/{gid}/{page}.{format}`。 */
    private fun enhancedPageFile(gid: Long, page: Int, format: String): Path =
        Path.of(config.download.cachePath, "enhanced", gid.toString(), "$page.$format")

    /** 每 gid 连续失败退避状态（P2-a）。仅定期扫描提交路径读写（单线程调度器）。 */
    private class BackoffState {
        /** 待评估结果的扫描提交任务 id（每轮评估一次）。 */
        var pendingTaskId: String? = null

        /** 「无进展失败」连续轮数（FAILED 且 pagesDone=0，对账/取消除外）。 */
        var noProgressStreak: Int = 0

        /** 退避抑制截止时间（epoch 毫秒）。 */
        var backoffUntilMs: Long = 0L

        /** 最近一次提交时「有输入的缺口页」快照——输入变化提前放行用。 */
        var lastSubmitInputPages: Set<Int>? = null
    }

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

        /** 每-gid 状态表上限（缺失输入去重/stale 索引去重/退避）：超过即整体清空，防长期增长。 */
        const val MAX_STATE_MAP_ENTRIES = 1024

        /** P2-a：「无进展失败」连续轮数阈值——达到即进入退避（handoff §1 方向 2）。 */
        const val NO_PROGRESS_BACKOFF_ROUNDS = 3

        /** P2-a：退避窗口封顶（分钟）。窗口 = 扫描间隔 × 2^(streak-K+1)，封顶此值。 */
        const val MAX_BACKOFF_MINUTES = 24 * 60L

        /** 终态机读码：启动对账/用户取消——不计入「无进展失败」签名（非输入问题）。 */
        private const val ERROR_CODE_INTERRUPTED = "EP_INTERRUPTED"
        private const val ERROR_CODE_CANCELLED = "EP_CANCELLED"

        /** 可识别的推送页文件名（与 DownloadDirIndex 的页文件命名规则一致）；group 1 = 1-based 页号。 */
        private val PUSHED_PAGE_FILE = Regex("^(\\d{4,})\\.(jpg|jpeg|png|gif|webp)$", RegexOption.IGNORE_CASE)

        /** 缓存原图候选文件名（与 ImageProcessingService.resolveInputImage 的 `$page.$ext` 一致）。 */
        private val CACHE_ORIGINAL_FILE = Regex("^(0|[1-9]\\d*)\\.(jpg|jpeg|png|webp|gif)$")
    }
}