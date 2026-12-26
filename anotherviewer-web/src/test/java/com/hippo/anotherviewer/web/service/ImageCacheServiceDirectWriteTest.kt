package com.hippo.anotherviewer.web.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File

/**
 * NEW-1/NEW-2/NEW-3 回归测试：enhanced 直写计数登记 + 周期对账触发 + 对账日志分级。
 *
 * 生产形态（nas143：真实磁盘 11G vs 计数 ~10239MB 漂移 ~1G；队列 11054 ≪ 50k
 * 帽 → 对账触发点（队列耗尽）长期悬空）的等价模拟——窗口/上限/条目大小全部
 * 按比例缩小，**不真造 10 万文件**。
 *
 * 硬约束回归（与 ImageCacheServiceP1FixTest / ImageCacheServiceTest 同口径）：
 * - 登记 best-effort：文件不存在 → 不计数不入队；
 * - 覆写/重写不重复登记条目（仅字节差）；
 * - 对账 SET 语义不变：登记增量只是 interim 精度，对账后计数 = 磁盘真相（不翻倍）；
 * - 周期对账复用 60s 频控 + CAS 单飞，与队列耗尽触发共存；
 * - 零扫描不变量：登记与常规队列驱逐不触发全树扫描。
 */
class ImageCacheServiceDirectWriteTest {

    @TempDir
    lateinit var tempDir: File

    private fun newConfig(cacheSizeMb: Long = 1): SiteCoreConfigProperties =
        SiteCoreConfigProperties().apply {
            download.cachePath = tempDir.absolutePath
            download.cacheSizeMb = cacheSizeMb
        }

    private fun diskTruth(): List<File> = tempDir.walkTopDown().filter { it.isFile }.toList()

    // ── NEW-1 ①：新文件登记——计数补洞 + 入队尾，刚产出文件驱逐安全 ──────

    @Test
    fun `direct write registration counts new file without drift and enqueues at queue tail`() {
        // 两张 400KB 老页先于 init 落盘 → 计数从磁盘真相起步；mtime 升序可控。
        val old1 = File(tempDir, "900/1.jpg").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(400 * 1024))
            setLastModified(1_000_000L) // 小 = 旧。
        }
        val old2 = File(tempDir, "900/2.jpg").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(400 * 1024))
            setLastModified(2_000_000L)
        }
        val svc = ImageCacheService(newConfig(cacheSizeMb = 2)).apply { init() }
        assertEquals(2L, svc.getDiskEntryCount())
        assertEquals(800 * 1024L, svc.getCacheStats().diskCacheSizeBytes)

        // 模拟 enhanced 管线直写：文件先落盘（绕过 putToDisk），调用方写前快照
        // （=0 即写前不存在）、写后登记。
        val enhanced = File(tempDir, "enhanced/900/0.png").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(300 * 1024))
            setLastModified(3_000_000L)
        }
        svc.registerDirectWrite(enhanced, previousSizeBytes = 0L)

        // 计数 = 磁盘真相：登记补上字节缺口（生产漂移根因消除），条目 +1。
        val live = diskTruth()
        assertEquals(3, live.size)
        assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
        assertEquals(3L, svc.getDiskEntryCount())
        assertEquals(1L, svc.fullScanCount.get(), "登记不得触发全树扫描（零扫描不变量）")

        // 队尾安全：写 1.5MB 新条目逼超限（0.8+0.3+1.5=2.6MB > 2MB）→
        // 队列快路径按写入序弹队头：old1、old2 先被逐，刚产出的 enhanced
        // 在队尾尚未轮到。
        svc.cacheImageByKey(901L, 1, ByteArray(1500 * 1024), "jpg")
        assertFalse(old1.exists(), "驱逐应先弹队头（最旧写入）")
        assertFalse(old2.exists(), "次旧应同样被逐直至达标")
        assertTrue(enhanced.exists(), "刚产出文件入队尾，不应被误逐")
        val live2 = diskTruth()
        assertEquals(live2.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
        assertEquals(live2.size.toLong(), svc.getDiskEntryCount())
        assertEquals(1L, svc.fullScanCount.get(), "队列快路径驱逐不得触发对账扫描")
    }

    // ── NEW-1 ②：覆写/重写不重复登记条目；对账后计数不翻倍（SET 语义）──

    @Test
    fun `rewrite registration does not double count entries and reconcile converges without doubling`() {
        val file = File(tempDir, "900/1.jpg").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(400 * 1024))
        }
        val svc = ImageCacheService(newConfig(cacheSizeMb = 10)).apply { init() }
        assertEquals(1L, svc.getDiskEntryCount())
        assertEquals(400 * 1024L, svc.getCacheStats().diskCacheSizeBytes)

        // 覆写/重写：调用方写前快照旧大小，写入新内容（600KB）后带旧快照登记。
        val previous = file.length()
        file.writeBytes(ByteArray(600 * 1024))
        svc.registerDirectWrite(file, previousSizeBytes = previous)

        // 条目不双计（init 已计过），字节只补差值。
        assertEquals(1L, svc.getDiskEntryCount(), "覆写/重写不应重复登记条目")
        assertEquals(600 * 1024L, svc.getCacheStats().diskCacheSizeBytes)

        // 对账 SET 语义回归：登记增量只是 interim 精度，对账后计数仍 = 磁盘
        // 真相（不翻倍）。
        svc.reconcileMinIntervalMs = 0L // 放行立即二次对账。
        svc.scheduledReconcile()
        val live = diskTruth()
        assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
        assertEquals(live.size.toLong(), svc.getDiskEntryCount(), "对账后条目数仍应为 1（不翻倍）")
    }

    // ── NEW-2 ①：周期对账——队列永不耗尽时的唯一收敛点；频控窗口回归 ────

    @Test
    fun `scheduled reconcile converges uncounted drift outside queue exhaustion and respects rate window`() {
        val svc = ImageCacheService(newConfig(cacheSizeMb = 10)).apply { init() }
        assertEquals(0L, svc.getDiskEntryCount())
        assertEquals(1L, svc.fullScanCount.get())

        // 遗留漂移形态：外部直写绕过计数（NEW-1 前的管线行为）——队列永不
        // 耗尽，生产形态 11054 ≪ 50k 帽，旧对账触发点（队列耗尽）悬空。
        (1..3).forEach { i ->
            File(tempDir, "90$i/$i.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(300 * 1024))
            }
        }

        svc.scheduledReconcile()
        assertEquals(1L, svc.reconcileCount.get(), "周期触发应恰好执行一次对账")
        val live = diskTruth()
        assertEquals(3, live.size)
        assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes, "周期对账应收敛计数至磁盘真相")
        assertEquals(3L, svc.getDiskEntryCount())
        assertEquals(2L, svc.fullScanCount.get(), "对账应恰好追加一次全量扫描")

        // 频控回归：60s 窗口内第二次调用直接跳过（nanoTime 频控 + CAS 单飞，
        // 与队列耗尽触发共存，每窗口至多一次）。
        svc.scheduledReconcile()
        assertEquals(1L, svc.reconcileCount.get(), "频控窗口内不得重复对账")
        assertEquals(2L, svc.fullScanCount.get())
    }

    // ── NEW-2 ②：周期对账校准后仍超限 → 深度驱逐（与队列耗尽路径同分支）──

    @Test
    fun `scheduled reconcile evicts deeply when calibrated counters still exceed cap`() {
        val svc = ImageCacheService(newConfig(cacheSizeMb = 1)).apply { init() } // 1MB 上限。
        // 4 × 400KB 外部直写（未计数），mtime 升序确定预测深度驱逐顺序。
        val files = (1..4).map { i ->
            File(tempDir, "900/$i.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(400 * 1024))
                setLastModified(1_000_000L + i * 1_000L) // 小 = 旧。
            }
        }

        // 对账校准 1.6MB > 1MB → 深度驱逐按 mtime 升序淘汰最旧直至达标。
        svc.scheduledReconcile()
        assertEquals(1L, svc.reconcileCount.get())
        assertFalse(files[0].exists(), "最旧文件应被深度驱逐")
        assertFalse(files[1].exists(), "次旧应同样回收直至达标（1.6→0.8MB）")
        assertTrue(files[2].exists(), "达标后深度驱逐应停止")
        assertTrue(files[3].exists())

        val live = diskTruth()
        assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
        assertEquals(live.size.toLong(), svc.getDiskEntryCount())
        assertTrue(svc.getCacheStats().diskCacheSizeBytes <= 1024 * 1024, "驱逐后总量应不超上限")
    }

    // ── NEW-3：对账日志分级——常规校准 INFO，真异常漂移（超阈值）WARN ────

    @Test
    fun `routine reconcile logs info while genuine drift anomaly logs warn`() {
        val logbackLogger = LoggerFactory.getLogger(ImageCacheService::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val previousLevel = logbackLogger.level
        logbackLogger.level = Level.ALL // 保证两级都被捕获（测试环境根级别可能过滤 INFO）。
        logbackLogger.addAppender(appender)
        try {
            val svc = ImageCacheService(newConfig(cacheSizeMb = 10)).apply { init() }
            (1..3).forEach { i ->
                File(tempDir, "90$i/$i.jpg").apply {
                    parentFile.mkdirs()
                    writeBytes(ByteArray(300 * 1024))
                }
            }
            appender.list.clear() // 只看被测对账阶段的事件。

            // 常规校准：漂移 900KB ≪ 阈值 → INFO、无 WARN（正常队列耗尽路径降级）。
            svc.scheduledReconcile()
            assertEquals(1L, svc.reconcileCount.get())
            assertTrue(
                appender.list.any { it.level == Level.INFO && it.formattedMessage.contains("Disk cache reconciled") },
                "常规对账应记 INFO",
            )
            assertFalse(
                appender.list.any { it.level == Level.WARN },
                "阈值内漂移的常规对账不得记 WARN",
            )

            // 真异常漂移：计数抬高越过阈值（256MB）→ WARN。
            appender.list.clear()
            svc.debugInflateDiskSizeBytes(ImageCacheService.DRIFT_WARN_THRESHOLD_BYTES + 64L * 1024 * 1024)
            svc.reconcileMinIntervalMs = 0L // 放行立即二次对账。
            svc.scheduledReconcile()
            assertEquals(2L, svc.reconcileCount.get())
            assertTrue(
                appender.list.any { it.level == Level.WARN && it.formattedMessage.contains("drift anomaly") },
                "真异常漂移应记 WARN",
            )

            // 对账后计数回到磁盘真相（SET 语义不变）。
            val live = diskTruth()
            assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
            assertEquals(live.size.toLong(), svc.getDiskEntryCount())
        } finally {
            logbackLogger.detachAppender(appender)
            logbackLogger.level = previousLevel
            appender.stop()
        }
    }
}
