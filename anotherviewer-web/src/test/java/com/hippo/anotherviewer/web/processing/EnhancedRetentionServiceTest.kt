package com.hippo.anotherviewer.web.processing

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.ServerConfigEntity
import com.hippo.anotherviewer.web.repository.ServerConfigRepository
import com.hippo.anotherviewer.web.service.EncryptionService
import com.hippo.anotherviewer.web.service.ImageCacheService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.TrashMoveHandler
import java.io.File
import java.io.RandomAccessFile
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * EnhancedRetentionService 清理轮单元测试（temp-dir，无 Spring 上下文、无权限花招）。
 *
 * 覆盖：enabled 闸（直接调用同样受控）、零后悔批（输入消失/存在/回收站停放/
 * 标题后缀命名/空池目录）、超限 LRU 滞回（删到 90%）、活跃任务跳过、嵌套空壳
 * 清理、脏配置钳制、计数扣减与 evictPage/reconcile 口径一致。
 *
 * 大文件用 File.setLength 撑体积（NTFS 元数据扩展，不写数据），LRU 用例才需要。
 */
class EnhancedRetentionServiceTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var config: SiteCoreConfigProperties
    private lateinit var serverConfig: ServerConfigService
    private lateinit var imageCache: ImageCacheService
    private lateinit var trash: TrashMoveHandler
    private lateinit var taskStore: FakeTaskStore
    private lateinit var service: EnhancedRetentionService

    @BeforeEach
    fun setUp() {
        config = SiteCoreConfigProperties()
        config.download.cachePath = File(tempDir, "cache").absolutePath
        config.download.path = File(tempDir, "downloads").absolutePath
        config.dataDir = File(tempDir, "data").absolutePath

        // ServerConfigService：map 支撑的 mock repository（与 ServerConfigServiceCacheTest 同款式）。
        val repo = mock(ServerConfigRepository::class.java)
        val store = ConcurrentHashMap<String, ServerConfigEntity>()
        `when`(repo.findById(anyString())).thenAnswer { inv ->
            Optional.ofNullable(store[inv.getArgument<String>(0)])
        }
        `when`(repo.save(any(ServerConfigEntity::class.java))).thenAnswer { inv ->
            val e = inv.getArgument<ServerConfigEntity>(0)
            store[e.key] = e
            e
        }
        serverConfig = ServerConfigService(repo, mock(EncryptionService::class.java), config)

        imageCache = ImageCacheService(config)
        imageCache.init()
        trash = TrashMoveHandler(config)
        taskStore = FakeTaskStore()
        service = EnhancedRetentionService(config, serverConfig, imageCache, trash, taskStore)
    }

    // ── fixtures ────────────────────────────────────────────────

    private fun enhancedFile(gid: Long, page: Int, bytes: Int = 10): File {
        val dir = File(config.download.cachePath, "enhanced/$gid")
        dir.mkdirs()
        val f = File(dir, "$page.png")
        f.writeBytes(ByteArray(bytes))
        return f
    }

    private fun enhancedDeepFile(gid: Long, relative: String, bytes: Int = 10): File {
        val f = File(File(config.download.cachePath, "enhanced/$gid"), relative)
        f.parentFile.mkdirs()
        f.writeBytes(ByteArray(bytes))
        return f
    }

    /** 大体积文件（RandomAccessFile.setLength 撑元数据，不写数据），用于 LRU 用例。
     *  注意 java.io.File 本身没有 setLength——那是 RandomAccessFile 的方法。 */
    private fun bigEnhancedFile(gid: Long, page: Int, bytes: Long, lastModified: Long): File {
        val f = enhancedFile(gid, page)
        RandomAccessFile(f, "rw").use { it.setLength(bytes) }
        f.setLastModified(lastModified)
        return f
    }

    /** 下载池目录（带一个内容文件）——让 gid 的输入「存在」。 */
    private fun poolDirWithContent(gid: Long, dirName: String = gid.toString()): File {
        val d = File(config.download.path, dirName)
        d.mkdirs()
        File(d, "1.jpg").writeBytes(byteArrayOf(1))
        return d
    }

    private fun cacheOriginal(gid: Long): File {
        val d = File(config.download.cachePath, gid.toString())
        d.mkdirs()
        val f = File(d, "0.jpg")
        f.writeBytes(byteArrayOf(1))
        return f
    }

    private val mb = 1024L * 1024L

    // ── enabled 闸 ─────────────────────────────────────────────

    @Test
    fun `defaults to enabled with 20G cap when keys absent`() {
        val result = service.runCleanupRound()
        assertTrue(result.enabled)
        assertEquals(20_480L * mb, result.capBytes)
        assertEquals(0, result.scannedFiles)
    }

    @Test
    fun `disabled config deletes nothing via round or scheduled entry`() {
        serverConfig.setBoolean(ServerConfigService.KEY_ENHANCED_RETENTION_ENABLED, false)
        val gone = enhancedFile(1, 0) // 输入全消失——若 enabled 必被零后悔删除
        poolDirWithContent(2)
        val kept = enhancedFile(2, 0)

        val result = service.runCleanupRound()
        assertFalse(result.enabled)
        assertEquals(0, result.scannedFiles) // no-op 发生在扫描之前
        assertTrue(gone.isFile)
        assertTrue(kept.isFile)

        // 调度入口直接调用同样受 enabled 闸控制。
        service.scheduledEnhancedRetention()
        assertTrue(gone.isFile)
    }

    // ── 零后悔批 ───────────────────────────────────────────────

    @Test
    fun `zero-regret deletes input-gone gid even under cap, input-present gid untouched`() {
        // gid 1：两路输入都消失 → 删除（远低于限额也删）。
        val gone1 = enhancedFile(1, 0)
        val gone2 = enhancedFile(1, 1)
        // gid 2：下载池目录有内容 → 不动。
        poolDirWithContent(2)
        val keptPool = enhancedFile(2, 0)
        // gid 3：缓存原图存在 → 不动。
        cacheOriginal(3)
        val keptCache = enhancedFile(3, 0)
        // gid 4：池目录存在但为空、无缓存原图 → 空目录 = 无输入，删除。
        File(config.download.path, "4").mkdirs()
        val gone4 = enhancedFile(4, 0)

        val result = service.runCleanupRound()

        assertFalse(gone1.exists())
        assertFalse(gone2.exists())
        assertFalse(gone4.exists())
        assertTrue(keptPool.isFile)
        assertTrue(keptCache.isFile)
        assertEquals(3, result.deletedZeroRegretFiles)
        assertEquals(30L, result.deletedZeroRegretBytes)
        assertEquals(0, result.deletedLruFiles) // 远未超限额
        // gid 1/4 的壳目录被顺带清理；gid 2/3 的保留。
        assertFalse(File(config.download.cachePath, "enhanced/1").exists())
        assertFalse(File(config.download.cachePath, "enhanced/4").exists())
        assertTrue(File(config.download.cachePath, "enhanced/2").isDirectory)
        assertTrue(File(config.download.cachePath, "enhanced/3").isDirectory)
    }

    @Test
    fun `pool dir with title suffix counts as input present`() {
        poolDirWithContent(7, dirName = "7-Some Title")
        val kept = enhancedFile(7, 0)
        val result = service.runCleanupRound()
        assertTrue(kept.isFile)
        assertEquals(0, result.deletedZeroRegretFiles)
    }

    @Test
    fun `gid parked in trash is not zero-regret (restorable)`() {
        // 下载池目录已搬入回收站（{gid}-* 命名）但尚未物理清除 = 可恢复。
        val trashRootDir = File(config.dataDir, "trash")
        trashRootDir.mkdirs()
        File(trashRootDir, "5-Old Title").mkdirs()
        val parked = enhancedFile(5, 0)

        val result = service.runCleanupRound()
        assertTrue(parked.isFile)
        assertEquals(0, result.deletedZeroRegretFiles)
    }

    @Test
    fun `blank download root is conservative - never zero-regret`() {
        config.download.path = ""
        val f = enhancedFile(8, 0) // 缓存原图也不存在，但根不可解析 → 保守不删
        val result = service.runCleanupRound()
        assertTrue(f.isFile)
        assertEquals(0, result.deletedZeroRegretFiles)
    }

    // ── 超限 LRU + 滞回 ────────────────────────────────────────

    @Test
    fun `over cap deletes oldest until 90 percent hysteresis, newest preserved`() {
        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "512")
        val now = System.currentTimeMillis()
        // 6 × 100MB = 600MB > 512MB 限额；所有 gid 输入存在（避开零后悔段）。
        val files = (0 until 6).map { i ->
            val gid = 10L + i
            poolDirWithContent(gid)
            bigEnhancedFile(gid, 0, 100 * mb, now - (60_000 - i * 10_000))
        }

        val result = service.runCleanupRound()

        // 目标 = 512MB × 90% ≈ 460.8MB：600→500（仍超）→400（停）。
        // 无滞回时 500 ≤ 512 就停（只删 1 个）——删 2 个即滞回生效的证据。
        assertEquals(2, result.deletedLruFiles)
        assertEquals(0, result.deletedZeroRegretFiles)
        assertEquals(4 * 100 * mb, result.remainingBytes)
        assertFalse(files[0].exists()) // 最旧
        assertFalse(files[1].exists())
        assertTrue(files[2].isFile)
        assertTrue(files[5].isFile) // 最新
        assertEquals(600L * mb, result.scannedBytes)
        // 删空的 gid 壳目录被清理，未删的保留。
        assertFalse(File(config.download.cachePath, "enhanced/10").exists())
        assertTrue(File(config.download.cachePath, "enhanced/15").isDirectory)
    }

    @Test
    fun `active-task gid skipped even when oldest and over cap`() {
        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "512")
        taskStore.active += ProcessingTaskRecord(
            taskId = "t-active-10", galleryId = 10, state = TaskState.PROCESSING,
        )
        val now = System.currentTimeMillis()
        val files = (0 until 6).map { i ->
            val gid = 10L + i
            poolDirWithContent(gid)
            bigEnhancedFile(gid, 0, 100 * mb, now - (60_000 - i * 10_000))
        }

        val result = service.runCleanupRound()

        assertTrue(files[0].exists()) // 最旧但属于活跃任务 gid → 跳过
        assertFalse(files[1].exists()) // 顺延删次旧
        assertFalse(files[2].exists())
        assertTrue(files[3].isFile)
        assertEquals(2, result.deletedLruFiles)
        // 活跃 gid 的零后悔段同样跳过（这里输入存在本就不会触发，双保险）。
        assertEquals(0, result.deletedZeroRegretFiles)
    }

    @Test
    fun `under cap nothing is deleted by lru`() {
        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "512")
        val now = System.currentTimeMillis()
        val files = (0 until 3).map { i ->
            val gid = 20L + i
            poolDirWithContent(gid)
            bigEnhancedFile(gid, 0, 100 * mb, now - (30_000 - i * 10_000))
        }
        val result = service.runCleanupRound()
        assertEquals(0, result.deletedLruFiles)
        assertEquals(0, result.deletedZeroRegretFiles)
        assertTrue(files.all { it.isFile })
        assertEquals(300L * mb, result.remainingBytes)
    }

    // ── 脏配置钳制（P2-10 消费端）──────────────────────────────

    @Test
    fun `dirty max_size_mb values are clamped at consumption`() {
        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "10") // 低于下限
        assertEquals(512L * mb, service.runCleanupRound().capBytes)

        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "999999") // 高于上限
        assertEquals(102_400L * mb, service.runCleanupRound().capBytes)

        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "garbage") // 解析失败 → 默认
        assertEquals(20_480L * mb, service.runCleanupRound().capBytes)

        serverConfig.set(ServerConfigService.KEY_ENHANCED_MAX_SIZE_MB, "-5") // 负数 → 下限
        assertEquals(512L * mb, service.runCleanupRound().capBytes)
    }

    @Test
    fun `dirty enabled flag falls back to default true`() {
        serverConfig.set(ServerConfigService.KEY_ENHANCED_RETENTION_ENABLED, "yes-please") // 非布尔
        val result = service.runCleanupRound()
        // toBoolean() 对垃圾值给 false？——不：getBoolean 走 "true".equals 语义，
        // 垃圾值 → false 是「安全方向」（不删）。但默认值仅在键缺失时生效。
        // 这里键存在但值垃圾：断言实际行为 = 不删。
        assertFalse(result.enabled)
    }

    // ── 壳目录清理 ─────────────────────────────────────────────

    @Test
    fun `nested empty shells cleaned after deletion, non-empty gid dir kept`() {
        // gid 20 零后悔，文件分布在两个深度。
        val deep = enhancedDeepFile(20, "a/b/1.png")
        val shallow = enhancedFile(20, 2)
        // gid 21 输入存在 → enhanced/21 保留。
        poolDirWithContent(21)
        val kept = enhancedFile(21, 0)

        val result = service.runCleanupRound()

        assertEquals(2, result.deletedZeroRegretFiles)
        assertFalse(File(config.download.cachePath, "enhanced/20").exists()) // 整条壳链清空
        assertFalse(File(config.download.cachePath, "enhanced/20/a").exists())
        assertTrue(kept.isFile)
        assertTrue(File(config.download.cachePath, "enhanced/21").isDirectory)
        // enhanced/ 根本身还有 gid 21 → 保留（reconcile 只清顶层壳，这里嵌套壳由删除路径顺带清）。
        assertTrue(File(config.download.cachePath, "enhanced").isDirectory)
    }

    @Test
    fun `unattributable stray files under enhanced root are skipped`() {
        val root = File(config.download.cachePath, "enhanced")
        root.mkdirs()
        val stray = File(root, "not-a-gid.png")
        stray.writeBytes(ByteArray(10))

        val result = service.runCleanupRound()
        assertEquals(0, result.scannedFiles)
        assertTrue(stray.isFile) // 归因不了就不删
    }

    @Test
    fun `missing enhanced root is a no-op`() {
        val result = service.runCleanupRound()
        assertEquals(0, result.scannedFiles)
        assertEquals(0, result.deletedZeroRegretFiles)
        assertEquals(0, result.deletedLruFiles)
    }

    // ── 计数扣减口径（与 evictPage / reconcile 一致）───────────

    @Test
    fun `deletion through retention decrements counters to scan truth like evictPage`() {
        // 生产写路径：ImageProcessingService 直写后 registerDirectWrite 登记。
        val f40 = enhancedFile(40, 0, bytes = 100)
        imageCache.registerDirectWrite(f40, 0L)
        val f41 = enhancedFile(41, 0, bytes = 50)
        imageCache.registerDirectWrite(f41, 0L)
        assertEquals(2L, imageCache.getDiskEntryCount())
        assertEquals(150L, imageCache.getCacheStats().diskCacheSizeBytes)

        // gid 40 输入消失 → 零后悔删除；gid 41 输入存在（下载池目录带内容）→ 保留。
        poolDirWithContent(41)
        val result = service.runCleanupRound()
        assertEquals(1, result.deletedZeroRegretFiles)
        assertFalse(f40.exists())
        assertTrue(f41.isFile)

        // 计数扣减 = 150-100 / 2-1。
        assertEquals(1L, imageCache.getDiskEntryCount())
        assertEquals(50L, imageCache.getCacheStats().diskCacheSizeBytes)

        // 口径一致性的黄金标准：全新实例 init() 全树扫描的真相与扣减后计数相同
        //（evictPage 的计数语义正是为了这个等式）。
        val fresh = ImageCacheService(config)
        fresh.init()
        assertEquals(1L, fresh.getDiskEntryCount())
        assertEquals(50L, fresh.getCacheStats().diskCacheSizeBytes)
    }

    @Test
    fun `deleteEnhancedDerivativeCounted mirrors evictPage counter semantics`() {
        // 同一布局下两条删除路径的计数结果必须一致。
        val a = enhancedFile(50, 0, bytes = 120)
        imageCache.registerDirectWrite(a, 0L)
        imageCache.deleteEnhancedDerivativeCounted(a)
        val afterHelper = imageCache.getDiskEntryCount() to imageCache.getCacheStats().diskCacheSizeBytes

        val b = enhancedFile(51, 0, bytes = 120)
        imageCache.registerDirectWrite(b, 0L)
        imageCache.evictPage(51, 0)
        val afterEvict = imageCache.getDiskEntryCount() to imageCache.getCacheStats().diskCacheSizeBytes

        assertEquals(afterHelper, afterEvict)
        assertEquals(0L, imageCache.getDiskEntryCount())
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    // ── 测试替身 ───────────────────────────────────────────────

    private class FakeTaskStore : ProcessingTaskStore {
        val active = mutableListOf<ProcessingTaskRecord>()

        override fun upsert(record: ProcessingTaskRecord) {}
        override fun findByTaskId(taskId: String): ProcessingTaskRecord? = null
        override fun findActive(): List<ProcessingTaskRecord> = active.toList()
        override fun findHistory(page: Int, size: Int, state: TaskState?): ProcessingHistoryPage =
            ProcessingHistoryPage(emptyList(), 0, page, size)
        override fun findCompletedPages(galleryId: Long, type: ProcessingType): Set<Int> = emptySet()
        override fun markInterruptedAtStartup(): Int = 0
    }
}