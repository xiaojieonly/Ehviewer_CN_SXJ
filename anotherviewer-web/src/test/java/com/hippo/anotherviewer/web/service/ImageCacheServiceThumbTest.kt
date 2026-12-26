package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.util.ThumbnailScaler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/**
 * 缩略图 `_thumb/` 专用命名空间验收（用户原则：元数据与缩略图需长期持久存储，
 * 不得逐出后按需回源重抓）。覆盖：
 *
 * 1. 写序：[ImageCacheService.cacheThumbnail] 只落 `_thumb/`，绝不写 `_url/`；
 *    非 w= 请求（cacheImage）仍走 `_url/` 不受影响。
 * 2. 读序：`_thumb/` 命中 → 服务；旧版 `_url/` 缩略图兼容命中（原样服务、
 *    不迁移）；两者皆 miss 由调用方回源（控制器层验收）。
 * 3. 逐出豁免：写入序队列入队/重建、队列弹出、深度驱逐扫描全部跳过 `_thumb/`
 *    ——即使最旧且超限；`_url/`/页文件仍可逐出。
 * 4. 计数：init 播种 + 对账照常计入 `_thumb/` 字节/条目（诚实指标）；
 *    clearCache（管理员全清）照常清除并归零计数。
 * 5. evictPage / clearGalleryCache 结构上碰不到 `_thumb/`（thumb 键按 URL
 *    派生、不可归属到 gid）。
 * 6. 内存层语义不变：缩略图照常入内存层（内存逐出允许——豁免的只是磁盘）。
 *
 * Windows 安全：纯临时目录文件操作，无 chmod/符号链接；lastModified 用
 * 显式毫秒值构造确定性 mtime 序。
 */
class ImageCacheServiceThumbTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var config: SiteCoreConfigProperties
    private lateinit var service: ImageCacheService

    private val url = "https://e-hentai.org/t/2008/cover.jpg"

    @BeforeEach
    fun setUp() {
        config = SiteCoreConfigProperties()
        config.download.cachePath = tempDir.absolutePath
        config.download.cacheSizeMb = 1 // 1MB 上限，便于构造超限场景
        service = ImageCacheService(config)
        service.init()
    }

    // ── helpers ─────────────────────────────────────────────────

    /** 与 ImageCacheService.urlKey 完全同口径：sha256(url) 的小写 hex。 */
    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun thumbKeyHash(url: String, width: Int): String =
        sha256Hex(ThumbnailScaler.thumbnailCacheKey(url, width))

    private fun thumbPath(url: String, width: Int): File =
        File(tempDir, "_thumb/${thumbKeyHash(url, width)}")

    /** 旧版（namespace 拆分前）缩略图落点：同哈希、`_url/` 下。 */
    private fun legacyThumbPath(url: String, width: Int): File =
        File(tempDir, "_url/${thumbKeyHash(url, width)}")

    private fun urlPath(url: String): File = File(tempDir, "_url/${sha256Hex(url)}")

    /** 模拟处理管线式直写（绕过 putToDisk，不经计数/入队——仅构造磁盘 fixture）。 */
    private fun writeDirect(file: File, data: ByteArray) {
        file.parentFile?.mkdirs()
        file.writeBytes(data)
    }

    /** 重启语义：新实例共享同一 tempDir，init 重新播种计数 + 重建队列。 */
    private fun restart(): ImageCacheService = ImageCacheService(config).apply { init() }

    private fun bytes(times: Int, seed: Int): ByteArray = ByteArray(times) { (it + seed).toByte() }

    // ── 1. 写序 ─────────────────────────────────────────────────

    @Test
    fun `cacheThumbnail writes product to _thumb only and never to _url`() {
        val data = bytes(2048, 1)
        service.cacheThumbnail(url, 240, data)

        val thumb = thumbPath(url, 240)
        assertTrue(thumb.isFile, "thumb product must land in the dedicated _thumb/ namespace")
        assertTrue(thumb.readBytes().contentEquals(data))
        assertEquals(1, File(tempDir, "_thumb").listFiles()?.size, "exactly one _thumb/ product")
        assertFalse(legacyThumbPath(url, 240).exists(), "thumb product must NOT be written to _url/")

        // 非 w= 请求（原尺寸回填）仍走 `_url/`，行为不变。
        val original = bytes(1024, 2)
        service.cacheImage(url, original)
        assertTrue(urlPath(url).isFile, "non-w cacheImage keeps writing to _url/")
        assertTrue(urlPath(url).readBytes().contentEquals(original))
    }

    // ── 2. 读序 ─────────────────────────────────────────────────

    @Test
    fun `read order - _thumb disk hit served after memory restart`() {
        val data = bytes(1024, 3)
        service.cacheThumbnail(url, 240, data)

        val restarted = restart() // 内存层清空 → 必须走磁盘
        assertTrue(restarted.getCachedThumbnail(url, 240)!!.contentEquals(data))
        assertTrue(thumbPath(url, 240).isFile)
        assertFalse(legacyThumbPath(url, 240).exists(), "read path must never migrate/rewrite legacy entries")
    }

    @Test
    fun `read order - legacy _url thumb entry still served without migration`() {
        val legacy = bytes(512, 4)
        writeDirect(legacyThumbPath(url, 240), legacy) // namespace 拆分前的存量产物

        val served = service.getCachedThumbnail(url, 240)
        assertTrue(served != null && served.contentEquals(legacy), "legacy _url/ thumb must remain servable (compat)")
        assertTrue(legacyThumbPath(url, 240).isFile, "compat hit must NOT rewrite or migrate the legacy entry")
        assertFalse(thumbPath(url, 240).exists(), "compat hit must NOT create a _thumb/ product")
    }

    @Test
    fun `read order - _thumb preferred over legacy _url entry when both exist`() {
        val fresh = bytes(300, 5)
        val stale = bytes(300, 9)
        writeDirect(thumbPath(url, 120), fresh)
        writeDirect(legacyThumbPath(url, 120), stale)

        val served = service.getCachedThumbnail(url, 120)
        assertTrue(served != null && served.contentEquals(fresh), "_thumb/ must win over the legacy _url/ entry")
    }

    // ── 3. 逐出豁免 ─────────────────────────────────────────────

    @Test
    fun `deep eviction never deletes _thumb files even when oldest and over cap`() {
        // fixture：最旧的 _thumb/ 产物（1.2MB > 1MB cap）+ 一个普通页文件。
        val thumbData = bytes(1200 * 1024, 6)
        writeDirect(thumbPath(url, 240), thumbData)
        thumbPath(url, 240).setLastModified(1_000_000L) // 比任何运行期写入都老
        val page = File(tempDir, "972/1.jpg")
        writeDirect(page, bytes(100 * 1024, 7))
        page.setLastModified(2_000_000L)

        service = restart() // init：计数 1.3MB+ > cap；队列重建（thumb 被过滤）

        // 触发写：队列弹出驱逐 972/ 两个文件后仍超限 → 对账 → 深度驱逐扫描。
        service.cacheImageByKey(972L, 2, bytes(10, 8), "jpg")

        assertTrue(thumbPath(url, 240).isFile, "_thumb/ must survive queue + deep eviction even when oldest")
        assertTrue(thumbPath(url, 240).readBytes().contentEquals(thumbData))
        assertFalse(page.exists(), "_url/-style page files remain evictable")
        assertFalse(File(tempDir, "972").exists(), "emptied 972/ shell is cleaned")
        // 放弃语义：缩略图字节顶破上限且其余空间耗尽 → 计数器如实高于上限，
        // 缩略图只是永不做删除候选。
        assertEquals(1, service.reconcileCount.get(), "exactly one reconcile ran (queue-exhausted path)")
        assertEquals(1200 * 1024L, service.getCacheStats().diskCacheSizeBytes, "give-up semantics: counter stays honest above cap")
    }

    @Test
    fun `write-order queue never contains _thumb candidates even when reconcile disabled`() {
        // 禁用对账（频控窗口拉满）→ 队列耗尽后只能放弃；thumb 若入队就会被弹出删除。
        service.reconcileMinIntervalMs = Long.MAX_VALUE
        // 首次对账特例（last==0 放行）先手动消耗掉，确保触发写时频控已生效。
        service.scheduledReconcile()

        val thumbData = bytes(600 * 1024, 10)
        service.cacheThumbnail(url, 240, thumbData)
        service.debugInflateDiskSizeBytes(500 * 1024) // 计数顶破 1MB cap

        service.cacheImageByKey(971L, 1, bytes(10, 11), "jpg") // 触发写 → 队列弹出 971/1.jpg

        assertTrue(thumbPath(url, 240).isFile, "_thumb/ must never be a queue candidate")
        assertTrue(thumbPath(url, 240).readBytes().contentEquals(thumbData))
        assertFalse(File(tempDir, "971/1.jpg").exists(), "normal _url/-style write remains evictable")
        assertEquals(1L, service.reconcileCount.get(), "reconcile stayed disabled (frequency-gated)")
        assertTrue(
            service.getCacheStats().diskCacheSizeBytes > config.download.cacheSizeMb * 1024L * 1024L,
            "give-up semantics apply when thumbs keep the counter over cap"
        )
    }

    // ── 4. 计数 ─────────────────────────────────────────────────

    @Test
    fun `counters include _thumb bytes at init reconcile and clearCache`() {
        val thumbData = bytes(300 * 1024, 12)
        writeDirect(thumbPath(url, 240), thumbData)
        writeDirect(File(tempDir, "973/1.jpg"), bytes(100 * 1024, 13))

        service = restart() // init 全树播种：thumb 字节/条目照常计入（诚实指标）
        assertEquals(400 * 1024L, service.getCacheStats().diskCacheSizeBytes)
        assertEquals(2L, service.getDiskEntryCount())

        service.debugInflateDiskSizeBytes(999) // 制造漂移
        service.scheduledReconcile() // 首次放行 → 扫描真相 SET 计数器
        assertEquals(400 * 1024L, service.getCacheStats().diskCacheSizeBytes, "reconcile re-counts _thumb/ bytes")
        assertEquals(2L, service.getDiskEntryCount())

        // 管理员全清 = total reset：_thumb/ 一并清除，计数按重扫归零。
        val outcome = service.clearCache()
        assertEquals(2L, outcome.total)
        assertEquals(2L, outcome.removed)
        assertEquals(0L, service.getCacheStats().diskCacheSizeBytes)
        assertEquals(0L, service.getDiskEntryCount())
        assertFalse(thumbPath(url, 240).exists(), "clearCache wipes _thumb/ products")
        assertFalse(File(tempDir, "_thumb").exists(), "emptied _thumb/ shell is cleaned")
    }

    // ── 5. 图库级清理免疫 ───────────────────────────────────────

    @Test
    fun `evictPage and clearGalleryCache never touch _thumb`() {
        val thumbData = bytes(2048, 14)
        service.cacheThumbnail(url, 240, thumbData)
        service.cacheImageByKey(7L, 0, bytes(4096, 15), "jpg")
        writeDirect(File(tempDir, "enhanced/7/0.jpg"), bytes(4096, 16))

        val evicted = service.evictPage(7L, 0, listOf("https://e-hentai.org/s/2008/0.jpg"))
        assertTrue(evicted)
        assertFalse(File(tempDir, "7/0.jpg").exists())
        assertFalse(File(tempDir, "enhanced/7/0.jpg").exists())
        assertTrue(thumbPath(url, 240).isFile, "evictPage must not touch _thumb/ (thumb keys are URL-keyed, not gid-attributable)")
        assertTrue(service.getCachedThumbnail(url, 240)!!.contentEquals(thumbData))

        service.cacheImageByKey(8L, 0, bytes(1024, 17), "jpg")
        assertTrue(service.clearGalleryCache(8L))
        assertTrue(thumbPath(url, 240).isFile, "clearGalleryCache must not touch _thumb/")

        // 重启后仍可从磁盘服务：图库级清理不影响 _thumb/ 持久化。
        val restarted = restart()
        assertTrue(restarted.getCachedThumbnail(url, 240)!!.contentEquals(thumbData))
    }

    // ── 6. 空壳 + 内存层 ────────────────────────────────────────

    @Test
    fun `empty _thumb shell leaves counters consistent and later write recreates it`() {
        File(tempDir, "_thumb").mkdirs() // 空壳（无任何产物）
        service.scheduledReconcile() // 首次放行：扫描 + 壳清理（壳存壳亡均可）

        assertEquals(0L, service.getCacheStats().diskCacheSizeBytes)
        assertEquals(0L, service.getDiskEntryCount())

        // 后续写入经 putToDisk mkdirs 重建壳 → 计数正常递增。
        val data = bytes(16, 18)
        service.cacheThumbnail(url, 240, data)
        assertTrue(thumbPath(url, 240).isFile, "write path recreates the _thumb/ shell via mkdirs")
        assertEquals(16L, service.getCacheStats().diskCacheSizeBytes)
        assertEquals(1L, service.getDiskEntryCount())
    }

    @Test
    fun `thumb entries live in the memory tier with the legacy key space`() {
        val data = bytes(4096, 19)
        service.cacheThumbnail(url, 80, data)

        // 内存层语义不变：缩略图照常入内存层（内存逐出允许——豁免的只是磁盘）。
        service.drainMaintenance()
        assertEquals(4096L, service.getMemorySizeBytes())
        assertTrue(service.getCachedThumbnail(url, 80)!!.contentEquals(data), "memory hit serves first")

        // 内存层清空后磁盘持久化仍在：持久豁免的是磁盘逐出，不是内存层。
        val restarted = restart()
        assertTrue(restarted.getCachedThumbnail(url, 80)!!.contentEquals(data))
    }
}