package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.PageFileHashEntity
import com.hippo.anotherviewer.web.entity.PageFileHashId
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.PageFileHashRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.context.ApplicationEventPublisher
import java.security.MessageDigest
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Wave 3b：下载物化验收（memory → 下载池，零上游请求）。
 *
 * [DownloadService.downloadPage] 取页路径先查阅读页内存池（keyed 0-based gid/page；
 * 本函数 page 为 1-based 文件名口径 → 键映射 page - 1，findPage 先例）：
 * - 命中：池内字节直接走既有池写路径（writePageWithOutcome：V 门 → 原子落盘 →
 *   SHA-256 基线 upsert，origin=downloader），记账与上游成功路径同口径；
 *   **零上游请求**（上游软阻断/DOWN 期也能完成下载的红利）。
 * - 未命中 / V 门拒收 / 写失败：照常落回上游取页环（部分命中天然按页支持）。
 * - 池文件已存在：沿用既有 existingPages 排除语义（不重复计数、不再物化）。
 *
 * 队列/状态机/恢复语义一律未动。夹具形态与 DownloadServiceTest（S3 e2e 模板）一致。
 */
class DownloadServiceMaterializeTest {

    /** addDownload 会在 download.path 下建目录——用临时目录隔离，不污染模块 CWD。 */
    @TempDir
    lateinit var tempDir: java.io.File

    private lateinit var downloadRepository: DownloadInfoRepository
    private lateinit var labelRepository: DownloadLabelRepository
    private lateinit var availability: EhAvailabilityService
    private lateinit var downloadDirIndex: DownloadDirIndex
    private lateinit var historyRepository: com.hippo.anotherviewer.web.repository.HistoryInfoRepository
    private lateinit var pageFileHashRepository: PageFileHashRepository
    private lateinit var subscriptionMetaRepository: SubscriptionMetaRepository
    private lateinit var galleryLookup: GalleryLookupService
    private lateinit var sessionManager: SiteSessionManager
    private lateinit var imageCache: ImageCacheService
    private lateinit var hashStore: ConcurrentHashMap<PageFileHashId, PageFileHashEntity>
    private lateinit var service: DownloadService
    private lateinit var config: SiteCoreConfigProperties
    private lateinit var eventPublisher: ApplicationEventPublisher

    private val testGid = 42L
    private val testToken = "tok"
    private val validJpgSha256 = "24ac74130806ae02d7e4ee72881b977601999c6c9f94ee1545ed4830459b737f"

    @BeforeEach
    fun setUp() {
        downloadRepository = mock(DownloadInfoRepository::class.java)
        labelRepository = mock(DownloadLabelRepository::class.java)
        availability = mock(EhAvailabilityService::class.java)
        downloadDirIndex = mock(DownloadDirIndex::class.java)
        historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java)
        hashStore = ConcurrentHashMap()
        pageFileHashRepository = mock(PageFileHashRepository::class.java).apply {
            `when`(findByGidAndPage(anyLong(), anyInt()))
                .thenAnswer { inv ->
                    hashStore[PageFileHashId(inv.getArgument<Long>(0), inv.getArgument<Int>(1))]
                }
            `when`(save(any(PageFileHashEntity::class.java))).thenAnswer { inv ->
                val e = inv.getArgument<PageFileHashEntity>(0)
                hashStore[PageFileHashId(e.gid, e.page)] = e
                e
            }
        }
        subscriptionMetaRepository = mock(SubscriptionMetaRepository::class.java)
        galleryLookup = mock(GalleryLookupService::class.java)
        sessionManager = mock(SiteSessionManager::class.java)
        imageCache = mock(ImageCacheService::class.java)
        config = SiteCoreConfigProperties().apply {
            dataDir = tempDir.absolutePath
            download.path = java.io.File(tempDir, "downloads").absolutePath
        }
        eventPublisher = mock(ApplicationEventPublisher::class.java)
        service = DownloadService(
            downloadRepository,
            labelRepository,
            config,
            eventPublisher,
            imageCache,
            sessionManager,
            galleryLookup,
            mock(ServerConfigService::class.java),
            availability,
            downloadDirIndex,
            historyRepository,
            stubProvider("test-user"),
            pageFileHashRepository,
            subscriptionMetaRepository = subscriptionMetaRepository,
        )
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
    }

    /** Wave 0 classpath fixture（src/test/resources/integrity/，口径见 MANIFEST.sha256）。 */
    private fun fixture(name: String): ByteArray =
        javaClass.getResourceAsStream("/integrity/$name")!!.readBytes()

    /** 轮询等待异步 worker 落到终态（下载任务跑在 workerPool/pageExecutor 上）。 */
    private fun awaitUntil(timeoutMs: Long = 15_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) Thread.sleep(20)
    }

    /** MockWebServer 供给一页字节（downloadImage 走真实 OkHttp 客户端）。 */
    private fun startPageServer(bytes: ByteArray): MockWebServer =
        MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
        }

    /** A7-1: 纯 Mockito 单测不碰 SecurityContext——注入固定用户的 Provider stub。 */
    private fun stubProvider(name: String): com.hippo.anotherviewer.web.config.CurrentUsernameProvider =
        mock(com.hippo.anotherviewer.web.config.CurrentUsernameProvider::class.java)
            .apply { `when`(currentUsername()).thenReturn(name) }

    /** 最小 V 门合法 JPEG 字节列：FF D8 魔数 + 填充 + FF D9 尾（VGate V1/V2 语义），可区分来源。 */
    private fun minimalJpeg(fill: Byte): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(64) { fill } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private fun newRow(downloadDir: String): DownloadInfoEntity = DownloadInfoEntity().apply {
        id = 1L
        gid = testGid
        token = testToken
        title = "T"
        state = 0
        this.downloadDir = downloadDir
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ── 物化命中：零上游请求 ─────────────────────────────────────

    @Test
    fun `pool hit materializes the page into the download pool with zero upstream requests`() {
        val poolBytes = fixture("valid.jpg")
        // 上游 mock 已就位但绝不得被触及：物化命中 = 零上游请求（本 feature 的红利）。
        val server = startPageServer(poolBytes)
        try {
            val row = newRow(java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath)
            // 阅读页已把 page 0（0-based 池键）预热进内存池。
            `when`(imageCache.getCachedPageBytesInMemory(testGid, 0)).thenReturn(poolBytes)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(testGid, testToken)).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(testGid, testToken, 1)).thenReturn(server.url("/1.jpg").toString())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            val pageFile = java.io.File(row.downloadDir, "00000001.jpg")
            assertTrue(pageFile.isFile)
            assertTrue(pageFile.readBytes().contentEquals(poolBytes), "物化命中必须写入池内字节")
            // 完整性记录：与上游取页写路径同一口径（origin=downloader、0-based 基线行）。
            val baseline = hashStore[PageFileHashId(testGid, 0)]
            assertNotNull(baseline, "物化页必须建基线")
            assertEquals("downloader", baseline!!.origin)
            assertEquals(validJpgSha256, baseline.hash)
            // 红线钉死：池命中 → 上游 mock 零调用（页字节取 fetch 从未发起）。
            verify(imageCache).getCachedPageBytesInMemory(testGid, 0)
            verify(galleryLookup, never()).fetchImageUrl(anyLong(), anyString(), anyInt())
            assertEquals(0, server.requestCount, "物化命中不得触及上游 mock")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `partial hit materializes pool-warmed pages and fetches the rest upstream`() {
        val poolBytes = fixture("valid.jpg")
        val upstreamBytes = minimalJpeg(0x42)
        val server = startPageServer(upstreamBytes)
        try {
            val row = newRow(java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath)
            // 池只预热了 page 0（0-based）；page 1 未预热（mock 默认 null）→ 走上游。
            `when`(imageCache.getCachedPageBytesInMemory(testGid, 0)).thenReturn(poolBytes)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(testGid, testToken)).thenReturn(2)
            `when`(galleryLookup.fetchImageUrl(testGid, testToken, 2)).thenReturn(server.url("/2.jpg").toString())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(2, row.done)
            // 页 1（1-based 文件名）= 池物化（键 0）；页 2 = 上游取页。
            assertTrue(
                java.io.File(row.downloadDir, "00000001.jpg").readBytes().contentEquals(poolBytes),
                "池命中页必须写入池内字节"
            )
            assertTrue(
                java.io.File(row.downloadDir, "00000002.jpg").readBytes().contentEquals(upstreamBytes),
                "未命中页必须走上游取页"
            )
            verify(galleryLookup, never()).fetchImageUrl(testGid, testToken, 1)
            verify(galleryLookup).fetchImageUrl(testGid, testToken, 2)
            assertEquals(1, server.requestCount, "只有未命中页产生上游请求")
            assertEquals("downloader", hashStore[PageFileHashId(testGid, 0)]!!.origin)
            assertEquals(validJpgSha256, hashStore[PageFileHashId(testGid, 0)]!!.hash)
            assertEquals("downloader", hashStore[PageFileHashId(testGid, 1)]!!.origin)
            assertEquals(sha256(upstreamBytes), hashStore[PageFileHashId(testGid, 1)]!!.hash)
        } finally {
            server.shutdown()
        }
    }

    // ── 池文件已存在：沿用既有跳过语义 ───────────────────────────

    @Test
    fun `existing pool file skips the page without pool lookup or upstream traffic`() {
        val server = startPageServer(fixture("valid.jpg"))
        try {
            val dir = java.io.File(java.io.File(tempDir, "downloads"), "42").apply { mkdirs() }
            // 哨兵字节 ≠ 池字节：若被错误重材料化，文件内容会变成 valid.jpg。
            val sentinel = minimalJpeg(0x53)
            java.io.File(dir, "00000001.jpg").writeBytes(sentinel)

            val row = newRow(dir.absolutePath)
            // 池是热的——但已有页根本不该走到池查询（existingPages 排除在提交之前）。
            `when`(imageCache.getCachedPageBytesInMemory(anyLong(), anyInt())).thenReturn(fixture("valid.jpg"))
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(testGid, testToken)).thenReturn(1)

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done, "已有页计入 initialDone，不重复计数")
            assertTrue(
                java.io.File(dir, "00000001.jpg").readBytes().contentEquals(sentinel),
                "已有池文件必须原样保留（跳过，不重材料化）"
            )
            verify(imageCache, never()).getCachedPageBytesInMemory(anyLong(), anyInt())
            verify(galleryLookup, never()).fetchImageUrl(anyLong(), anyString(), anyInt())
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ── 未命中 / 拒收：落回上游 ─────────────────────────────────

    @Test
    fun `pool miss falls back to upstream fetch (simulated post-hot-rebuild empty pool)`() {
        val bytes = fixture("valid.jpg")
        val server = startPageServer(bytes)
        try {
            val row = newRow(java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath)
            // 模拟热重建后空池：物化拿不到条目 → 上游照常（best-effort by design，
            // 重启/热重建后阅读页重新打上游，下载池不受影响）。
            `when`(imageCache.getCachedPageBytesInMemory(anyLong(), anyInt())).thenReturn(null)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(testGid, testToken)).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(testGid, testToken, 1)).thenReturn(server.url("/1.jpg").toString())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertTrue(java.io.File(row.downloadDir, "00000001.jpg").readBytes().contentEquals(bytes))
            // 键口径钉死：1-based 文件名页 ↔ 0-based 池键（page - 1，findPage 先例）。
            verify(imageCache).getCachedPageBytesInMemory(testGid, 0)
            verify(galleryLookup).fetchImageUrl(testGid, testToken, 1)
            assertEquals(1, server.requestCount)
            assertNotNull(hashStore[PageFileHashId(testGid, 0)])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `pool bytes rejected by V gate fall back to upstream fetch`() {
        val bytes = fixture("valid.jpg")
        val server = startPageServer(bytes)
        try {
            val row = newRow(java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath)
            // 池内字节是截断页（V 门拒收）：不落盘、不建基线，落回上游取页。
            `when`(imageCache.getCachedPageBytesInMemory(testGid, 0)).thenReturn(fixture("truncated.jpg"))
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(testGid, testToken)).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(testGid, testToken, 1)).thenReturn(server.url("/1.jpg").toString())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertTrue(
                java.io.File(row.downloadDir, "00000001.jpg").readBytes().contentEquals(bytes),
                "V 门拒收的池字节不得落盘；上游字节照常写入"
            )
            verify(galleryLookup).fetchImageUrl(testGid, testToken, 1)
            assertEquals(1, server.requestCount)
            assertEquals(validJpgSha256, hashStore[PageFileHashId(testGid, 0)]!!.hash)
        } finally {
            server.shutdown()
        }
    }
}
