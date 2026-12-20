package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Pins [DownloadDirIndex]: one listFiles per gid-dir at load, `%04d` 1-based
 * page mapping for 0-based [findPage] queries, extension priority
 * (jpg/jpeg/png/gif/webp), mtime-driven refresh, and invalidation.
 *
 * Refresh interval semantics (default 0 here = legacy "check on every
 * request"): index hits self-validate against the cached directory with zero
 * root traversal, per-gid healing (rename/delete) bypasses the TTL, and the
 * root-listing fingerprint check is throttled by the injected interval —
 * covered by the dedicated TTL tests below.
 */
class DownloadDirIndexTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var config: SiteCoreConfigProperties
    private lateinit var index: DownloadDirIndex

    /** 本测试创建过的实例：tearDown 统一停掉后台线程，杜绝与 @TempDir 清理竞态。 */
    private val created = ArrayList<DownloadDirIndex>()

    @BeforeEach
    fun setUp() {
        config = SiteCoreConfigProperties()
        config.download.path = tempDir.absolutePath
        // P-S3：快照落 dataDir——测试内隔离，绝不写仓库的 ./data。
        config.dataDir = File(tempDir, "data").absolutePath
        index = newIndex()
    }

    @AfterEach
    fun tearDown() {
        // shutdown 等在途重建（含快照覆写）收尾并拒绝新任务——否则测试结束后
        // 后台快照写入会在 @TempDir 清理时重建 data/ 目录（DirectoryNotEmpty）。
        created.forEach { it.shutdown() }
        created.clear()
    }

    private fun newIndex(intervalMs: Long = 0): DownloadDirIndex =
        DownloadDirIndex(config, intervalMs).also { created.add(it) }

    private fun gidDir(gid: Long): File = File(tempDir, gid.toString()).apply { mkdirs() }

    private fun pushFile(gid: Long, name: String): File =
        File(gidDir(gid), name).apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun `loadAll indexes numeric gid directories only`() {
        pushFile(123L, "0001.jpg")
        pushFile(123L, "0002.webp")
        File(tempDir, "not-a-gid").mkdirs()
        File(tempDir, "other.txt").writeBytes(byteArrayOf(1))

        index.loadAll()

        assertEquals(2, index.pageCount(123L))
        assertEquals(0, index.pageCount(999L))
    }

    @Test
    fun `findPage maps 0-based api page to the 1-based file name`() {
        pushFile(77L, "0001.jpg")
        pushFile(77L, "0002.png")
        index.loadAll()

        val first = index.findPage(77L, 0)
        assertNotNull(first)
        assertEquals("0001.jpg", first!!.fileName)
        assertEquals("jpg", first.ext)
        assertEquals(3L, first.size)

        val second = index.findPage(77L, 1)
        assertNotNull(second)
        assertEquals("0002.png", second!!.fileName)

        assertNull(index.findPage(77L, 2), "out-of-range 0-based page")
        assertNull(index.findPage(77L, -1), "negative pages are never valid")
    }

    @Test
    fun `extension priority keeps jpg over webp for the same page`() {
        pushFile(88L, "0001.webp")
        pushFile(88L, "0001.jpg")
        index.loadAll()

        val ref = index.findPage(88L, 0)
        assertNotNull(ref)
        assertEquals("jpg", ref!!.ext)
        assertEquals("0001.jpg", ref.fileName)
    }

    @Test
    fun `non-image and non-page files are ignored`() {
        pushFile(55L, "0001.txt")
        pushFile(55L, "cover.jpg")
        pushFile(55L, "notes.md")
        index.loadAll()

        assertEquals(0, index.pageCount(55L), "only %04d.<image-ext> files are pages")
    }

    @Test
    fun `duplicate 4 and 8 digit files for one page pick the same deterministic winner (P2-5)`() {
        // 同 (gid,page) 的 4 位 legacy 副本与 8 位下载器副本：选择必须唯一且确定，
        // 绝不依赖 listFiles 顺序碰运气（P2-5 同名页歧义）。
        pushFile(66L, "0001.jpg")
        pushFile(66L, "00000001.jpg")
        index.loadAll()

        assertEquals(1, index.pageCount(66L), "同页两个文件在索引里只有一条")
        val ref = index.findPage(66L, 0)
        assertEquals("00000001.jpg", ref!!.fileName, "同优先级副本按位长更长（8 位）胜出")
        assertEquals("jpg", ref.ext)

        // selectPageFile 是共享规则（companion 纯函数）：同样的候选集必得出同一结论。
        val dir = gidDir(66L)
        assertEquals(
            "00000001.jpg",
            DownloadDirIndex.selectPageFile(dir.listFiles()!!.filter { it.isFile })!!.name,
        )
        assertEquals(
            "00000001.jpg",
            DownloadDirIndex.selectPageFile(listOf(File(dir, "0001.jpg"), File(dir, "00000001.jpg")))!!.name,
        )
    }

    @Test
    fun `long page numbers (5+ digits) are indexed`() {
        pushFile(56L, "12345.jpg")
        index.loadAll()

        assertEquals(1, index.pageCount(56L))
        assertNotNull(index.findPage(56L, 12344))
    }

    @Test
    fun `dir mtime change triggers a refresh without invalidate`() {
        val dir = gidDir(9L)
        pushFile(9L, "0001.jpg")
        index.loadAll()
        assertEquals(1, index.pageCount(9L))

        // 跨目录 mtime 失效：目录被重新写入（mtime 变化）后，索引在下一次
        // 访问时按需重扫，看到新增文件。
        pushFile(9L, "0002.gif")
        dir.setLastModified(dir.lastModified() + 10_000)

        assertEquals(2, index.pageCount(9L))
        assertNotNull(index.findPage(9L, 1))
    }

    @Test
    fun `invalidate drops stale content after files are removed`() {
        val dir = gidDir(9L)
        pushFile(9L, "0001.jpg")
        pushFile(9L, "0002.png")
        index.loadAll()
        assertEquals(2, index.pageCount(9L))

        File(dir, "0002.png").delete()
        dir.setLastModified(dir.lastModified() + 10_000)
        index.invalidate(9L)

        assertEquals(1, index.pageCount(9L))
        assertNull(index.findPage(9L, 1))
    }

    @Test
    fun `invalidate on a deleted directory yields zero`() {
        val dir = gidDir(3L)
        pushFile(3L, "0001.jpg")
        index.loadAll()
        assertEquals(1, index.pageCount(3L))

        dir.deleteRecursively()
        index.invalidate(3L)

        assertEquals(0, index.pageCount(3L))
    }

    @Test
    fun `Lazy scan picks up directories created after startup`() {
        // 启动后才推送的目录：无需 loadAll 重跑，首次访问按需建立索引。
        pushFile(42L, "0001.jpg")
        assertEquals(1, index.pageCount(42L))
        assertNotNull(index.findPage(42L, 0))
    }

    @Test
    fun `missing downloads root is a no-op`() {
        config.download.path = File(tempDir, "does-not-exist").absolutePath
        index = newIndex()
        index.loadAll()
        assertEquals(0, index.pageCount(1L))
    }

    // ---- 索引命中路径（entry.dir 自验，零根列目录）----

    @Test
    fun `index hit keeps findPage and dirFor consistent with the on-disk layout`() {
        // {gid}-{title} 命名 + 同页多扩展：索引建立后所有查询走命中路径
        // （interval > 0 完全跳过 ensureFresh 的指纹检查），返回值与磁盘一致。
        val titled = File(tempDir, "77-Cool Title").apply { mkdirs() }
        File(titled, "0001.webp").writeBytes(byteArrayOf(1, 2, 3))
        File(titled, "0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(titled, "0002.png").writeBytes(byteArrayOf(1, 2, 3))
        index = newIndex(60_000)
        index.loadAll()

        assertEquals(2, index.pageCount(77L))
        val first = index.findPage(77L, 0)
        assertNotNull(first)
        assertEquals("0001.jpg", first!!.fileName) // 扩展优先级在命中路径上依旧成立
        assertEquals("jpg", first.ext)
        assertEquals(3L, first.size)
        assertEquals("0002.png", index.findPage(77L, 1)!!.fileName)

        // dirFor 索引直读：返回缓存目录句柄；未知 gid 保持 null 语义。
        assertEquals(titled.absolutePath, index.dirFor(77L)!!.absolutePath)
        assertNull(index.dirFor(999L))

        // 二次访问（纯索引命中）结果一致。
        assertEquals(first, index.findPage(77L, 0))
        assertEquals(titled.absolutePath, index.dirFor(77L)!!.absolutePath)
    }

    // ---- rename 自愈：entry.dir 失效 → findDir 重找 → 重扫 ----

    @Test
    fun `renamed gid directory self-heals on the next lookup`() {
        val dir = gidDir(9L)
        pushFile(9L, "0001.jpg")
        // interval > 0：指纹检查被节流跳过，自愈只能来自 entry.dir 自验失败。
        index = newIndex(60_000)
        index.loadAll()
        assertEquals(1, index.pageCount(9L))

        val renamed = File(tempDir, "9-renamed")
        assertTrue(dir.renameTo(renamed), "arrange: rename the gid directory")

        assertEquals(1, index.pageCount(9L))
        assertEquals("0001.jpg", index.findPage(9L, 0)!!.fileName)
        assertEquals(renamed.absolutePath, index.dirFor(9L)!!.absolutePath)
    }

    // ---- TTL 节流：间隔 ≤0 每次都检；>0 到点才做指纹 listFiles ----

    @Test
    fun `ttl zero keeps externally created directories immediately visible`() {
        pushFile(1L, "0001.jpg")
        index.loadAll()
        assertEquals(1, index.pageCount(1L))

        // 间隔 0 = 每次都检：外部新建目录（复制缓存进来）即刻可见，无需重启。
        pushFile(2L, "0001.png")
        assertEquals(1, index.pageCount(2L))
        assertNotNull(index.findPage(2L, 0))
    }

    @Test
    fun `ttl throttle skips the root fingerprint check until the interval elapses`() {
        // 金丝雀（P-S3 后台化语义）：把根目录设为不可读（POSIX r 位；子树 stat
        // 走 x 位不受影响）。到点后的指纹检查一旦运行 → 指纹差异 → 只调度后台
        // 重建（请求线程零 walk、零同步 refresh）；在途期间请求继续用旧索引。
        // 后台完成后整表交换，下一次查询看到空索引（占位 {gid} 目录不存在，
        // 目录名是 1-titled）。
        val dir = File(tempDir, "1-titled").apply { mkdirs() }
        File(dir, "0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        index = newIndex(100)
        index.loadAll()
        assertEquals(1, index.pageCount(1L))

        assertTrue(tempDir.setReadable(false), "arrange: hide the root listing")
        try {
            // 间隔内：ensureFresh 直接返回，索引命中照常服务。
            assertEquals(1, index.pageCount(1L))

            // 到点后的下一次请求：指纹检查运行 → 只调度后台重建 → 请求继续
            // 用旧索引（绝不卡请求线程）。
            Thread.sleep(150)
            assertEquals(1, index.pageCount(1L), "rebuild in flight: requests keep serving the old index")

            // 后台重建完成后：新索引可见（整表交换）。
            index.awaitBackgroundIdleForTest()
            assertEquals(0, index.pageCount(1L))
        } finally {
            assertTrue(tempDir.setReadable(true), "cleanup: restore root listing")
        }

        // 恢复可读后按需重扫（miss 路径不受 TTL 节流），自愈回 1 页。
        assertEquals(1, index.pageCount(1L))
    }

    // ---- invalidate：生命周期事件立即重扫，不依赖指纹检查 ----

    @Test
    fun `invalidate forces a rescan even within the ttl window`() {
        gidDir(9L)
        pushFile(9L, "0001.jpg")
        // interval > 0：ensureFresh 被节流跳过，重扫只能由 invalidate 触发。
        index = newIndex(60_000)
        index.loadAll()
        assertEquals(1, index.pageCount(9L))

        pushFile(9L, "0002.gif") // 下载生命周期写入的新页
        index.invalidate(9L)

        assertEquals(2, index.pageCount(9L))
        assertEquals("0002.gif", index.findPage(9L, 1)!!.fileName)
    }

    // ---- P2-b：重复页 WARN 聚合（每 gid 每次重建 ≤1 条）----

    private fun captureIndexLogs(): Pair<ch.qos.logback.classic.Logger, ListAppender<ILoggingEvent>> {
        val logger = org.slf4j.LoggerFactory.getLogger(DownloadDirIndex::class.java) as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return logger to appender
    }

    @Test
    fun `duplicate pages aggregate into one WARN per gid per rebuild (P2-b)`() {
        // 3 个重复页（各 2 文件）+ 1 个正常页；另一个 gid 也有重复——各得一条汇总，
        // 互不混杂、不再逐页刷（线上 12-19 单日 29917 条、每条信息量相同）。
        pushFile(101L, "0001.jpg"); pushFile(101L, "00000001.jpg")
        pushFile(101L, "0002.webp"); pushFile(101L, "00000002.jpg")
        pushFile(101L, "0003.png"); pushFile(101L, "0003.webp")
        pushFile(101L, "0004.jpg")
        pushFile(102L, "0001.jpg"); pushFile(102L, "00000001.webp")

        val (logger, appender) = captureIndexLogs()
        try {
            index.loadAll()

            val warns = appender.list
                .filter { it.level == Level.WARN && it.formattedMessage.contains("duplicate page files") }
            assertEquals(2, warns.size, "每 gid 恰好一条汇总")

            val gid101 = warns.first { it.formattedMessage.contains("gid=101 ") }
            assertTrue(
                gid101.formattedMessage.contains("3 pages, 6 candidate files"),
                "汇总含重复页数与候选文件总数",
            )
            assertTrue(
                gid101.formattedMessage.contains("page=1: [00000001.jpg, 0001.jpg] using 00000001.jpg"),
                "示例含胜者与候选清单（候选按名升序、8 位前缀胜出）",
            )
            assertTrue(
                gid101.formattedMessage.contains("page=3: [0003.png, 0003.webp] using 0003.png"),
                "扩展名优先级在示例里依旧成立",
            )
            val gid102 = warns.first { it.formattedMessage.contains("gid=102 ") }
            assertTrue(gid102.formattedMessage.contains("1 pages, 2 candidate files"))
            assertFalse(gid102.formattedMessage.contains("gid=101"), "两个 gid 互不混杂")

            // 选择规则不变：索引胜者与 selectPageFile 一致（三路一致性锚点）。
            assertEquals(4, index.pageCount(101L))
            assertEquals("00000001.jpg", index.findPage(101L, 0)!!.fileName)
            assertEquals("00000002.jpg", index.findPage(101L, 1)!!.fileName)
            assertEquals("0003.png", index.findPage(101L, 2)!!.fileName)
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `duplicate summary caps examples and defers the full list to DEBUG (P2-b)`() {
        for (page in 1..5) {
            pushFile(103L, "%04d.jpg".format(page))
            pushFile(103L, "%08d.webp".format(page))
        }
        val (logger, appender) = captureIndexLogs()
        val previousLevel = logger.level
        logger.level = Level.DEBUG // 显式开 DEBUG：不依赖运行环境的 logback 缺省级别
        try {
            index.loadAll()
            val warn = appender.list.single {
                it.level == Level.WARN && it.formattedMessage.contains("duplicate page files")
            }
            assertTrue(warn.formattedMessage.contains("5 pages, 10 candidate files"))
            assertTrue(warn.formattedMessage.contains("(+2 more at DEBUG)"), "截断注明余量去向")
            assertFalse(warn.formattedMessage.contains("page=4:"), "被截断的示例不泄进 WARN")
            val debug = appender.list.single {
                it.level == Level.DEBUG && it.formattedMessage.contains("full duplicate page list")
            }
            assertTrue(debug.formattedMessage.contains("page=1:"))
            assertTrue(debug.formattedMessage.contains("page=5:"), "DEBUG 完整清单含全部 5 页")
        } finally {
            logger.level = previousLevel
            logger.detachAppender(appender)
        }
    }

    // ---- P2-b：同 gid 多目录——findDir 语义确定性解析 ----

    @Test
    fun `same-gid multiple directories index the newest per findDir semantics (P2-b)`() {
        val legacy = gidDir(501L) // {gid}
        pushFile(501L, "0001.jpg")
        val titled = File(tempDir, "501-Cool Title").apply { mkdirs() }
        File(titled, "0002.png").writeBytes(byteArrayOf(1, 2, 3))
        legacy.setLastModified(1_000_000)
        titled.setLastModified(2_000_000) // titled 更新

        index = newIndex(60_000) // 节流指纹检查：解析只能来自 loadAll 重建
        val (logger, appender) = captureIndexLogs()
        try {
            index.loadAll()

            // 一条诊断 INFO：多目录并存，列全部候选、指明选中者与旧条目。
            val info = appender.list.single {
                it.level == Level.INFO && it.formattedMessage.contains("directory resolution")
            }
            assertTrue(info.formattedMessage.contains("2 candidate(s)"))
            assertTrue(info.formattedMessage.contains("'501'"))
            assertTrue(info.formattedMessage.contains("'501-Cool Title'"))
            assertTrue(info.formattedMessage.contains("indexing '501-Cool Title'"))
            assertTrue(info.formattedMessage.contains("previous index entry: none"))

            assertEquals(1, index.pageCount(501L), "只索引最新目录；败者的页不合并")
            assertEquals("0002.png", index.findPage(501L, 1)!!.fileName)
            assertNull(index.findPage(501L, 0))
            assertEquals(titled.absolutePath, index.dirFor(501L)!!.absolutePath)
        } finally {
            logger.detachAppender(appender)
        }

        // findDir 回落路径（索引 miss）与索引条目一致：invalidate 后查询。
        index.invalidate(501L)
        assertEquals(titled.absolutePath, index.dirFor(501L)!!.absolutePath)
        assertEquals(1, index.pageCount(501L))
    }

    @Test
    fun `rebuild follows mtime not listing order for same-gid directories (P2-b)`() {
        // legacy 目录更新、titled 目录陈旧：胜者由 mtime 语义决定，绝不由
        // listFiles 枚举顺序（改前是「枚举序最后一个覆盖」）碰运气。
        val legacy = gidDir(503L)
        pushFile(503L, "0001.jpg")
        legacy.setLastModified(9_000_000)
        val titled = File(tempDir, "503-Older Title").apply { mkdirs() }
        File(titled, "0002.png").writeBytes(byteArrayOf(1, 2, 3))
        titled.setLastModified(1_000_000)

        index.loadAll()

        assertEquals(1, index.pageCount(503L))
        assertEquals(legacy.absolutePath, index.dirFor(503L)!!.absolutePath)
        assertEquals("0001.jpg", index.findPage(503L, 0)!!.fileName)
    }

    @Test
    fun `pickNewestDir breaks mtime ties by directory name deterministically (P2-b)`() {
        val a = File(tempDir, "502-a").apply { mkdirs(); setLastModified(5_000) }
        val b = File(tempDir, "502-b").apply { mkdirs(); setLastModified(5_000) }
        assertEquals(b, DownloadDirIndex.pickNewestDir(listOf(a, b)), "平局 → 目录名升序")
        assertEquals(b, DownloadDirIndex.pickNewestDir(listOf(b, a)), "与输入顺序无关")
        a.setLastModified(9_000)
        assertEquals(a, DownloadDirIndex.pickNewestDir(listOf(a, b)), "mtime 最新者胜")
    }

    // ---- P2-b：公共重解析入口 reResolveDir（根因区分诊断）----

    @Test
    fun `reResolveDir switches a stale-but-existing index entry to the newer directory (P2-b)`() {
        val stale = File(tempDir, "505-Stale").apply { mkdirs() }
        File(stale, "0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        stale.setLastModified(1_000_000)
        index = newIndex(60_000)
        index.loadAll()
        assertEquals(1, index.pageCount(505L))
        assertEquals(stale.absolutePath, index.dirFor(505L)!!.absolutePath)

        // 外部出现更新的同 gid 目录；旧目录仍存在但不再最新——「目录存在但索引陈旧」。
        val current = File(tempDir, "505-Current").apply { mkdirs() }
        File(current, "0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(current, "0002.png").writeBytes(byteArrayOf(1, 2, 3))
        current.setLastModified(9_000_000)

        val (logger, appender) = captureIndexLogs()
        try {
            assertEquals(2, index.reResolveDir(505L), "重解析返回新索引页数")
            val info = appender.list.single {
                it.level == Level.INFO && it.formattedMessage.contains("re-resolve gid=505")
            }
            assertTrue(
                info.formattedMessage.contains("still exists but '505-Current' is newer"),
                "根因诊断：目录存在但被更新者取代",
            )
        } finally {
            logger.detachAppender(appender)
        }

        assertEquals(current.absolutePath, index.dirFor(505L)!!.absolutePath)
        assertEquals(2, index.pageCount(505L))
    }

    @Test
    fun `reResolveDir drops the entry when the indexed directory vanished (P2-b)`() {
        val dir = gidDir(506L)
        pushFile(506L, "0001.jpg")
        index = newIndex(60_000)
        index.loadAll()
        assertEquals(1, index.pageCount(506L))

        dir.deleteRecursively()

        val (logger, appender) = captureIndexLogs()
        try {
            assertEquals(0, index.reResolveDir(506L), "根下无目录 → 0 页、条目摘除")
            val info = appender.list.single {
                it.level == Level.INFO && it.formattedMessage.contains("re-resolve gid=506")
            }
            assertTrue(info.formattedMessage.contains("had vanished"), "根因诊断：索引指向已消失目录")
        } finally {
            logger.detachAppender(appender)
        }

        assertNull(index.dirFor(506L))
        assertEquals(0, index.pageCount(506L))
    }
}
