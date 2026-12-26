package com.hippo.anotherviewer.web.processing

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.service.DownloadDirs
import com.hippo.anotherviewer.web.service.ImageCacheService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.TrashMoveHandler
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 增强图留存清理（`{cachePath}/enhanced/{gid}/{page}.{fmt}` 派生图的生命周期管理）。
 *
 * 策略（用户决策 2026-12-26）：磁盘大而快 → **宽限额 + 主动管理**，不是激进删除。
 * 每轮两段式删除授权：
 *
 * 1. **零后悔批**：某 gid 的两路输入都确定消失——下载池目录
 *    （`{downloadRoot}/downloads/<gid>/` 或 `{gid}-*`，[DownloadDirs.findExisting]）
 *    缺失或为空、且未停在回收站（[TrashMoveHandler.hasParkedDir]：已搬移但尚未
 *    物理清除 = 可恢复，保守视为存在）——并且缓存原图目录（`{cachePath}/{gid}/`）缺失或为空。
 *    此时增强图**永远无法再生**（重生成需要原图；下载池已purge 不可追回），
 *    删除零后悔，无论是否超限额。
 * 2. **超限额 LRU（带滞回）**：全部增强图字节和 > `enhanced.max_size_mb` 配额时，
 *    按 lastModified 最旧优先删除，直到总量 ≤ 配额的 90%（滞回防止在限额边缘
 *    反复横跳）。零后悔批已删的字节自然计入削减。
 *
 * 安全边界：
 * - 有活跃处理任务（[ProcessingTaskStore.findActive] = PENDING/PROCESSING）的 gid
 *   两段都跳过——enhanced/{gid}/ 可能正在被写入。
 * - `enhanced.retention_enabled=false` → 整轮 no-op，一个文件都不删。
 * - 配额脏值消费端钳制到 [ServerConfigService.ENHANCED_MAX_SIZE_MB_MIN]/
 *   [ServerConfigService.ENHANCED_MAX_SIZE_MB_MAX]（P2-10 单一来源模式）。
 * - 删除一律走 [ImageCacheService.deleteEnhancedDerivativeCounted]（与 evictPage
 *   enhanced 分支同一计数语义：先减 diskSizeBytes/diskEntryCount 再删文件，
 *   成功后顺带清理空壳目录）；本服务不直接 File.delete、不触碰计数之外的状态。
 * - [com.hippo.anotherviewer.web.service.ImageCacheService.reconcileDiskState]
 *   的红线（扫描结果即真相，绝不删）与本服务无关——本服务只删增强图派生文件，
 *   且删除决定全部来自上面的显式授权规则。
 * - 尽力而为：单文件 IO 异常 warn + 继续；整轮异常只吞成 warn，绝不从
 *   @Scheduled 方法抛出（与 ProcessingAutomation.periodicScan 同款式）。
 */
@Component
class EnhancedRetentionService(
    private val config: SiteCoreConfigProperties,
    private val serverConfig: ServerConfigService,
    private val imageCacheService: ImageCacheService,
    private val trashMoveHandler: TrashMoveHandler,
    private val taskStore: ProcessingTaskStore? = null,
) {
    private val logger = LoggerFactory.getLogger(EnhancedRetentionService::class.java)

    /** 单flight 闸：调度心跳与手动触发共用一把锁，轮次绝不并发（CAS，同 reconcile）。 */
    private val roundRunning = AtomicBoolean(false)

    /** 一轮清理的结果（测试断言与 INFO 摘要的数据载体）。 */
    data class RoundResult(
        /** true = 上一轮还在跑，本轮被单flight 闸跳过。 */
        val skipped: Boolean = false,
        /** false = enhanced.retention_enabled 关闭，整轮 no-op。 */
        val enabled: Boolean = true,
        val scannedFiles: Int = 0,
        val scannedBytes: Long = 0,
        val deletedZeroRegretFiles: Int = 0,
        val deletedZeroRegretBytes: Long = 0,
        val deletedLruFiles: Int = 0,
        val deletedLruBytes: Long = 0,
        /** 本轮结束后的增强图总字节（扫描总量 − 两批删除量）。 */
        val remainingBytes: Long = 0,
        val capBytes: Long = 0,
    )

    /**
     * 调度入口：initialDelay = 一个 interval（对齐 [ImageCacheService.scheduledReconcile]
     * 的理由——启动期已有全量对账/播种，首轮不必抢 IO）。enabled 闸在 [runCleanupRound]
     * 内部，直接调用本方法同样受控。
     */
    @Scheduled(
        initialDelayString = "\${anotherviewer.processing.enhanced-retention-interval-ms:86400000}",
        fixedDelayString = "\${anotherviewer.processing.enhanced-retention-interval-ms:86400000}",
    )
    fun scheduledEnhancedRetention() {
        runCleanupRound()
    }

    /** 单轮清理：enabled 闸 → 扫描 → 零后悔批 → 超限 LRU（滞回）→ INFO 摘要。 */
    fun runCleanupRound(): RoundResult {
        if (!roundRunning.compareAndSet(false, true)) {
            logger.debug("Enhanced retention round skipped: previous round still running")
            return RoundResult(skipped = true)
        }
        try {
            val enabled = serverConfig.getBoolean(ServerConfigService.KEY_ENHANCED_RETENTION_ENABLED, true)
            if (!enabled) {
                logger.debug("Enhanced retention disabled (enhanced.retention_enabled=false): no-op")
                return RoundResult(enabled = false)
            }
            // 脏值消费端钳制（P2-10）：越界/垃圾值都落回合法区间，绝不按脏值删。
            val capMb = serverConfig.getLong(
                ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB,
                ServerConfigService.DEFAULT_ENHANCED_MAX_SIZE_MB,
            ).coerceIn(
                ServerConfigService.ENHANCED_MAX_SIZE_MB_MIN,
                ServerConfigService.ENHANCED_MAX_SIZE_MB_MAX,
            )
            val capBytes = capMb * BYTES_PER_MB

            val root = enhancedRoot()
            val files = if (config.download.cachePath.isNotBlank() && root.isDirectory) {
                scanFiles(root)
            } else {
                emptyList()
            }
            val scannedBytes = files.sumOf { it.bytes }
            var totalBytes = scannedBytes

            // 活跃任务 gid（PENDING/PROCESSING）：两段都跳过——目录可能正在被写入。
            val activeGids: Set<Long> = taskStore?.findActive()
                ?.mapTo(mutableSetOf()) { it.galleryId }
                ?: mutableSetOf()

            // ── 第一段：零后悔批（输入确定消失 → 永不再生，无论限额）──────────
            val zeroRegretGids = files.mapTo(mutableSetOf()) { it.gid }
                .filterTo(mutableSetOf()) { gid -> gid !in activeGids && inputsGone(gid) }
            var zeroRegretFiles = 0
            var zeroRegretBytes = 0L
            for (entry in files) {
                if (entry.gid !in zeroRegretGids) continue
                if (deleteCounted(entry, "zero-regret: inputs gone")) {
                    zeroRegretFiles++
                    zeroRegretBytes += entry.bytes
                    totalBytes -= entry.bytes
                }
            }

            // ── 第二段：超限额 LRU（滞回：删到配额的 90% 为止，防边缘抖动）───
            var lruFiles = 0
            var lruBytes = 0L
            if (totalBytes > capBytes) {
                val targetBytes = capBytes * HYSTERESIS_PERCENT / 100
                val candidates = files
                    .filter { it.gid !in activeGids && it.gid !in zeroRegretGids && it.file.isFile }
                    .sortedBy { it.lastModified }
                for (entry in candidates) {
                    if (totalBytes <= targetBytes) break
                    if (deleteCounted(entry, "lru: over cap (target ${toMb(targetBytes)} MB)")) {
                        lruFiles++
                        lruBytes += entry.bytes
                        totalBytes -= entry.bytes
                    }
                }
            }

            logger.info(
                "Enhanced retention round: scanned {} files/{} MB; deleted zero-regret {} files/{} MB " +
                    "+ LRU {} files/{} MB; remaining {} MB (cap {} MB)",
                files.size, toMb(scannedBytes), zeroRegretFiles, toMb(zeroRegretBytes),
                lruFiles, toMb(lruBytes), toMb(totalBytes), capMb,
            )
            return RoundResult(
                scannedFiles = files.size,
                scannedBytes = scannedBytes,
                deletedZeroRegretFiles = zeroRegretFiles,
                deletedZeroRegretBytes = zeroRegretBytes,
                deletedLruFiles = lruFiles,
                deletedLruBytes = lruBytes,
                remainingBytes = totalBytes,
                capBytes = capBytes,
            )
        } catch (e: Exception) {
            // 尽力而为：整轮异常只 warn，绝不让调度线程中毒（ProcessingAutomation 同款式）。
            logger.warn("Enhanced retention round failed (non-fatal): {}", e.message)
            return RoundResult()
        } finally {
            roundRunning.set(false)
        }
    }

    /**
     * 输入是否「确定消失」：下载池目录缺失或为空，且未停在回收站（可恢复 →
     * 保守视为存在，不与 trash purge 竞态）；并且缓存原图目录缺失或为空。
     * 任一根路径不可解析（blank）时保守返回 false——宁可漏删，不可误删。
     */
    private fun inputsGone(gid: Long): Boolean {
        val downloadRoot = config.download.path
        if (downloadRoot.isBlank()) return false
        val poolDir = DownloadDirs.findExisting(downloadRoot, gid)
        if (poolDir?.listFiles()?.isNotEmpty() == true) return false
        if (trashMoveHandler.hasParkedDir(gid)) return false
        val cachePath = config.download.cachePath
        if (cachePath.isBlank()) return false
        val origDir = File(cachePath, gid.toString())
        return !(origDir.isDirectory && origDir.listFiles()?.isNotEmpty() == true)
    }

    /** 删除单个增强文件并同步扣减磁盘计数；单文件失败 warn + 继续（尽力而为）。 */
    private fun deleteCounted(entry: FileEntry, reason: String): Boolean {
        return try {
            val deleted = imageCacheService.deleteEnhancedDerivativeCounted(entry.file)
            if (deleted) {
                logger.debug(
                    "Enhanced retention delete: {} ({} bytes, reason={})",
                    entry.file.absolutePath, entry.bytes, reason,
                )
            } else {
                logger.warn("Enhanced retention delete failed (vanished or locked?): {}", entry.file.absolutePath)
            }
            deleted
        } catch (e: Exception) {
            logger.warn("Enhanced retention delete error: {} ({})", entry.file.absolutePath, e.message)
            false
        }
    }

    /** enhanced 树里的一个文件（gid = enhanced/ 下第一级目录名，须可解析为 Long）。 */
    private data class FileEntry(val gid: Long, val file: File, val bytes: Long, val lastModified: Long)

    /** 迭代扫描 enhanced/ 全树；无法归属 gid 的散文件跳过（不删归因不了的东西）。 */
    private fun scanFiles(root: File): List<FileEntry> {
        val out = mutableListOf<FileEntry>()
        val rootPath = root.absolutePath
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    val rel = child.absolutePath
                        .removePrefix(rootPath)
                        .removePrefix(File.separator)
                    val gid = rel.substringBefore(File.separator).toLongOrNull()
                    if (gid == null) {
                        logger.debug("Enhanced retention scan: skipping unattributable file {}", child.absolutePath)
                        continue
                    }
                    val bytes = runCatching { child.length() }.getOrDefault(0L)
                    val lastModified = runCatching { child.lastModified() }.getOrDefault(0L)
                    out += FileEntry(gid, child, bytes, lastModified)
                }
            }
        }
        return out
    }

    private fun enhancedRoot(): File = File(config.download.cachePath, "enhanced")

    private fun toMb(bytes: Long): Long = bytes shr 20

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024L

        /** 滞回目标：超限额时删到配额的 90% 为止，防止在限额边缘反复横跳。 */
        const val HYSTERESIS_PERCENT = 90
    }
}
