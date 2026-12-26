package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * P1-fix 回归测试：磁盘缓存驱逐结构性失效 + 空目录壳清理。
 *
 * 生产形态（nas143：35G / 上限 10G、99,849 文件）的等价模拟——窗口/上限/条目
 * 大小全部按比例缩小，**不真造 10 万文件**。验证的是与生产完全相同的代码
 * 路径：写入序队列窗口溢出 → 队列耗尽仍超限 → 对账校准 → mtime 升序深度驱逐。
 *
 * 硬约束回归（与 ImageCacheServiceTest 的 P1-1/P-S9 系列同口径）：
 * - 对账轮绝不删文件（删除只发生在队列弹出与深度驱逐）；
 * - 计数仅在删除成功后递减；
 * - 常规驱逐不触发全树扫描（零扫描不变量）。
 */
class ImageCacheServiceP1FixTest {

    @TempDir
    lateinit var tempDir: File

    private fun newConfig(cacheSizeMb: Long = 1): SiteCoreConfigProperties =
        SiteCoreConfigProperties().apply {
            download.cachePath = tempDir.absolutePath
            download.cacheSizeMb = cacheSizeMb
        }

    // ── ① 超出写入序窗口的老文件恢复驱逐资格 ──────────────────

    @Test
    fun `files beyond the write queue window regain eviction eligibility via deep eviction`() {
        val config = newConfig(cacheSizeMb = 1) // 1MB 上限
        // 5 × 400KB = 2MB > 上限；窗口=2 → 仅 mtime 最新的 2 个文件有队列资格。
        // 生产等价：10 万文件 / 5 万窗口——最老一半永久失去队列资格。
        val files = (1..5).map { i ->
            File(tempDir, "900/$i.jpg").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(400 * 1024))
                setLastModified(1_000_000L + i * 1_000L) // 小 = 旧
            }
        }
        val svc = ImageCacheService(config).apply {
            maxWriteQueueEntries = 2
            init()
        }
        assertEquals(5L, svc.getDiskEntryCount())
        assertEquals(5 * 400 * 1024L, svc.getCacheStats().diskCacheSizeBytes)
        val scansBefore = svc.fullScanCount.get() // init 的 1 次清点

        // 触发：写新页 → 入队溢出弹 f4（文件留盘）→ 驱逐弹 f5、新条目 →
        // 队列耗尽仍超限 → 对账校准（首次放行，绝不删文件）→ 深度驱逐按
        // mtime 升序回收最老文件直至达标。
        svc.cacheImageByKey(901L, 1, ByteArray(1024), "jpg")

        assertFalse(files[0].exists(), "窗口外最老文件应被深度驱逐回收")
        assertFalse(files[1].exists(), "窗口外次老文件应同样回收直至达标")
        assertTrue(files[2].exists(), "达标后深度驱逐应停止")
        assertTrue(files[3].exists())
        assertFalse(files[4].exists(), "队列内最新文件应经写入序快路径被逐出")
        assertFalse(File(tempDir, "901").exists(), "被逐出新条目留下的顶层空壳应被清理")
        assertTrue(File(tempDir, "900").isDirectory, "非空 {gid}/ 壳保留")

        // 总量 ≤ 上限；计数 = 磁盘真相（删除成功才递减）。
        val live = tempDir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(2, live.size)
        assertEquals(live.sumOf { it.length() }, svc.getCacheStats().diskCacheSizeBytes)
        assertEquals(2L, svc.getDiskEntryCount())
        assertTrue(
            svc.getCacheStats().diskCacheSizeBytes <= 1024 * 1024,
            "驱逐后总量应不超上限，实际=${svc.getCacheStats().diskCacheSizeBytes}",
        )
        assertEquals(1L, svc.reconcileCount.get(), "队列耗尽应恰好触发一次对账校准")
        assertEquals(scansBefore + 1, svc.fullScanCount.get(), "对账应恰好一次全量扫描")
    }

    // ── ② 上限执行（批量写入后总量 ≤ 上限 + 容差）──────────────

    @Test
    fun `batch writes keep total on disk within cap plus tolerance`() {
        val config = newConfig(cacheSizeMb = 2) // 2MB 上限，默认 50k 窗口
        val svc = ImageCacheService(config).apply { init() }
        val scansBefore = svc.fullScanCount.get()
        val chunk = ByteArray(64 * 1024)
        // 600 次写入（含 250 次同路径覆写）≈ 39MB 写入量灌进 2MB 上限：
        // 队列（≤600 条）永不耗尽 → 纯写入序快路径驱逐，不得触发对账扫描。
        repeat(600) { i ->
            svc.cacheImageByKey(950L + (i % 7), i % 50, chunk, "jpg")
        }

        val live = tempDir.walkTopDown().filter { it.isFile }.toList()
        val total = live.sumOf { it.length() }
        assertTrue(
            total <= 2 * 1024 * 1024 + 64 * 1024,
            "批量写入后总量应 ≤ 上限 + 一个条目容差，实际=$total",
        )
        assertEquals(total, svc.getCacheStats().diskCacheSizeBytes, "磁盘大小计数应与磁盘真相一致")
        assertEquals(live.size.toLong(), svc.getDiskEntryCount(), "条目计数应与磁盘真相一致")
        assertEquals(scansBefore, svc.fullScanCount.get(), "队列未耗尽不得触发对账全量扫描")
    }

    // ── ③ 空目录壳清理（顶层 / 嵌套 / _url，不依赖超限触发）──────

    @Test
    fun `evictPage cleans top-level shell once the last page is removed`() {
        val svc = ImageCacheService(newConfig(cacheSizeMb = 1)).apply { init() }
        val page = ByteArray(300 * 1024)
        (1..4).forEach { p -> svc.cacheImageByKey(970L, p, page, "jpg") }
        // 4×300KB=1.2MB > 1MB → 最旧页经写入序队列被逐；{gid}/ 壳非空保留。
        val gidDir = File(tempDir, "970")
        assertTrue(gidDir.isDirectory)
        assertEquals(3, gidDir.listFiles()!!.size)

        // 壳清理不依赖「超限+队列耗尽」触发：evictPage 删掉最后一页即清壳。
        assertTrue(svc.evictPage(970L, 2))
        assertTrue(svc.evictPage(970L, 3))
        assertTrue(svc.evictPage(970L, 4))
        assertFalse(gidDir.exists(), "最后一页被移除后顶层空壳应即被清理")
        assertEquals(0L, svc.getDiskEntryCount())
        assertEquals(0L, svc.getCacheStats().diskCacheSizeBytes)
    }

    @Test
    fun `evictPage cleans nested enhanced shell as well`() {
        val svc = ImageCacheService(newConfig(cacheSizeMb = 1)).apply { init() }
        svc.cacheImageByKey(971L, 0, ByteArray(16), "jpg")
        val enhancedDir = File(tempDir, "enhanced/971").apply { mkdirs() }
        enhancedDir.resolve("0.jpg").writeBytes(ByteArray(16))
        // enhanced 文件由处理管线直写；重新 init 使其进入计数口径
        // （与 init 全树播种 / 对账全量清点同口径）。
        val svc2 = ImageCacheService(newConfig(cacheSizeMb = 1)).apply { init() }
        assertEquals(2L, svc2.getDiskEntryCount())

        assertTrue(svc2.evictPage(971L, 0))
        assertFalse(File(tempDir, "971").exists(), "顶层壳应被清理")
        assertFalse(enhancedDir.exists(), "嵌套 enhanced/{gid}/ 壳应被清理")
        assertFalse(File(tempDir, "enhanced").exists(), "enhanced/ 顶层壳应随上行遍历清理")
        assertEquals(0L, svc2.getDiskEntryCount())
        assertEquals(0L, svc2.getCacheStats().diskCacheSizeBytes)
    }

    @Test
    fun `url entry eviction cleans _url shell when emptied`() {
        val svc = ImageCacheService(newConfig(cacheSizeMb = 1)).apply { init() }
        val entry = ByteArray(300 * 1024)
        (0..3).forEach { i -> svc.cacheImage("https://example.com/$i.jpg", entry) }
        // 1.2MB > 1MB → 最旧条目被逐；_url/ 壳非空保留。
        val urlDir = File(tempDir, "_url")
        assertTrue(urlDir.isDirectory)
        assertEquals(3, urlDir.listFiles()!!.size, "最旧条目被逐后壳保留")

        // 抬高计数逼队列弹出全部剩余条目 → _url/ 清空 → 壳随驱逐清理。
        svc.debugInflateDiskSizeBytes(2 * 1024 * 1024)
        svc.cacheImage("https://example.com/trigger.jpg", ByteArray(10))
        assertFalse(urlDir.exists(), "_url/ 空壳应在最后一条目被逐后清理")
        assertEquals(0L, svc.getDiskEntryCount())
        assertEquals(0L, svc.getCacheStats().diskCacheSizeBytes)
    }
}
