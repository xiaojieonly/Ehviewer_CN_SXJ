package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryComment
import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.argThatK
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.eq
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.DownloadAddRequest
import com.hippo.anotherviewer.web.dto.DownloadProgress
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.PageFileHashEntity
import com.hippo.anotherviewer.web.entity.PageFileHashId
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.PageFileHashRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.times
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.dao.CannotAcquireLockException
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
/**
 * Pins the G4 metrics fixes and the EH-DOWN download-start semantics
 * (plan-2026-08-30 §3.2/§3.3): state counts via COUNT SQL (countByState,
 * no entity materialisation) and immediate FAILED instead of a silent
 * pending task while EH is DOWN.
 *
 * 另含文件完整性 Wave 2（S3）下载写入钩子测试：V 门拒收不落盘不建基线
 * （截断页 → FAILED 计入重试）、合法页落盘 + SHA-256 基线（origin=downloader，
 * 0-based 页号）、覆盖写刷新基线。fixtures 取 Wave 0 classpath /integrity/。
 */
class DownloadServiceTest {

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
    private lateinit var hashStore: ConcurrentHashMap<PageFileHashId, PageFileHashEntity>
    private lateinit var service: DownloadService
    private lateinit var config: SiteCoreConfigProperties
    private lateinit var eventPublisher: ApplicationEventPublisher

    @BeforeEach
    fun setUp() {
        downloadRepository = mock(DownloadInfoRepository::class.java)
        labelRepository = mock(DownloadLabelRepository::class.java)
        availability = mock(EhAvailabilityService::class.java)
        downloadDirIndex = mock(DownloadDirIndex::class.java)
        historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java)
        hashStore = ConcurrentHashMap()
        pageFileHashRepository = mock(PageFileHashRepository::class.java).apply {
            `when`(findByGidAndPage(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt()))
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
        // v4（WP3）：回收站根 = {dataDir}/trash——dataDir 指到 @TempDir，删除路径的事件
        // 移动不会污染仓库工作目录。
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
            mock(ImageCacheService::class.java),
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

    // ── W1: 下载列表 uploader/pages 映射（GalleryInfoBase 列，WebUI 下载页展示） ──

    @Test
    fun `listDownloads maps uploader and pages from the entity`() {
        val full = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok"; title = "T"
            uploader = "someone"; pages = 42
        }
        val bare = DownloadInfoEntity().apply {
            id = 2L; gid = 43L; token = "tok2"; title = "T2"
        }
        `when`(downloadRepository.findAllByDeletedFalse(any(org.springframework.data.domain.Pageable::class.java)))
            .thenReturn(org.springframework.data.domain.PageImpl(listOf(full, bare)))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(2L)
        `when`(historyRepository.findByGidIn(any<Collection<Long>>())).thenReturn(emptyList())

        val response = service.listDownloads()

        val byGid = response.downloads.associateBy { it.gid }
        assertEquals("someone", byGid[42L]!!.uploader)
        assertEquals(42, byGid[42L]!!.pages)
        // 空态：实体列缺省 → uploader=null、pages=0。
        assertNull(byGid[43L]!!.uploader)
        assertEquals(0, byGid[43L]!!.pages)
    }

    @Test
    fun `getDownloadInfo maps uploader and pages on the single-row path`() {
        val row = DownloadInfoEntity().apply {
            id = 5L; gid = 77L; token = "tok"; title = "T"
            uploader = "uploader-77"; pages = 9
        }
        `when`(downloadRepository.findById(5L)).thenReturn(Optional.of(row))

        val item = service.getDownloadInfo(5L)!!

        assertEquals("uploader-77", item.uploader)
        assertEquals(9, item.pages)
    }

    @Test
    fun `state counts use countByStateAndDeletedFalse instead of loading entities`() {
        // A7-2（D8）: stats 计数不计墓碑（COUNT SQL，不加载实体，语义同前）。
        `when`(downloadRepository.countByStateAndDeletedFalse(3)).thenReturn(9171L)
        `when`(downloadRepository.countByStateAndDeletedFalse(4)).thenReturn(3L)

        assertEquals(9171L, service.getCompletedDownloadCount())
        assertEquals(3L, service.getFailedDownloadCount())

        verify(downloadRepository).countByStateAndDeletedFalse(3)
        verify(downloadRepository).countByStateAndDeletedFalse(4)
        verify(downloadRepository, never()).findByStateAndDeletedFalse(3)
        verify(downloadRepository, never()).findByStateAndDeletedFalse(4)
    }

    @Test
    fun `listDownloads fills readProgress with one batched history query (S10)`() {
        val row = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok42"; title = "T"; total = 10; done = 5
        }
        val rowNoHistory = DownloadInfoEntity().apply {
            id = 2L; gid = 43L; token = "tok43"; title = "T2"
        }
        `when`(downloadRepository.findAllByDeletedFalse(any(org.springframework.data.domain.Pageable::class.java)))
            .thenReturn(org.springframework.data.domain.PageImpl(listOf(row, rowNoHistory)))
        `when`(historyRepository.findByGidIn(listOf(42L, 43L))).thenReturn(
            listOf(com.hippo.anotherviewer.web.entity.HistoryInfoEntity().apply {
                gid = 42L; token = "tok42"; page = 7
            })
        )

        val response = service.listDownloads()

        val byGid = response.downloads.associateBy { it.gid }
        assertEquals(7, byGid[42L]!!.readProgress)
        // 无历史行 → 0（未读），与其他列表端点语义一致。
        assertEquals(0, byGid[43L]!!.readProgress)
        verify(historyRepository).findByGidIn(listOf(42L, 43L))
    }

    @Test
    fun `list limit above 500 is clamped back to 500`() {
        // 分页契约：limit 钳制 [1,500]（2026-09-06 回滚 098f1c04 的 100_000
        // 放宽）——size 以 500 进 PageRequest，返回行数同步受钳。
        val rows = (1..500L).map {
            DownloadInfoEntity().apply { id = it; gid = it; token = "t$it"; title = "T$it" }
        }
        `when`(
            downloadRepository.findAllByDeletedFalse(any(org.springframework.data.domain.Pageable::class.java))
        ).thenReturn(org.springframework.data.domain.PageImpl(rows))
        `when`(
            historyRepository.findByGidIn(any<Collection<Long>>())
        ).thenReturn(emptyList())
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(500L)

        val response = service.listDownloads(limit = 100_000)

        assertEquals(500, response.downloads.size)
        assertEquals(500, response.total)
        // Pageable 拿到的 size 被钳到 500，而非透传 100_000。
        org.mockito.Mockito.verify(downloadRepository).findAllByDeletedFalse(
            com.hippo.anotherviewer.web.argThatK<org.springframework.data.domain.Pageable> { it.pageSize == 500 }
        )
    }

    @Test
    fun `list sort keeps its primary key and appends an id tie-break`() {
        // P0（2026-12-12）：time 是毫秒墙钟，同一毫秒批量加入的多行取值相同；
        // SQL 层排序若只有 time 主键，SQLite 不保证并列行次序，翻页会漂移。
        // 修复后每个分支末尾都追加 id 升序，且 time/title 主语义与未知值
        // 回落 time_desc 的既有契约不变。
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java)))
            .thenReturn(PageImpl(emptyList<DownloadInfoEntity>()))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(historyRepository.findByGidIn(any<Collection<Long>>())).thenReturn(emptyList())

        fun ordersOf(sort: String): List<Pair<String, Sort.Direction>> {
            // 清掉 stubbing 与上一次调用的记录，保证 verify 恰好看到本轮的仓库调用。
            clearInvocations(downloadRepository)
            var captured: Pageable? = null
            service.listDownloads(sort = sort)
            // 用 argThatK 在匹配时把 Pageable 抄出来：ArgumentCaptor.capture() 在
            // Kotlin 非空参数位置会触发 checkNotNullExpressionValue，Mockito 的
            // 契约返回值是 null，会误伤测试本身（captureK 的 returnsNotNull contract
            // 在本模块对 T=Pageable 未生效）。
            verify(downloadRepository).findAllByDeletedFalse(
                argThatK<Pageable> { pageable ->
                    captured = pageable
                    true
                }
            )
            val sortSpec = requireNotNull(captured).sort
            return sortSpec.toList().map { it.property to it.direction }
        }

        assertEquals(
            listOf("time" to Sort.Direction.DESC, "id" to Sort.Direction.ASC),
            ordersOf("time_desc"),
        )
        assertEquals(
            listOf("time" to Sort.Direction.ASC, "id" to Sort.Direction.ASC),
            ordersOf("time_asc"),
        )
        assertEquals(
            listOf("title" to Sort.Direction.ASC, "id" to Sort.Direction.ASC),
            ordersOf("title_asc"),
        )
        assertEquals(
            listOf("title" to Sort.Direction.DESC, "id" to Sort.Direction.ASC),
            ordersOf("title_desc"),
        )
        // 未知取值仍回落默认 time_desc，只是多了末位 id 键。
        assertEquals(
            listOf("time" to Sort.Direction.DESC, "id" to Sort.Direction.ASC),
            ordersOf("bogus"),
        )
    }

    @Test
    fun `regex page orders equal time rows by id so pages do not drift`() {
        // 内存谓词页（regex 路径）与 SQL 层排序同口径：三条 time 完全相同的
        // 行以乱序（id 3,1,2）进入比较器，tie-break 后必须稳定升序输出；
        // 否则 offset 翻页会出现重复/漏行。
        fun proj(id: Long): DownloadInfoRepository.TitleProjection =
            object : DownloadInfoRepository.TitleProjection {
                override val id: Long = id
                override val title: String? = "Same"
                override val titleJpn: String? = null
                override val simpleTags: String? = null
                override val time: Long = 1_700_000_000_000L
            }

        `when`(downloadRepository.findTitlesByLabel(any())).thenReturn(listOf(proj(3L), proj(1L), proj(2L)))
        `when`(downloadRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(
            listOf(1L, 2L, 3L).map {
                DownloadInfoEntity().apply { id = it; gid = 100L + it; token = "t$it"; title = "Same" }
            },
        )
        `when`(historyRepository.findByGidIn(any<Collection<Long>>())).thenReturn(emptyList())

        val response = service.listDownloads(q = ".*", regex = true, sort = "time_desc")

        assertEquals(listOf(1L, 2L, 3L), response.downloads.map { it.id })
    }

    @Test
    fun `restartAll skips disk-verified rows and restarts the rest`() {
        `when`(availability.isBlocked()).thenReturn(false)
        // DownloadDirs.resolve：相对 downloadDir 原样采用 → CWD 下建测试目录。
        val dir = java.io.File("dl-test-42").apply { mkdirs() }
        try {
            java.io.File(dir, "0001.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0002.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0003.jpg").writeBytes(ByteArray(10))
            val verified = DownloadInfoEntity().apply {
                id = 1L; gid = 42L; token = "tok-v"; total = 3; done = 3
                state = 3; downloadDir = "dl-test-42" // 相对路径 → resolve 原样返回
            }
            `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(listOf(verified))
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(verified))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

            val restarted = service.restartAllDownloads()

            assertEquals(0, restarted) // verified 行跳过；无其他行可重下
            // 差分短路（2026-10-11）：已是目标态的行零落库——重复点击不再对
            // 8800 行各写一次，避开启动期回填的 SQLite 写争用。
            verify(downloadRepository, never()).save(verified)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `restartAll verifies blank-downloadDir rows via gid-title disk dir (2026-10-11 stuck-row regression)`() {
        // 线上实例：gid=3618832 行 downloadDir 为空、state=1、total=1984/done=1984，
        // 磁盘内容在 `{gid}-{title}` 目录（292MB 全在）——旧校验只找裸 <gid>
        // 目录 → 永远不通过；旧守卫对 state=1 一律拒绝重启 → 行卡死 Wait。
        `when`(availability.isBlocked()).thenReturn(false)
        val downloadsRoot = java.io.File(tempDir, "downloads").apply { mkdirs() }
        val dir = java.io.File(downloadsRoot, "4246396-Some Title").apply { mkdirs() }
        java.io.File(dir, "00000001.webp").writeBytes(ByteArray(10))
        java.io.File(dir, "00000002.webp").writeBytes(ByteArray(10))
        java.io.File(dir, "00000003.webp").writeBytes(ByteArray(10))
        val stuck = DownloadInfoEntity().apply {
            id = 9021L; gid = 4246396L; token = ""; total = 3; done = 3
            state = 1; downloadDir = "" // App 推送行：无路径记录
        }
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(listOf(stuck))
        `when`(downloadRepository.findById(9021L)).thenReturn(Optional.of(stuck))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        val restarted = service.restartAllDownloads()

        assertEquals(0, restarted)
        verify(downloadRepository).save(
            org.mockito.ArgumentMatchers.argThat<DownloadInfoEntity> { it.id == 9021L && it.state == 3 && it.done == 3 }
        )
        // 索引刷新改为后台异步：请求线程绝不再吃同步全量 walk。
        verify(downloadDirIndex).refreshAsync()
        verify(downloadDirIndex, never()).refresh()
    }

    @Test
    fun `restartAll seals total-unknown rows from disk without network (App-synced rows)`() {
        // App 同步行不带页数（total=0）：磁盘有 N 个页文件 → 封存 total=done=N、
        // state=3（磁盘为权威，零网络）。线上 8732 行即此形态——旧的「total 未决
        // →重下」把它们全部扔进下载队列（394s 请求 + 回源风暴）。
        `when`(availability.isBlocked()).thenReturn(false)
        val downloadsRoot = java.io.File(tempDir, "downloads").apply { mkdirs() }
        val dir = java.io.File(downloadsRoot, "12345-Titled").apply { mkdirs() }
        repeat(4) { i -> java.io.File(dir, "%04d.jpg".format(i + 1)).writeBytes(ByteArray(10)) }
        val row = DownloadInfoEntity().apply {
            id = 21L; gid = 12345L; token = "t"; total = 0; done = 0; state = 1
            downloadDir = ""
        }
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(listOf(row))
        `when`(downloadRepository.findById(21L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        val restarted = service.restartAllDownloads()

        assertEquals(0, restarted)
        verify(downloadRepository).save(
            org.mockito.ArgumentMatchers.argThat<DownloadInfoEntity> {
                it.id == 21L && it.state == 3 && it.total == 4 && it.done == 4
            }
        )
    }

    @Test
    fun `restartAll seals via index page count without touching disk`() {
        // 索引页数优先（内存查表；每 30s 至多一次根指纹检查）：索引已覆盖的行
        // 不再列目录——8800 行规模下逐行列目录会把重建拖成分钟级。
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadDirIndex.pageCount(222L)).thenReturn(7)
        val row = DownloadInfoEntity().apply {
            id = 31L; gid = 222L; token = "t"; total = 0; done = 0; state = 0
            // 磁盘上并不存在（索引是唯一证据来源 → 证明走了索引快路径）
            downloadDir = java.io.File(tempDir, "downloads/222-NotOnDisk").absolutePath
        }
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(listOf(row))
        `when`(downloadRepository.findById(31L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        val restarted = service.restartAllDownloads()

        assertEquals(0, restarted)
        verify(downloadRepository).save(
            org.mockito.ArgumentMatchers.argThat<DownloadInfoEntity> {
                it.id == 31L && it.state == 3 && it.total == 7 && it.done == 7
            }
        )
    }

    @Test
    fun `startDownload restarts a zombie row in activity state without a live task`() {
        // 服务重启后 DB 残留 state=1/2 而没有任何任务（僵尸行）：旧守卫按状态
        // 一律拒绝 → 「开始」「全部下载」全是空操作。用 EH 熔断作探针——必须
        // 越过分区守卫走到熔断标记 FAILED，才证明僵尸行已可被重新启动。
        `when`(availability.isBlocked()).thenReturn(true)
        val zombie = DownloadInfoEntity().apply {
            id = 7L; gid = 555L; token = "t"; state = 2; total = 10
        }
        `when`(downloadRepository.findById(7L)).thenReturn(Optional.of(zombie))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        val started = service.startDownload(7L)

        assertEquals(false, started) // EH DOWN → 不跑；但已越过分区守卫
        verify(downloadRepository).save(
            org.mockito.ArgumentMatchers.argThat<DownloadInfoEntity> { it.id == 7L && it.state == 4 }
        )
    }

    @Test
    fun `restartAll restarts rows whose disk content is short of a known total`() {
        // total 已知但磁盘缺页（真实缺失行）：不走封存，必须重新排队下载。
        // 用 EH 熔断作探针：必须进入 startDownload 才会写 FAILED——证明这是
        // 下载管线路径而非封存路径（封存会写 state=3）。
        `when`(availability.isBlocked()).thenReturn(true)
        val downloadsRoot = java.io.File(tempDir, "downloads").apply { mkdirs() }
        val dir = java.io.File(downloadsRoot, "777-Short").apply { mkdirs() }
        java.io.File(dir, "0001.jpg").writeBytes(ByteArray(10))
        val short = DownloadInfoEntity().apply {
            id = 11L; gid = 777L; token = "t"; total = 10; done = 1; state = 1
            downloadDir = dir.absolutePath
        }
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(listOf(short))
        `when`(downloadRepository.findById(11L)).thenReturn(Optional.of(short))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        val restarted = service.restartAllDownloads()

        assertEquals(0, restarted) // 熔断拦截（探针口径）
        verify(downloadRepository).save(
            org.mockito.ArgumentMatchers.argThat<DownloadInfoEntity> { it.id == 11L && it.state == 4 }
        )
    }

    @Test
    fun `completeIfVerified only upgrades when disk holds full pages`() {
        val dir = java.io.File("dl-test-99").apply { mkdirs() }
        try {
            java.io.File(dir, "0001.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0002.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0003.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0004.jpg").writeBytes(ByteArray(10))
            java.io.File(dir, "0005.jpg").writeBytes(ByteArray(10))

            val entity = DownloadInfoEntity().apply {
                id = 7L; gid = 99L; token = "tok"; total = 5; done = 2; state = 0
                downloadDir = "dl-test-99"
            }
            `when`(downloadRepository.findAllByGid(99L)).thenReturn(listOf(entity))
            `when`(downloadRepository.findById(7L)).thenReturn(Optional.of(entity))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

            service.completeIfVerified(99L)

            assertEquals(3, entity.state)
            assertEquals(5, entity.done)
            verify(downloadRepository).save(entity)
            verify(downloadDirIndex).invalidate(99L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `startDownload marks the task FAILED with EH_UNAVAILABLE error while blocked`() {
        `when`(availability.isBlocked()).thenReturn(true)
        val entity = DownloadInfoEntity().apply {
            id = 1
            gid = 42L
            token = "tok"
            state = 0
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(entity))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        assertFalse(service.startDownload(1L))
        assertEquals(4, entity.state, "blocked start must FAILED immediately")
        assertEquals("EH_UNAVAILABLE: EH 平台当前不可达", entity.error)
        verify(downloadRepository).save(entity)
    }

    @Test
    fun `startDownload checks availability even for resumable paused tasks`() {
        // DOWN 重新开始：paused(0) 任务不被静默改回 1（无 worker、保持可重试的 FAILED 语义）。
        `when`(availability.isBlocked()).thenReturn(true)
        val entity = DownloadInfoEntity().apply {
            id = 1
            gid = 42L
            token = "tok"
            state = 0
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(entity))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        service.startDownload(1L)

        assertEquals(4, entity.state)
    }

    // ── A7-1: 统一 stamping + worker 线程规则（§3.4） ──

    @Test
    fun `addDownload stamps username and lastModified on the new row`() {
        `when`(downloadRepository.findAllByGid(77L)).thenReturn(emptyList())

        assertTrue(service.addDownload(DownloadAddRequest(gid = 77L, token = "a1b2c3d4e5", title = "T", thumb = null)))

        verify(downloadRepository).save(
            argThatK {
                it.gid == 77L && it.username == "test-user" && it.lastModified > 0 && it.time > 0
            }
        )
    }

    @Test
    fun `addDownload rejects masked serial titles and dirs (privacy boundary)`() {
        // 打码开关只应影响响应展示，绝不让脱敏序列号落库：打码期间前端只持有
        // `#gid` 标题——add 拒收（置空），目录名随之回落纯 gid（不再产生
        // `gid-#gid` 目录，线上 9022/9023 即此产物）；真标题由下载管线回填。
        `when`(downloadRepository.findAllByGid(77L)).thenReturn(emptyList())

        assertTrue(service.addDownload(DownloadAddRequest(gid = 77L, token = "a1b2c3d4e5", title = "#77", thumb = null)))

        verify(downloadRepository).save(
            argThatK {
                it.gid == 77L && it.title == null &&
                    !it.downloadDir!!.contains("#") && it.downloadDir!!.endsWith("77")
            }
        )
    }

    @Test
    fun `download pipeline backfills real title for masked-title rows (privacy boundary)`() {
        // 打码期入库的存量行（title=#gid）：详情页与页数同源（10 分钟缓存）拿
        // 真标题回填——打码关闭后列表展示真标题，不再残留序列号。
        val server = startPageServer(fixture("valid.jpg"))
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L; gid = 42L; token = "tok"; title = "#42"; titleJpn = ""
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
            `when`(galleryLookup.bestEffortDetail(42L, "tok")).thenReturn(
                com.hippo.anotherviewer.client.data.GalleryDetail().apply {
                    title = "Real Title"
                    titleJpn = "リアルタイトル"
                }
            )

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals("Real Title", row.title)
            assertEquals("リアルタイトル", row.titleJpn)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline never overwrites an existing real title`() {
        // 已有真标题的行（App 推送/正常添加）是权威：补全逻辑只填空位，绝不改写
        // 已有标题/副标题——即便详情返回了另一个（罗马字）标题。
        val dir = java.io.File(java.io.File(tempDir, "downloads"), "42")
        dir.mkdirs()
        java.io.File(dir, "00000001.webp").writeBytes(ByteArray(8) { 1 })
        val row = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok"; title = "Real Existing Title"; titleJpn = "既存"
            state = 0; total = 1
            downloadDir = dir.absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        `when`(galleryLookup.bestEffortDetail(42L, "tok")).thenReturn(
            com.hippo.anotherviewer.client.data.GalleryDetail().apply {
                title = "Api Romanized Title"
                titleJpn = "API のサブタイトル"
                uploader = "api-uploader"
                category = 2
                pages = 1
            }
        )

        assertTrue(service.startDownload(1L))
        awaitUntil { row.state == 3 }

        assertEquals("Real Existing Title", row.title)
        assertEquals("既存", row.titleJpn)
        // 空位照常补（上传者是空的），证明回填逻辑仍在跑、只是不覆盖标题。
        assertEquals("api-uploader", row.uploader)
        assertEquals(2, row.category)
    }

    @Test
    fun `download pipeline skips the detail request when every metadata field is present`() {
        // 元数据齐全的行不发详情请求：管线不因补全逻辑给每次下载加一次上游往返。
        val dir = java.io.File(java.io.File(tempDir, "downloads"), "42")
        dir.mkdirs()
        java.io.File(dir, "00000001.webp").writeBytes(ByteArray(8) { 1 })
        val row = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok"; title = "Full Title"; titleJpn = "副題"
            uploader = "up"; simpleTags = "tag:a,b"; simpleLanguage = "language:chinese"
            category = 2; pages = 1; rating = 4.5f; posted = "2023-01-01 00:00"
            state = 0; total = 1
            downloadDir = dir.absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        assertTrue(service.startDownload(1L))
        awaitUntil { row.state == 3 }

        verify(galleryLookup, never()).bestEffortDetail(42L, "tok")
    }

    @Test
    fun `state writes bump lastModified but never write username`() {
        // startDownload 的 EH-DOWN 状态写（等价 updateEntity 路径）：state 变更是同步
        // 可见字段 → bump lastModified；worker/请求线程规则：username 不写。
        val entity = DownloadInfoEntity().apply {
            id = 1
            gid = 42L
            token = "tok"
            state = 0
            lastModified = 3L
        }
        `when`(availability.isBlocked()).thenReturn(true)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(entity))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        assertFalse(service.startDownload(1L))

        assertEquals(4, entity.state)
        assertTrue(entity.lastModified > 3L)
        assertNull(entity.username)
    }

    @Test
    fun `updateEntity skips tombstoned rows so state writes cannot resurrect them`() {
        // deleteDownload 后 cancelDownload 的终态写不得复活墓碑（deleted=true 行直接跳过）。
        val tombstone = DownloadInfoEntity().apply {
            id = 2
            gid = 43L
            token = "tok"
            state = 2
            deleted = true
        }
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(tombstone))

        assertTrue(service.cancelDownload(2L))

        assertEquals(2, tombstone.state) // 状态写被跳过
        verify(downloadRepository, never()).save(any(DownloadInfoEntity::class.java))
    }

    @Test
    fun `pauseDownload flushes the pending progress frame before writing the paused state (P2-2)`() {
        // 修复前：requestStop 后锁内直接 state=0，pending 的 done 帧滞留（drain 守卫
        // 跳过暂停行，帧永远落不了库）——行 done 停在旧值。修复后：锁内先 flush
        // （行状态仍是 2，合法写 done）再写暂停态，行 done 反映暂停瞬间真实进度。
        val persister = DownloadProgressPersister(
            downloadRepository,
            scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor().apply { shutdownNow() },
        )
        val serviceWithPersister = DownloadService(
            downloadRepository,
            labelRepository,
            SiteCoreConfigProperties().apply {
                download.path = java.io.File(tempDir, "downloads").absolutePath
            },
            mock(ApplicationEventPublisher::class.java),
            mock(ImageCacheService::class.java),
            sessionManager,
            galleryLookup,
            mock(ServerConfigService::class.java),
            availability,
            downloadDirIndex,
            historyRepository,
            stubProvider("test-user"),
            pageFileHashRepository,
            progressPersister = persister,
        )
        val entity = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok"; state = 2; total = 10; done = 2
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(entity))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        persister.record(1L, 7) // 页 worker 上报的最新进度（尚未落库）
        assertTrue(serviceWithPersister.pauseDownload(1L))

        assertEquals(0, entity.state, "暂停态必须落地")
        assertEquals(7, entity.done, "pending 的最新 done 必须在暂停写之前落库（P2-2）")

        // 幂等收尾：此后任何 flush 都不会再有该 id 的残帧可写。
        persister.flushAll()
        assertEquals(7, entity.done)
        assertEquals(0, entity.state)
    }

    // ── A7-2: 软删 / 复活 / 过滤 ──

    @Test
    fun `deleteDownload tombstones the row and hands the content dir to the trash handler (v4)`() {
        // v4（WP3）：内容目录不再就地删除——发 DownloadTombstonedEvent，由
        // TrashMoveHandler 在事务提交后移入 {dataDir}/trash（可恢复）。本用例用
        // 直构 handler 模拟 AFTER_COMMIT 监听并断言目录确实进了回收站。
        val dir = java.io.File(java.io.File(tempDir, "downloads"), "71-Del Title").apply { mkdirs() }
        java.io.File(dir, "0001.jpg").writeBytes(ByteArray(10))
        val row = DownloadInfoEntity().apply {
            id = 7L; gid = 71L; token = "tok"; state = 3
            downloadDir = dir.absolutePath; lastModified = 3L
        }
        `when`(downloadRepository.findById(7L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.existsById(7L)).thenReturn(true)
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        assertTrue(service.deleteDownload(7L))

        // 行墓碑化：行保留、deleted=true、水位 bump（不物理删）；目录原地未动
        // （移动发生在事务提交后的监听器里）。
        assertTrue(row.deleted)
        assertTrue(row.lastModified > 3L)
        verify(downloadRepository, never()).deleteById(7L)
        assertTrue(dir.isDirectory)

        // 事件发布（事务提交后由 handler 移动）。
        val captor = org.mockito.ArgumentCaptor.forClass(DownloadTombstonedEvent::class.java)
        verify(eventPublisher).publishEvent(captureK(captor))
        assertEquals(71L, captor.value.gid)
        assertEquals(dir.absolutePath, captor.value.downloadDir)

        // 模拟 AFTER_COMMIT：目录被移入回收站，不再留在 downloads 根下。
        TrashMoveHandler(config).onDownloadTombstoned(captor.value)
        assertFalse(dir.exists())
        assertTrue(java.io.File(java.io.File(tempDir, "trash"), "71-Del Title").isDirectory)
    }

    @Test
    fun `addDownload resurrects a tombstoned row instead of rejecting`() {
        val tombstone = DownloadInfoEntity().apply {
            id = 9L; gid = 91L; token = "old"; title = "Old"; state = 3; done = 7
            deleted = true
        }
        `when`(downloadRepository.findAllByGid(91L)).thenReturn(listOf(tombstone))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }

        assertTrue(service.addDownload(DownloadAddRequest(gid = 91L, token = "new", title = "New", thumb = null)))

        assertTrue(tombstone.deleted.not())
        assertEquals("new", tombstone.token)
        assertEquals(0, tombstone.state)
        assertEquals(0, tombstone.done)
        assertTrue(tombstone.lastModified > 0)
        verify(downloadRepository, never()).deleteById(9L)
    }

    @Test
    fun `getDownloadInfo returns null for a tombstoned row`() {
        val tombstone = DownloadInfoEntity().apply { id = 3L; gid = 44L; token = "tok"; deleted = true }
        `when`(downloadRepository.findById(3L)).thenReturn(Optional.of(tombstone))

        assertNull(service.getDownloadInfo(3L))
    }

    @Test
    fun `listDownloads queries live rows only across label and default paths`() {
        // A7-2（D1）: 默认路径与 label 路径都走 deleted=false 查询（total 同步）。
        val live = DownloadInfoEntity().apply { id = 1L; gid = 42L; token = "tok"; title = "T" }
        `when`(downloadRepository.findAllByDeletedFalse(any(org.springframework.data.domain.Pageable::class.java)))
            .thenReturn(org.springframework.data.domain.PageImpl(listOf(live)))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(1L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())
        `when`(historyRepository.findByGidIn(any<Collection<Long>>())).thenReturn(emptyList())

        val response = service.listDownloads()

        assertEquals(1, response.total)
        verify(downloadRepository, never()).findAll(any(org.springframework.data.domain.Pageable::class.java))
        verify(downloadRepository, never()).count()

        `when`(downloadRepository.findByLabelAndDeletedFalse(eq(5), any(org.springframework.data.domain.Pageable::class.java)))
            .thenReturn(org.springframework.data.domain.PageImpl(listOf(live)))
        `when`(downloadRepository.countByLabelAndDeletedFalse(5)).thenReturn(1L)

        assertEquals(1, service.listDownloads(labelId = 5).total)
    }

    @Test
    fun `startAll restartAll pauseAll skip tombstones`() {
        // A7-2（D5/D6/D7）: 生命周期批量遍历用 deleted=false 查询。
        val waiting = DownloadInfoEntity().apply { id = 1L; gid = 42L; token = "tok"; state = 0 }
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(waiting))
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(emptyList())
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(waiting.copyLike()))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        // EH 熔断短路 startDownload：本用例只钉生命周期查询口径——若放行会派生
        // 异步 worker 在 @TempDir 里跑 runDownload，清理与 worker 写目录竞态
        // （全量并行下偶发 "Failed to delete temp directory"）。
        `when`(availability.isBlocked()).thenReturn(true)

        service.startAllDownloads()
        service.pauseAllDownloads()
        service.restartAllDownloads()

        verify(downloadRepository).findByStateAndDeletedFalse(0)
        verify(downloadRepository).findByStateAndDeletedFalse(1)
        verify(downloadRepository).findByStateAndDeletedFalse(2)
        verify(downloadRepository).findAllByDeletedFalseOrderById()
        verify(downloadRepository, never()).findAll()
    }

    // ── F8: 画廊并发运行时生效 ──

    @Test
    fun `applyGalleryConcurrency resizes the worker pool at runtime`() {
        // 构造期取 yml 默认 3（core==max 不变式）。
        assertEquals(3, service.galleryConcurrency)

        service.applyGalleryConcurrency(8)
        assertEquals(8, service.galleryConcurrency)

        // 与当前值相等时是 no-op。
        service.applyGalleryConcurrency(8)
        assertEquals(8, service.galleryConcurrency)

        // 越界值钳制到 DTO 允许的 1..20；扩缩两个方向都不抛 core>max。
        service.applyGalleryConcurrency(999)
        assertEquals(20, service.galleryConcurrency)
        service.applyGalleryConcurrency(0)
        assertEquals(1, service.galleryConcurrency)
    }

    // ── 文件完整性 Wave 2（S3）：下载写入钩子 ────────────────────

    @Test
    fun `writePageWithBaseline writes a valid page and builds the downloader baseline`() {
        val dir = java.io.File(tempDir, "dl-hook-42").apply { mkdirs() }
        val bytes = fixture("valid.jpg")
        val target = java.io.File(dir, "00000001.jpg")

        val accepted = service.writePageWithBaseline(42L, 1, target, bytes)

        assertTrue(accepted)
        assertTrue(target.readBytes().contentEquals(bytes))
        // 基线 0-based 页号（下载循环 1-based → page-1），origin=downloader，未巡检。
        val baseline = hashStore[PageFileHashId(42L, 0)]
        assertNotNull(baseline)
        assertEquals("24ac74130806ae02d7e4ee72881b977601999c6c9f94ee1545ed4830459b737f", baseline!!.hash)
        assertEquals(bytes.size.toLong(), baseline.size)
        assertEquals("jpg", baseline.ext)
        assertEquals("sha256", baseline.algo)
        assertEquals("downloader", baseline.origin)
        assertTrue(baseline.createdAt > 0)
        assertNull(baseline.lastVerifiedAt)
        assertNull(baseline.verdict)
    }

    @Test
    fun `writePageWithBaseline rejects a truncated page without writing or baselining`() {
        val dir = java.io.File(tempDir, "dl-hook-reject").apply { mkdirs() }
        val target = java.io.File(dir, "00000003.jpg")

        val accepted = service.writePageWithBaseline(42L, 3, target, fixture("truncated.jpg"))

        // 拒收 = 该页下载失败：不落盘、不计 done（调用方不增计数）、不建基线；
        // 文件缺席让下一次重跑按断点续传自然重试。
        assertFalse(accepted)
        assertFalse(target.exists())
        assertTrue(hashStore.isEmpty())
    }

    @Test
    fun `writePageWithBaseline refreshes a stale baseline on overwrite`() {
        val dir = java.io.File(tempDir, "dl-hook-refresh").apply { mkdirs() }
        hashStore[PageFileHashId(42L, 0)] = PageFileHashEntity().apply {
            gid = 42L
            page = 0
            ext = "png"
            size = 9
            hash = "old-hash"
            origin = "import"
            createdAt = 1L
            lastVerifiedAt = 99L
            verdict = "ok"
        }
        val bytes = fixture("valid.jpg")
        val target = java.io.File(dir, "00000001.jpg")

        assertTrue(service.writePageWithBaseline(42L, 1, target, bytes))

        // 覆盖写已有基线的文件 = 刷新基线：同 PK 不增行，origin 回 downloader，
        // 内容已变 → 巡检结论（verdict/last_verified_at）复位为未巡检。
        assertEquals(1, hashStore.size)
        val baseline = hashStore.getValue(PageFileHashId(42L, 0))
        assertEquals("24ac74130806ae02d7e4ee72881b977601999c6c9f94ee1545ed4830459b737f", baseline.hash)
        assertEquals(bytes.size.toLong(), baseline.size)
        assertEquals("jpg", baseline.ext)
        assertEquals("downloader", baseline.origin)
        assertNull(baseline.lastVerifiedAt)
        assertNull(baseline.verdict)
        assertTrue(baseline.createdAt > 1L)
    }

    @Test
    fun `download pipeline lands a valid page with its baseline (S3 e2e)`() {
        val bytes = fixture("valid.jpg")
        val server = startPageServer(bytes)
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            val pageFile = java.io.File(row.downloadDir, "00000001.jpg")
            assertTrue(pageFile.isFile)
            assertTrue(pageFile.readBytes().contentEquals(bytes))
            val baseline = hashStore[PageFileHashId(42L, 0)]
            assertNotNull(baseline, "合法页必须建基线")
            assertEquals("downloader", baseline!!.origin)
            assertEquals("24ac74130806ae02d7e4ee72881b977601999c6c9f94ee1545ed4830459b737f", baseline.hash)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline fails a truncated page without persisting it (S3 e2e)`() {
        // 页内 V 门拒收后会换 URL 再取一次（V_GATE_PAGE_ATTEMPTS=2），所以服务端
        // 对每次请求都必须立即返回截断的 200——只 enqueue 一个响应会让第二次请求
        // 落进空队列并卡到超时，把 15s 的 awaitUntil 拖爆。
        val truncated = fixture("truncated.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(truncated))
            }
            start()
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 }

            // 既有失败语义：V 门拒收等同该页失败 → 终态 FAILED，done 不计；
            // 不落盘、不建基线；重跑时该页因文件缺席被自然重试。
            assertEquals(4, row.state)
            assertEquals(0, row.done)
            // 无失败页记录时保持旧文案；这里带上了页级诊断摘要前缀与 V 门拒因。
            assertEquals(
                "Download incomplete: 0 of 1 pages completed; failed pages: 1(V2_TAIL)",
                row.error,
            )
            // 首次拉取 + 页内重取一次，恰好 2 次请求（有界，不无限重试）。
            assertEquals(2, server.requestCount)
            verify(galleryLookup, times(2)).fetchImageUrl(42L, "tok", 1)
            assertFalse(java.io.File(row.downloadDir, "00000001.jpg").exists())
            assertTrue(hashStore.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline retries a 503 then a 429 and lands the page`() {
        // 瞬时失败（5xx / 429）必须走完尝试：两次失败后第三次 200 成功，整页照常落盘。
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(503))
            enqueue(MockResponse().setResponseCode(429))
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(valid)))
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 || row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertEquals(3, server.requestCount)
            val pageFile = java.io.File(row.downloadDir, "00000001.jpg")
            assertTrue(pageFile.isFile)
            assertTrue(pageFile.readBytes().contentEquals(valid))
            assertEquals("downloader", hashStore[PageFileHashId(42L, 0)]!!.origin)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline retries transport failures three times before failing the page`() {
        // 连接级异常（EOF/reset 等 IOException）同样走满 3 次尝试，全部失败才记页失败；
        // 不落盘、不建基线，incomplete error 带页号与原因。
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            start()
            // 响应体读到一半断连 → OkHttp 抛 IOException（unexpected end of stream）。
            repeat(3) {
                enqueue(
                    MockResponse()
                        .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                        .setBody(Buffer().write(valid))
                )
            }
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            // 显式用 IPv4 地址：关闭 OkHttp 连接重试后，localhost 若先解析到 ::1 会连不上仅监听 IPv4 的 MockWebServer。
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn("http://127.0.0.1:${server.port}/1.jpg")
            // 关掉 OkHttp 自身的连接重试，确保 3 次请求 = 我们自己的 3 次尝试。
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient.Builder().retryOnConnectionFailure(false).build())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 }

            assertEquals(4, row.state)
            assertEquals(0, row.done)
            assertEquals(3, server.requestCount)
            assertEquals(
                "Download incomplete: 0 of 1 pages completed; failed pages: 1(image download failed)",
                row.error,
            )
            assertFalse(java.io.File(row.downloadDir, "00000001.jpg").exists())
            assertTrue(hashStore.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline fails fast on a permanent 404 without retrying`() {
        // 其余 4xx 是永久错误：同一 URL 重试无意义，只发 1 次请求即判该页失败。
        val server = MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(404))
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 }

            assertEquals(4, row.state)
            assertEquals(0, row.done)
            assertEquals(1, server.requestCount)
            assertEquals(
                "Download incomplete: 0 of 1 pages completed; failed pages: 1(image download failed)",
                row.error,
            )
            assertFalse(java.io.File(row.downloadDir, "00000001.jpg").exists())
            assertTrue(hashStore.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `image url lookup is retried three times and reports the failed page`() {
        // 线上 9224 类问题：fetchImageUrl 抛异常（curl exited 35 等）此前直接 return，
        // 现在必须走满 3 次尝试；最终仍失败时留下带 gid/page 与最后原因的 WARN，
        // incomplete error 带页级原因，而不是静默丢页。
        val logger = org.slf4j.LoggerFactory.getLogger(DownloadService::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            org.mockito.Mockito.doAnswer { throw java.io.IOException("curl exited 35") }
                .`when`(galleryLookup).fetchImageUrl(42L, "tok", 1)
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 }

            assertEquals(4, row.state)
            assertEquals(0, row.done)
            verify(galleryLookup, times(3)).fetchImageUrl(42L, "tok", 1)
            assertEquals(
                "Download incomplete: 0 of 1 pages completed; failed pages: 1(image URL unavailable)",
                row.error,
            )
            assertFalse(java.io.File(row.downloadDir, "00000001.jpg").exists())
            assertTrue(hashStore.isEmpty())
            val messages = appender.list.map { it.formattedMessage }
            // P2-1 聚合后：attempt 1/3 与 after-3-attempts 共用同一 key（gid+fetchImageUrl），
            // 窗口内仅首次原样全量打印、后续只计数进汇总。变的是日志可见性，重试行为
            // 不变（上方 times(3) 断言仍然生效）。
            val firstWarn = messages.firstOrNull {
                it.startsWith("Failed to fetch image URL for gid=42 page=1 (attempt 1/3)")
            }
            assertNotNull(firstWarn, "窗口内首次失败必须留下带 gid/page 的完整 WARN，实际日志: $messages")
            assertTrue(firstWarn!!.contains("curl exited 35"))
            assertEquals(
                1,
                messages.count { it.startsWith("Failed to fetch image URL for gid=42 page=1") },
                "窗口内重复的 fetchImageUrl 失败应被聚合抑制（含 after-3-attempts 最终条），实际日志: $messages",
            )
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `resume fast-path skips existing pages under any extension (webp) without network`() {
        // 旧快路径只认 `%08d.jpg`：App/站点下载的 .webp 页被误判缺失 → 「开始/
        // 全部下载」整册慢速全网重下并写 .jpg 重复体（2026-10-11 线上 1984 页
        // 库、1932 个 .webp，done 长期为 0）。断点续传必须任意扩展名判在。
        val dir = java.io.File(java.io.File(tempDir, "downloads"), "42")
        dir.mkdirs()
        java.io.File(dir, "00000001.webp").writeBytes(ByteArray(32) { 7 }) // 非空即已有
        val server = startPageServer(fixture("valid.jpg"))
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L; gid = 42L; token = "tok"; title = "T"; state = 0
                downloadDir = dir.absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(2)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 2)).thenReturn(server.url("/2.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(2, row.done)
            // 已有 .webp 页零网络：fetchImageUrl 只对缺页 2 发生。
            verify(galleryLookup, never()).fetchImageUrl(42L, "tok", 1)
            verify(galleryLookup).fetchImageUrl(42L, "tok", 2)
            // 只补缺页：不产生 00000001.jpg 重复体，原 .webp 原样保留。
            assertFalse(java.io.File(dir, "00000001.jpg").exists())
            assertTrue(java.io.File(dir, "00000001.webp").isFile)
            assertTrue(java.io.File(dir, "00000002.jpg").isFile)
        } finally {
            server.shutdown()
        }
    }

    // ── 启动恢复：部署/重启后 DB 里残留的僵尸排队行（2026-12-10 线上实测） ──

    @Test
    fun `startDownload enqueues with subscription meta metadata before download runs`() {
        val gid = 7001L
        val row = DownloadInfoEntity().apply {
            id = 71L
            this.gid = gid
            token = "tok"
            title = "Existing"
            state = 0
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), gid.toString()).absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(71L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val meta = SubscriptionMetaEntity().apply {
            this.gid = gid
            token = "tok"
            title = "Meta Title"
            titleJpn = "JPN"
            thumb = "th"
            uploader = "up"
            posted = "2026-12-19"
            rating = 4.5f
            pages = 123
            simpleTags = "x:y"
            category = 7
            simpleLanguage = "zh"
        }
        `when`(subscriptionMetaRepository.findByGid(gid)).thenReturn(meta)

        assertTrue(service.startDownload(71L))

        // 入队写库（state=1）同一事务里即从订阅缓存补齐元数据，排队/失败行不再 category=0。
        assertEquals(7, row.category)
        assertEquals("up", row.uploader)
        assertEquals("2026-12-19", row.posted)
        assertEquals(123, row.pages)
        assertEquals(4.5f, row.rating)
        assertEquals("x:y", row.simpleTags)
        assertEquals("JPN", row.titleJpn)
        assertEquals("th", row.thumb)
        assertEquals("zh", row.simpleLanguage)
        // 已有真实标题不被订阅缓存覆盖（只补空位/0）。
        assertEquals("Existing", row.title)

        // 等待后台 worker 走到终态（无页数 → state=4），避免线程/文件残留与 @TempDir 清理竞争。
        awaitUntil { row.state == 4 }
    }

    @Test
    fun `startup recovery re-enqueues rows stuck in queued state`() {
        // 线上现象：部署后 8 条行停在 state=1，内存 worker 队列随进程消失，
        // 行永远不会自己恢复。启动恢复必须把它们重新入队。
        val zombie = DownloadInfoEntity().apply {
            id = 42L; gid = 7001L; state = 1
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(listOf(zombie))
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(42L)

        assertEquals(1, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(42L)
    }

    @Test
    fun `startup recovery resets crashed downloading rows to queued before resuming`() {
        // 崩溃时正在下载的行停在 state=2：先归一到排队态（避免 UI 永远显示
        // 「下载中」），再按断点续传语义续跑。
        val crashed = DownloadInfoEntity().apply {
            id = 43L; gid = 7002L; state = 2
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(listOf(crashed))
        `when`(downloadRepository.findById(43L)).thenReturn(Optional.of(crashed))
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(43L)

        assertEquals(1, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(43L)
        verify(downloadRepository).save(
            argThatK<DownloadInfoEntity> { it.id == 43L && it.state == 1 }
        )
    }

    @Test
    fun `startup recovery is a no-op while EH is down`() {
        // `startDownload` 在 EH DOWN 时会把行直接置 FAILED；启动恢复批量这么做
        // 等于把用户排队的行一把判死，所以必须整体跳过、保持原状。
        `when`(availability.isBlocked()).thenReturn(true)
        val spied = org.mockito.Mockito.spy(service)

        assertEquals(0, spied.recoverOrphanedDownloads())
        verify(spied, never()).startDownload(org.mockito.ArgumentMatchers.anyLong())
        verify(downloadRepository, never()).findByStateAndDeletedFalse(1)
    }

    @Test
    fun `startup recovery stops on expired session and keeps the rest queued`() {
        // 登录过期不是「任务失败」：中止恢复、保留剩余排队行，恢复登录后一条
        // 「全部下载」即可接上。
        val first = DownloadInfoEntity().apply { id = 44L; gid = 7003L; state = 1 }
        val second = DownloadInfoEntity().apply { id = 45L; gid = 7004L; state = 1 }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(listOf(first, second))
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doThrow(SiteSessionExpiredException())
            .`when`(spied).startDownload(44L)

        assertEquals(0, spied.recoverOrphanedDownloads())
        verify(spied, never()).startDownload(45L)
    }

    @Test
    fun `startup recovery never resumes user-paused rows`() {
        // state=0 是用户主动暂停：恢复只读 1/2，以及带 banned 标记的 0/4 残留行；
        // 普通暂停行（无 banned 标记）不得被拉起来。
        val paused = DownloadInfoEntity().apply { id = 47L; gid = 7006L; state = 0 }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(paused))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())
        val spied = org.mockito.Mockito.spy(service)

        assertEquals(0, spied.recoverOrphanedDownloads())
        verify(spied, never()).startDownload(org.mockito.ArgumentMatchers.anyLong())
    }

    @Test
    fun `startup recovery resumes rows paused by an EH ban`() {
        // 下载期封禁写入的残留行：state=0/4 + error 含 banned。封禁解除后重启必须
        // 重新接上，否则那批下载永远停在原地。
        val bannedPaused = DownloadInfoEntity().apply {
            id = 48L; gid = 7007L; state = 0
            error = DownloadService.ERROR_BANNED
        }
        val bannedFailed = DownloadInfoEntity().apply {
            id = 49L; gid = 7008L; state = 4
            error = DownloadService.ERROR_BANNED
        }
        val userPaused = DownloadInfoEntity().apply { id = 50L; gid = 7009L; state = 0 }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(bannedPaused, userPaused))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(bannedFailed))
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        assertEquals(2, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(48L)
        verify(spied).startDownload(49L)
        verify(spied, never()).startDownload(50L)
    }

    @Test
    fun `startup recovery resumes incomplete failed rows but not cancelled ones`() {
        // 「下载不完整」的 state=4 行（error 带固定前缀）：重启后自动重试定时器没了，
        // 必须由启动恢复重新入队（重试计数是内存态，重启即重新计数）；用户主动取消
        // 的 state=4 行（ERROR_CANCELLED）不得被复活。
        val incomplete = DownloadInfoEntity().apply {
            id = 51L; gid = 7014L; state = 4; done = 3; total = 10
            error = "Download incomplete: 3 of 10 pages completed"
        }
        val cancelled = DownloadInfoEntity().apply {
            id = 52L; gid = 7015L; state = 4
            error = DownloadService.ERROR_CANCELLED
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(incomplete, cancelled))
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        assertEquals(1, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(51L)
        verify(spied, never()).startDownload(52L)
    }

    @Test
    fun `startup recovery resumes page-count-failed rows but not cancelled ones`() {
        // 12-20 封禁窗口的 6055/8794/8996 类：页数抓取失败写
        // "Failed to fetch page count for gallery N"（total=0/done=0，从未进入
        // 下载阶段），进程内没有任何重试定时器——旧过滤只认 banned/Download
        // incomplete 前缀，这类行永远停在 state=4。重启必须重新入队，由
        // runDownload 重抓页数；用户取消的 state=4 行（ERROR_CANCELLED）不得复活。
        val pageCountFailed = DownloadInfoEntity().apply {
            id = 55L; gid = 3120261L; state = 4; done = 0; total = 0
            error = "Failed to fetch page count for gallery 3120261"
        }
        val cancelled = DownloadInfoEntity().apply {
            id = 56L; gid = 3120262L; state = 4
            error = DownloadService.ERROR_CANCELLED
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(pageCountFailed, cancelled))
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        assertEquals(1, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(55L)
        verify(spied, never()).startDownload(56L)
    }

    @Test
    fun `ban expiry resumes page-count-failed rows alongside banned rows`() {
        // 封禁解除的时刻是封禁窗口内页数抓取失败孤儿行的天然重试点：
        // resumeDownloadsAfterBan 必须把它们与带封禁标记的行一起重新入队；
        // 用户取消的行不碰。
        val bannedFailed = DownloadInfoEntity().apply {
            id = 57L; gid = 3120263L; state = 4; error = DownloadService.ERROR_BANNED
        }
        val pageCountFailed = DownloadInfoEntity().apply {
            id = 58L; gid = 3852759L; state = 4; done = 0; total = 0
            error = "Failed to fetch page count for gallery 3852759"
        }
        val cancelled = DownloadInfoEntity().apply {
            id = 59L; gid = 4395447L; state = 4; error = DownloadService.ERROR_CANCELLED
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(bannedFailed, pageCountFailed, cancelled))
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        spied.resumeDownloadsAfterBan()

        verify(spied).startDownload(57L)
        verify(spied).startDownload(58L)
        verify(spied, never()).startDownload(59L)
    }

    @Test
    fun `queue priority grades page-count-failed rows with progress as resume`() {
        // 页数失败路径只清 total 不清 done：已有部分页落盘的孤儿行（done>0）
        // 仍按 done>0 定级 RESUME——与「error 标记或 done>0」的定级口径一致；
        // error 被清但 done>0 的行同理。零完成度的页数失败行按 NEW 定级，
        // 与全新行同档，不享受续跑优先。
        val partialPageCountFailed = DownloadInfoEntity().apply {
            id = 64L; gid = 7018L; state = 4; done = 5; total = 0
            error = "Failed to fetch page count for gallery 7018"
        }
        val clearedErrorPartial = DownloadInfoEntity().apply {
            id = 65L; gid = 7019L; state = 1; done = 5; total = 10
        }
        val freshPageCountFailed = DownloadInfoEntity().apply {
            id = 66L; gid = 7020L; state = 4; done = 0; total = 0
            error = "Failed to fetch page count for gallery 7020"
        }
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(partialPageCountFailed))
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(clearedErrorPartial))
        assertEquals(DownloadService.PRIORITY_NEW, service.queuePriority(freshPageCountFailed))
    }

    @Test
    fun `page-count failure during ban window recovers after restart and re-fetches page count`() {
        // P2-d 验收全链路：封禁窗口内页数抓取 3 次尝试全失败 → 行落 state=4
        // （孤儿签名 "Failed to fetch page count for gallery N"，total=0/done=0）；
        // 模拟重启：启动恢复按新口径重新入队 → runDownload 重抓页数（这次成功）
        // → 进入下载阶段并跑完（state=3、error 清空、页文件落盘）。存量
        // 6055/8794/8996 三行走的就是这条路。
        val row = DownloadInfoEntity().apply {
            id = 60L
            gid = 4395447L
            token = "tok"
            title = "T"
            state = 0
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "4395447").absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(60L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        var pageCountCalls = 0
        `when`(galleryLookup.fetchPageCount(4395447L, "tok")).thenAnswer {
            pageCountCalls++
            // 封禁窗口内 3 次尝试全失败；「重启」恢复后的第 4 次调用成功。
            if (pageCountCalls <= 3) {
                throw com.hippo.anotherviewer.client.exception.SiteException("connection reset (ban window)")
            }
            1
        }
        `when`(galleryLookup.fetchImageUrl(4395447L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

        try {
            // 阶段一：封禁窗口内下载 → 页数抓取失败 → 孤儿行落 state=4。
            assertTrue(service.startDownload(60L))
            awaitUntil { row.state == 4 }
            assertEquals("Failed to fetch page count for gallery 4395447", row.error)
            assertEquals(0, row.total)
            // 等 worker 收尾（tasks 摘除 + 索引失效）：恢复的防重复入队守卫
            // 依赖任务已从 tasks 摘除。
            Thread.sleep(300)

            // 阶段二：模拟重启——启动恢复按新口径把孤儿行重新入队。
            `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
            `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
            `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
            `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(row))

            assertEquals(1, service.recoverOrphanedDownloads())
            awaitUntil { row.state == 3 }

            // 阶段三：重抓页数成功 → 下载阶段跑完 → 终态干净。
            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertNull(row.error)
            assertTrue(java.io.File(row.downloadDir, "00000001.jpg").isFile)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `startup recovery resumes service-shutdown paused rows but not user paused rows`() {
        // 优雅关停（destroy）中断在跑任务会写 ERROR_SHUTDOWN_PAUSED 暂停标记；
        // 它与封禁一样是系统触发、不是用户操作，重启必须自动续跑；普通 state=0 用户暂停不动。
        val shutdownPaused = DownloadInfoEntity().apply {
            id = 53L; gid = 7016L; state = 0; done = 7; total = 18
            error = DownloadService.ERROR_SHUTDOWN_PAUSED
        }
        val userPaused = DownloadInfoEntity().apply { id = 54L; gid = 7017L; state = 0 }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(shutdownPaused, userPaused))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doReturn(true).`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        assertEquals(1, spied.recoverOrphanedDownloads())
        verify(spied).startDownload(53L)
        verify(spied, never()).startDownload(54L)
    }

    @Test
    fun `queue priority treats shutdown-paused rows as resume even with no progress`() {
        val shutdownPaused = DownloadInfoEntity().apply {
            id = 1L; gid = 1L; state = 0; done = 0
            error = DownloadService.ERROR_SHUTDOWN_PAUSED
        }
        val untouchedPaused = DownloadInfoEntity().apply { id = 2L; gid = 2L; state = 0; done = 0 }
        // 关停中断的画廊即使一页都没来得及落盘，也按续跑优先级入队；普通空暂停行不享受。
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(shutdownPaused))
        assertEquals(DownloadService.PRIORITY_NEW, service.queuePriority(untouchedPaused))
    }

    @Test
    fun `startup recovery submits resume and banned rows before fresh queued rows`() {
        // workerPool 的前 corePoolSize 个任务会直接交给新建核心线程、不经优先队列，
        // 所以恢复顺序本身必须让续跑/封禁行先提交——否则重启后先跑的仍是新行。
        val fresh = DownloadInfoEntity().apply { id = 61L; gid = 7011L; state = 1 }
        val partial = DownloadInfoEntity().apply { id = 62L; gid = 7012L; state = 1; done = 5; total = 10 }
        val banned = DownloadInfoEntity().apply {
            id = 63L; gid = 7013L; state = 0
            error = DownloadService.ERROR_BANNED
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(listOf(fresh, partial))
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(banned))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())
        val submitted = mutableListOf<Long>()
        val spied = org.mockito.Mockito.spy(service)
        org.mockito.Mockito.doAnswer { invocation ->
            submitted.add(invocation.getArgument<Long>(0))
            true
        }.`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())

        assertEquals(3, spied.recoverOrphanedDownloads())
        // P0-2 新排序键：同优先级层内按剩余页数(total-done)升序 → gid 升序。
        // RESUME 层内 banned(total=0→剩余 0) 先于 partial(剩余 10-5=5)；NEW 层 fresh 殿后。
        assertEquals(listOf(63L, 62L, 61L), submitted)
    }

    @Test
    fun `queue priority puts resume, incomplete and banned rows ahead of new rows`() {
        val fresh = DownloadInfoEntity().apply { id = 1L; gid = 1L; state = 1; done = 0 }
        val partial = DownloadInfoEntity().apply { id = 2L; gid = 2L; state = 1; done = 5; total = 10 }
        val incomplete = DownloadInfoEntity().apply {
            id = 3L; gid = 3L; state = 4
            error = "Download incomplete: 3 of 10 pages completed"
        }
        val banned = DownloadInfoEntity().apply {
            id = 4L; gid = 4L; state = 0
            error = DownloadService.ERROR_BANNED
        }
        assertEquals(DownloadService.PRIORITY_NEW, service.queuePriority(fresh))
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(partial))
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(incomplete))
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(banned))
        assertTrue(service.workerQueueIsPriorityQueue)
    }

    @Test
    fun `queued downloads dequeue resume rows before newer rows`() {
        // 占满全部画廊 worker（默认 maxConcurrentGalleries=3），再入队 3 个等待任务：
        // 优先级队列必须让续跑/缺口/封禁行排在新行之前，同优先级按入队序号 FIFO。
        val blockerLatch = java.util.concurrent.CountDownLatch(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val rows = (1L..6L).map { id ->
            DownloadInfoEntity().apply {
                this.id = id
                gid = 8000L + id
                token = "tok$id"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), (8000L + id).toString()).absolutePath
            }
        }
        for (r in rows) {
            `when`(downloadRepository.findById(r.id)).thenReturn(Optional.of(r))
        }
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val blockedWorkers = java.util.concurrent.atomic.AtomicInteger(0)
        `when`(galleryLookup.fetchPageCount(anyLong(), any())).thenAnswer {
            blockedWorkers.incrementAndGet()
            blockerLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            1
        }
        `when`(galleryLookup.fetchImageUrl(anyLong(), any(), anyInt())).thenReturn("http://127.0.0.1:1/x.jpg")
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

        try {
            (0..2).forEach { assertTrue(service.startDownload(rows[it].id)) }
            // 等待 3 个 worker 都进入阻塞的 fetchPageCount。
            awaitUntil { blockedWorkers.get() >= 3 }

            // 先入队一个新行，再入队两个续跑行（done>0 与 banned 标记）。
            val newRow = rows[5]
            val partialRow = rows[3].apply { done = 4; total = 10 }
            val bannedRow = rows[4].apply { error = DownloadService.ERROR_BANNED }
            assertTrue(service.startDownload(newRow.id))
            assertTrue(service.startDownload(partialRow.id))
            assertTrue(service.startDownload(bannedRow.id))

            assertEquals(listOf(partialRow.id, bannedRow.id, newRow.id), service.queuedDownloadIdsInOrder())
        } finally {
            blockerLatch.countDown()
            // 等所有 worker 收尾（页请求失败 → state=4）再退出，避免后台线程落到
            // @TempDir 清理之后。
            awaitUntil {
                rows.all { it.state == 4 }
            }
        }
    }

    @Test
    fun `download period ban marks the row paused with the banned error and short-circuits`() {
        // 页面请求抛出封禁页异常：availability.onDownloadBan 记录封禁并返回 true，
        // 任务标记 banDetected，收尾按 state=0 + ERROR_BANNED 退回待跑（而不是 state=4 永久失败）。
        val row = DownloadInfoEntity().apply {
            id = 1L
            gid = 42L
            token = "tok"
            title = "T"
            state = 0
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        org.mockito.Mockito.doAnswer {
            throw com.hippo.anotherviewer.client.exception.SiteException(
                "Your IP address has been temporarily banned for excessive request rate"
            )
        }.`when`(galleryLookup).fetchPageCount(42L, "tok")
        `when`(availability.onDownloadBan(argThatK<String> { it != null && it.contains("banned") }))
            .thenReturn(true)

        assertTrue(service.startDownload(1L))
        awaitUntil { row.error == DownloadService.ERROR_BANNED }

        assertEquals(0, row.state)
        assertEquals(DownloadService.ERROR_BANNED, row.error)
        verify(availability).onDownloadBan(argThatK<String> { it != null && it.contains("banned") })
    }

    @Test
    fun `download period ban while fetching an image URL stops the remaining pages`() {
        // 页 URL 获取阶段的封禁：第 1 页抛封禁异常 → banDetected 置位 → 其余页不再
        // 请求上游，收尾 state=0 + ERROR_BANNED。
        val row = DownloadInfoEntity().apply {
            id = 1L
            gid = 43L
            token = "tok"
            title = "T"
            state = 0
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "43").absolutePath
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        `when`(galleryLookup.fetchPageCount(43L, "tok")).thenReturn(3)
        org.mockito.Mockito.doAnswer {
            throw com.hippo.anotherviewer.client.exception.SiteException(
                "Your IP address has been temporarily banned. The ban expires in 5 minutes"
            )
        }.`when`(galleryLookup).fetchImageUrl(eq(43L), eq("tok"), anyInt())
        `when`(availability.onDownloadBan(argThatK<String> { it != null && it.contains("banned") }))
            .thenReturn(true)

        assertTrue(service.startDownload(1L))
        awaitUntil { row.error == DownloadService.ERROR_BANNED }

        assertEquals(0, row.state)
        verify(galleryLookup, org.mockito.Mockito.atMost(3))
            .fetchImageUrl(eq(43L), eq("tok"), anyInt())
    }

    @Test
    fun `state write retries a transient SQLite snapshot lock`() {
        // 2026-12-10 线上实测：WAL 下并发写让 updateEntity 的 state 写瞬时失败
        // （CannotAcquireLockException/SQLITE_BUSY_SNAPSHOT），行 UI 一直停在旧状态。
        // 这类冲突是瞬时的，重试必须落地——只打 WARN 等于把状态丢了。
        val row = DownloadInfoEntity().apply {
            id = 46L
            gid = 7005L
            state = 2
            done = 5
            total = 10
        }
        `when`(downloadRepository.findById(46L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java)))
            .thenThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .thenAnswer { it.getArgument(0) }

        assertTrue(service.pauseDownload(46L))
        assertEquals(0, row.state)
        verify(downloadRepository, times(2)).save(any(DownloadInfoEntity::class.java))
    }

    @Test
    fun `page executor wait budget scales with page count`() {
        // 2026-12-13 线上：固定 10 分钟只够约 50 页，几百页的画廊每次收尾都被
        // shutdownNow 打断，然后 60s 重试。预算按页数放大，下限仍是 10 分钟；
        // 页请求本身有 OkHttp 超时兜底，因此不设额外上限。
        assertEquals(10L, DownloadService.pageExecutorWaitMinutes(0))
        assertEquals(10L, DownloadService.pageExecutorWaitMinutes(9))
        assertEquals(50L, DownloadService.pageExecutorWaitMinutes(50))
        assertEquals(207L, DownloadService.pageExecutorWaitMinutes(207))
    }

    @Test
    fun `incomplete error keeps the legacy format when no page failures were recorded`() {
        // 无失败页记录时 error 文案必须与旧版逐字一致（既有断言/UI 依赖）。
        assertEquals(
            "Download incomplete: 3 of 10 pages completed",
            DownloadService.incompleteErrorMessage(3, 10, emptyMap()),
        )
    }

    @Test
    fun `incomplete error appends failed pages sorted by page and whitespace-normalized`() {
        val error = DownloadService.incompleteErrorMessage(
            8,
            10,
            linkedMapOf(5 to "write failed", 1 to "V2_TAIL", 3 to "error:  curl   exited\n35"),
        )
        assertEquals(
            "Download incomplete: 8 of 10 pages completed; failed pages: " +
                "1(V2_TAIL), 3(error: curl exited 35), 5(write failed)",
            error,
        )
    }

    @Test
    fun `incomplete error truncates long failed-page summaries to 200 chars`() {
        val failed = (1..80).associateWith { "V2_TAIL" }
        val error = DownloadService.incompleteErrorMessage(1, 100, failed)
        assertEquals(200, error.length)
        assertTrue(error.startsWith("Download incomplete: 1 of 100 pages completed; failed pages: 1(V2_TAIL)"))
        assertTrue(error.endsWith("..."))
    }

    @Test
    fun `auto retry attempt counter resets only when a failed attempt completed more pages`() {
        val id = 1234L
        // 首次失败计第 1 次；同页数再失败累计到 2。
        assertEquals(1, service.nextAutoRetryAttempt(id, 5))
        assertEquals(2, service.nextAutoRetryAttempt(id, 5))
        // 有进展（6 > 5）→ 清零重计，从第 1 次重新排。
        assertEquals(1, service.nextAutoRetryAttempt(id, 6))
        assertEquals(2, service.nextAutoRetryAttempt(id, 6))
        // 无进展/回退继续累计（不得重置）。
        assertEquals(3, service.nextAutoRetryAttempt(id, 4))
        assertEquals(4, service.nextAutoRetryAttempt(id, 4))
        // 清零后从头开始，且上次完成页数一并丢弃。
        service.clearRetryState(id)
        assertEquals(1, service.nextAutoRetryAttempt(id, 5))
    }

    @Test
    fun `clear retry state drops both the attempt counter and last completed pages`() {
        val id = 1235L
        assertEquals(1, service.nextAutoRetryAttempt(id, 5))
        assertEquals(2, service.nextAutoRetryAttempt(id, 5))
        service.clearRetryState(id)
        // 无历史：即使页数更多也只算第 1 次，而不是误判成「有进展」后累计。
        assertEquals(1, service.nextAutoRetryAttempt(id, 8))
        assertEquals(2, service.nextAutoRetryAttempt(id, 8))
    }

    @Test
    fun `download pipeline retries a 509 rate limit then lands the page`() {
        // 509 是 Gallery Site 限流（不属于普通 4xx/5xx 分类）：仍走瞬时重试，不当作永久失败。
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(509))
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(valid)))
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 || row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertEquals(2, server.requestCount)
            assertTrue(java.io.File(row.downloadDir, "00000001.jpg").isFile)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `v gate rejection refetches a new URL once and lands the page`() {
        // V 门拒收（截断页）后同页换 URL 重取一次：第二次拿到完整页即正常落盘建基线，
        // 失败记录被移除，整行完成。
        val truncated = fixture("truncated.jpg")
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(truncated)))
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(valid)))
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1))
                .thenReturn(server.url("/node-a/1.jpg").toString())
                .thenReturn(server.url("/node-b/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 3 || row.state == 4 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertNull(row.error)
            assertEquals(2, server.requestCount)
            verify(galleryLookup, times(2)).fetchImageUrl(42L, "tok", 1)
            assertTrue(java.io.File(row.downloadDir, "00000001.jpg").readBytes().contentEquals(valid))
            assertNotNull(hashStore[PageFileHashId(42L, 0)])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `download pipeline retries an empty 200 body before landing the page`() {
        // OkHttp 的空响应体 bytes() 返回 ByteArray(0) 而不是 null：必须按空 body 走
        // 瞬时重试，否则会被 V 门以 V1_MAGIC 拒收并浪费页内换源机会。
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            start()
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(0))))
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(0))))
            enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(valid)))
        }
        try {
            val row = DownloadInfoEntity().apply {
                id = 1L
                gid = 42L
                token = "tok"
                title = "T"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "42").absolutePath
            }
            `when`(availability.isBlocked()).thenReturn(false)
            `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
            `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
            `when`(galleryLookup.fetchPageCount(42L, "tok")).thenReturn(1)
            `when`(galleryLookup.fetchImageUrl(42L, "tok", 1)).thenReturn(server.url("/1.jpg").toString())
            `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

            assertTrue(service.startDownload(1L))
            awaitUntil { row.state == 4 || row.state == 3 }

            assertEquals(3, row.state)
            assertEquals(1, row.done)
            assertEquals(3, server.requestCount)
            assertTrue(java.io.File(row.downloadDir, "00000001.jpg").isFile)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `startDownload resolves a masked-title row to the bare gid dir`() {
        // 存量打码标题行（#gid）在 downloadDir 失效时按无标题解析（与 addDownload 同口径），
        // 不能生成 `gid-#gid` 目录。
        val row = DownloadInfoEntity().apply {
            id = 1L; gid = 42L; token = "tok"; title = "#42"; state = 0
            downloadDir = ""
        }
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        org.mockito.Mockito.doAnswer {
            throw com.hippo.anotherviewer.client.exception.SiteException("boom")
        }.`when`(galleryLookup).fetchPageCount(42L, "tok")

        assertTrue(service.startDownload(1L))
        awaitUntil { row.state == 4 }

        assertEquals(java.io.File(config.download.path, "42").path, row.downloadDir)
        assertFalse(row.downloadDir!!.contains("#"))
    }

    @Test
    fun `pausing a queued download keeps it paused instead of failing on page count`() {
        // 排队期间暂停：task 留在优先队列里，取到时 stopRequested 已置位。旧路径下
        // fetchPageCount 返回 null 会落进「Failed to fetch page count」FAILED；现在
        // 必须保持 state=0（暂停）、不发上游页数请求。
        val blockerLatch = java.util.concurrent.CountDownLatch(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val blockers = (1L..3L).map { id ->
            DownloadInfoEntity().apply {
                this.id = id
                gid = 8100L + id
                token = "tok$id"
                state = 0
                downloadDir = java.io.File(java.io.File(tempDir, "downloads"), (8100L + id).toString()).absolutePath
            }
        }
        val paused = DownloadInfoEntity().apply {
            id = 4L
            gid = 8150L
            token = "tokP"
            title = "T"
            state = 0
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "8150").absolutePath
        }
        for (r in blockers) {
            `when`(downloadRepository.findById(r.id)).thenReturn(Optional.of(r))
        }
        `when`(downloadRepository.findById(paused.id)).thenReturn(Optional.of(paused))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val blockedWorkers = java.util.concurrent.atomic.AtomicInteger(0)
        `when`(galleryLookup.fetchPageCount(anyLong(), any())).thenAnswer {
            blockedWorkers.incrementAndGet()
            blockerLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            1
        }
        `when`(galleryLookup.fetchImageUrl(anyLong(), any(), anyInt())).thenReturn("http://127.0.0.1:1/x.jpg")
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())

        try {
            blockers.forEach { assertTrue(service.startDownload(it.id)) }
            awaitUntil { blockedWorkers.get() >= 3 }

            assertTrue(service.startDownload(paused.id))
            assertTrue(service.pauseDownload(paused.id))
            assertEquals(0, paused.state)

            blockerLatch.countDown()
            awaitUntil { blockers.all { it.state == 4 } }
            awaitUntil { service.queuedDownloadIdsInOrder().isEmpty() }
            Thread.sleep(300)

            assertEquals(0, paused.state)
            assertNull(paused.error)
            verify(galleryLookup, never()).fetchPageCount(8150L, "tokP")
        } finally {
            blockerLatch.countDown()
            awaitUntil { blockers.all { it.state == 4 } }
        }
    }

    // ── 长画廊分片让出（公平调度） ─────────────────────────────

    @Test
    fun `long gallery yields its slot between slices so a waiting gallery runs`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val budget = DownloadService.SLICE_PAGE_BUDGET
        val total = budget * 2 + 5
        val longDir = java.io.File(java.io.File(tempDir, "downloads"), "901")
        val shortDir = java.io.File(java.io.File(tempDir, "downloads"), "902")
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; this.total = total
            downloadDir = longDir.absolutePath
        }
        val shortRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokS"; title = "T"; state = 0; this.total = 1
            downloadDir = shortDir.absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(shortRow))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val waitersReady = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            val page = inv.getArgument<Int>(2)
            waitersReady.await(5, TimeUnit.SECONDS)
            events.add("long:$page")
            server.url("/long/$page.jpg").toString()
        }
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokS"), anyInt())).thenAnswer { inv ->
            events.add("short")
            server.url("/short/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            waitersReady.countDown()
            awaitUntil(30_000) { longRow.state == 3 && shortRow.state == 3 }

            assertEquals(3, longRow.state)
            assertEquals(total, longRow.done)
            assertNull(longRow.error)
            assertEquals(3, shortRow.state)
            assertEquals(1, shortRow.done)
            (1..total).forEach { page ->
                assertTrue(java.io.File(longDir, "%08d.jpg".format(page)).isFile, "missing page $page")
                verify(galleryLookup, times(1)).fetchImageUrl(901L, "tokL", page)
            }
            // 让出：等待中的第二画廊在长画廊第一片（前 budget 页）之后、下一片之前运行。
            val shortIndex = events.indexOf("short")
            assertTrue(shortIndex >= 0, "waiting gallery never ran: $events")
            val nextSliceIndex = events.indexOf("long:${budget + 1}")
            assertTrue(nextSliceIndex > shortIndex, "long gallery resumed before the waiting gallery: $events")
            assertEquals(total + 1, server.requestCount)
        } finally {
            waitersReady.countDown()
            awaitUntil(30_000) {
                (longRow.state == 3 || longRow.state == 4) && (shortRow.state == 3 || shortRow.state == 4)
            }
            server.shutdown()
        }
    }

    @Test
    fun `yielded gallery requeues behind resume and newer waiting rows`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val budget = DownloadService.SLICE_PAGE_BUDGET
        val longTotal = budget * 2 + 5
        val longDir = java.io.File(java.io.File(tempDir, "downloads"), "901")
        val resumeDir = java.io.File(java.io.File(tempDir, "downloads"), "902").apply { mkdirs() }
        (1..5).forEach { p -> java.io.File(resumeDir, "%08d.webp".format(p)).writeBytes(ByteArray(16) { 3 }) }
        val newDir = java.io.File(java.io.File(tempDir, "downloads"), "903")
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; total = longTotal
            downloadDir = longDir.absolutePath
        }
        val resumeRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokR"; title = "T"; state = 0; total = 10; done = 5
            downloadDir = resumeDir.absolutePath
        }
        val newRow = DownloadInfoEntity().apply {
            id = 3L; gid = 903L; token = "tokN"; title = "T"; state = 0; total = 1
            downloadDir = newDir.absolutePath
        }
        assertEquals(DownloadService.PRIORITY_NEW, service.queuePriority(longRow))
        assertEquals(DownloadService.PRIORITY_RESUME, service.queuePriority(resumeRow))
        assertEquals(DownloadService.PRIORITY_NEW, service.queuePriority(newRow))
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(resumeRow))
        `when`(downloadRepository.findById(3L)).thenReturn(Optional.of(newRow))
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { it.getArgument(0) }
        val waitersReady = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            waitersReady.await(5, TimeUnit.SECONDS)
            server.url("/long/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        val resumeHolding = CountDownLatch(1)
        val releaseResume = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokR"), anyInt())).thenAnswer { inv ->
            resumeHolding.countDown()
            releaseResume.await(15, TimeUnit.SECONDS)
            server.url("/resume/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(galleryLookup.fetchImageUrl(eq(903L), eq("tokN"), anyInt())).thenAnswer { inv ->
            server.url("/new/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            assertTrue(service.startDownload(3L))
            waitersReady.countDown()
            assertTrue(resumeHolding.await(15, TimeUnit.SECONDS))

            // 让出的长画廊（id=1）已重新入队并排在新行（id=3）之后；续跑行（id=2）按优先级 0 先被取走。
            awaitUntil(5_000) { service.queuedDownloadIdsInOrder() == listOf(3L, 1L) }
            assertEquals(listOf(3L, 1L), service.queuedDownloadIdsInOrder())
            assertEquals(1, longRow.state)
            assertEquals(budget, longRow.done)
            assertNull(longRow.error)

            releaseResume.countDown()
            awaitUntil(30_000) { longRow.state == 3 && resumeRow.state == 3 && newRow.state == 3 }
            assertEquals(3, longRow.state)
            assertEquals(longTotal, longRow.done)
            assertEquals(3, resumeRow.state)
            assertEquals(10, resumeRow.done)
            assertEquals(3, newRow.state)
            assertEquals(1, newRow.done)
            assertEquals(longTotal + 5 + 1, server.requestCount)
            // 让出进度帧符合契约：state=1（排队/等待）、done 保持已完成页数、不闪失败。
            verify(eventPublisher, times(1)).publishEvent(argThatK<Any> { event ->
                event is DownloadProgress && event.gid == 901L && event.state == 1 &&
                    event.downloaded == budget && event.total == longTotal && event.speed == 0L
            })
            verify(eventPublisher, never()).publishEvent(argThatK<Any> { event ->
                event is DownloadProgress && event.gid == 901L && event.state == 4
            })
        } finally {
            waitersReady.countDown()
            releaseResume.countDown()
            awaitUntil(30_000) {
                (longRow.state == 3 || longRow.state == 4) &&
                    (resumeRow.state == 3 || resumeRow.state == 4) &&
                    (newRow.state == 3 || newRow.state == 4)
            }
            server.shutdown()
        }
    }

    @Test
    fun `pausing a long gallery mid slice keeps it paused without requeue or retry`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val total = DownloadService.SLICE_PAGE_BUDGET * 2 + 5
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; this.total = total
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "901").absolutePath
        }
        val otherRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokS"; title = "T"; state = 0; this.total = 1
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "902").absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(otherRow))
        val saves = CopyOnWriteArrayList<SaveSnap>()
        recordSaves(saves)
        val pageEntered = CountDownLatch(3)
        val pageRelease = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            pageEntered.countDown()
            pageRelease.await(15, TimeUnit.SECONDS)
            server.url("/long/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokS"), anyInt())).thenAnswer { inv ->
            server.url("/short/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            assertTrue(pageEntered.await(15, TimeUnit.SECONDS))
            assertTrue(service.pauseDownload(1L))
            assertEquals(0, longRow.state)
            pageRelease.countDown()
            awaitUntil(30_000) { otherRow.state == 3 }
            awaitUntil(5_000) { service.queuedDownloadIdsInOrder().isEmpty() }
            Thread.sleep(200)

            assertEquals(0, longRow.state)
            assertNull(longRow.error)
            assertEquals(0, longRow.done)
            assertEquals(3, otherRow.state)
            val rowSaves = saves.filter { it.id == 1L }
            assertTrue(rowSaves.none { it.state == 4 }, "pause must never write FAILED: ${rowSaves.map { it.state }}")
            assertTrue(rowSaves.map { it.done }.zipWithNext().all { (a, b) -> b >= a }, "done must not regress")
            // 暂停后不再提交第二片（页 budget+1..total）。
            ((DownloadService.SLICE_PAGE_BUDGET + 1)..total).forEach { p ->
                verify(galleryLookup, never()).fetchImageUrl(901L, "tokL", p)
            }
            // 无自动重试：若排过 scheduleAutoRetry，重试计数已不是第 1 次。
            assertEquals(1, service.nextAutoRetryAttempt(1L, 0))
        } finally {
            pageRelease.countDown()
            awaitUntil(30_000) {
                (longRow.state == 0 || longRow.state == 3 || longRow.state == 4) &&
                    (otherRow.state == 3 || otherRow.state == 4)
            }
            server.shutdown()
        }
    }

    @Test
    fun `ban detected in a long gallery slice pauses it without yielding or retrying`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val total = DownloadService.SLICE_PAGE_BUDGET * 2 + 5
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; this.total = total
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "901").absolutePath
        }
        val otherRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokS"; title = "T"; state = 0; this.total = 1
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "902").absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(otherRow))
        val saves = CopyOnWriteArrayList<SaveSnap>()
        recordSaves(saves)
        val waitersReady = CountDownLatch(1)
        org.mockito.Mockito.doAnswer {
            waitersReady.await(5, TimeUnit.SECONDS)
            throw com.hippo.anotherviewer.client.exception.SiteException(
                "Your IP address has been temporarily banned for excessive request rate"
            )
        }.`when`(galleryLookup).fetchImageUrl(eq(901L), eq("tokL"), anyInt())
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokS"), anyInt())).thenAnswer { inv ->
            server.url("/short/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(availability.onDownloadBan(argThatK<String> { it != null && it.contains("banned") })).thenReturn(true)
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            waitersReady.countDown()
            awaitUntil(30_000) { longRow.error == DownloadService.ERROR_BANNED && otherRow.state == 3 }
            awaitUntil(5_000) { service.queuedDownloadIdsInOrder().isEmpty() }
            Thread.sleep(200)

            assertEquals(0, longRow.state)
            assertEquals(DownloadService.ERROR_BANNED, longRow.error)
            assertEquals(0, longRow.done)
            assertEquals(3, otherRow.state)
            val rowSaves = saves.filter { it.id == 1L }
            assertTrue(rowSaves.none { it.state == 4 }, "ban must not write FAILED: ${rowSaves.map { it.state }}")
            assertEquals(1, rowSaves.count { it.state == 1 }, "ban path must not write a yield state=1: ${rowSaves.map { it.state }}")
            ((DownloadService.SLICE_PAGE_BUDGET + 1)..total).forEach { p ->
                verify(galleryLookup, never()).fetchImageUrl(901L, "tokL", p)
            }
            // 无自动重试：若排过 scheduleAutoRetry，重试计数已不是第 1 次。
            assertEquals(1, service.nextAutoRetryAttempt(1L, 0))
        } finally {
            waitersReady.countDown()
            awaitUntil(30_000) {
                (longRow.state == 0 || longRow.state == 4) && (otherRow.state == 3 || otherRow.state == 4)
            }
            server.shutdown()
        }
    }

    @Test
    fun `resume counts existing pages from the start and yields only missing pages`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val budget = DownloadService.SLICE_PAGE_BUDGET
        val total = budget + 10
        val existing = 5
        val longDir = java.io.File(java.io.File(tempDir, "downloads"), "901").apply { mkdirs() }
        (1..existing).forEach { p -> java.io.File(longDir, "%08d.webp".format(p)).writeBytes(ByteArray(16) { 7 }) }
        val otherRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokS"; title = "T"; state = 0; this.total = 1
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "902").absolutePath
        }
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; this.total = total
            downloadDir = longDir.absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(otherRow))
        val saves = CopyOnWriteArrayList<SaveSnap>()
        recordSaves(saves)
        val waitersReady = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            waitersReady.await(5, TimeUnit.SECONDS)
            server.url("/long/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokS"), anyInt())).thenAnswer { inv ->
            server.url("/short/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            waitersReady.countDown()
            awaitUntil(30_000) { longRow.state == 3 && otherRow.state == 3 }

            assertEquals(3, longRow.state)
            assertEquals(total, longRow.done)
            assertNull(longRow.error)
            val rowSaves = saves.filter { it.id == 1L }
            assertEquals(
                existing,
                rowSaves.first { it.state == 2 }.done,
                "initial done must start from existing pages, not 0",
            )
            assertTrue(
                rowSaves.filter { it.state == 1 }.any { it.done == existing + budget && it.done < total },
                "expected a mid-way yielded state=1 with existing+budget done: ${rowSaves.map { it.state to it.done }}",
            )
            assertTrue(
                rowSaves.map { it.done }.zipWithNext().all { (a, b) -> b >= a },
                "done must never regress: ${rowSaves.map { it.done }}",
            )
            assertTrue(rowSaves.none { it.state == 4 })
            assertTrue(rowSaves.all { it.error == null })
            (1..existing).forEach { p ->
                verify(galleryLookup, never()).fetchImageUrl(901L, "tokL", p)
                assertTrue(java.io.File(longDir, "%08d.webp".format(p)).isFile)
                assertFalse(java.io.File(longDir, "%08d.jpg".format(p)).exists())
            }
            ((existing + 1)..total).forEach { p ->
                verify(galleryLookup, times(1)).fetchImageUrl(901L, "tokL", p)
                assertTrue(java.io.File(longDir, "%08d.jpg".format(p)).isFile)
            }
            assertEquals(total - existing + 1, server.requestCount)
        } finally {
            waitersReady.countDown()
            awaitUntil(30_000) {
                (longRow.state == 3 || longRow.state == 4) && (otherRow.state == 3 || otherRow.state == 4)
            }
            server.shutdown()
        }
    }

    @Test
    fun `long gallery with no waiting tasks runs in one round without yielding`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val total = DownloadService.SLICE_PAGE_BUDGET * 2 + 5
        val dir = java.io.File(java.io.File(tempDir, "downloads"), "901")
        val row = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; this.total = total
            downloadDir = dir.absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))
        val saves = CopyOnWriteArrayList<SaveSnap>()
        recordSaves(saves)
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            server.url("/long/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            awaitUntil(30_000) { row.state == 3 }
            assertEquals(3, row.state)
            assertEquals(total, row.done)
            assertNull(row.error)
            val states = saves.filter { it.id == 1L }.map { it.state }
            // 唯一一次 state=1 写是 startDownload 的入队写；没有等待者时不得再写让出态。
            assertEquals(1, states.count { it == 1 }, "no yield state=1 write without waiters: $states")
            assertTrue(states.none { it == 4 })
            (1..total).forEach { p -> assertTrue(java.io.File(dir, "%08d.jpg".format(p)).isFile) }
            assertEquals(total, server.requestCount)
            // 无等待者不让出：不发 state=1 进度帧，也不发失败帧。
            verify(eventPublisher, never()).publishEvent(argThatK<Any> { event ->
                event is DownloadProgress && event.gid == 901L && event.state == 1
            })
            verify(eventPublisher, never()).publishEvent(argThatK<Any> { event ->
                event is DownloadProgress && event.gid == 901L && event.state == 4
            })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `yielding a long gallery does not bump its auto retry counter`() {
        service.applyGalleryConcurrency(1)
        `when`(availability.isBlocked()).thenReturn(false)
        val valid = fixture("valid.jpg")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(Buffer().write(valid))
            }
            start()
        }
        val budget = DownloadService.SLICE_PAGE_BUDGET
        val longTotal = budget * 2 + 5
        val longRow = DownloadInfoEntity().apply {
            id = 1L; gid = 901L; token = "tokL"; title = "T"; state = 0; total = longTotal
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "901").absolutePath
        }
        val blockerRow = DownloadInfoEntity().apply {
            id = 2L; gid = 902L; token = "tokB"; title = "T"; state = 0; total = 1
            downloadDir = java.io.File(java.io.File(tempDir, "downloads"), "902").absolutePath
        }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(longRow))
        `when`(downloadRepository.findById(2L)).thenReturn(Optional.of(blockerRow))
        val saves = CopyOnWriteArrayList<SaveSnap>()
        recordSaves(saves)
        val waitersReady = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(901L), eq("tokL"), anyInt())).thenAnswer { inv ->
            waitersReady.await(5, TimeUnit.SECONDS)
            server.url("/long/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        val blockerHolding = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        `when`(galleryLookup.fetchImageUrl(eq(902L), eq("tokB"), anyInt())).thenAnswer { inv ->
            blockerHolding.countDown()
            releaseBlocker.await(15, TimeUnit.SECONDS)
            server.url("/blocker/${inv.getArgument<Int>(2)}.jpg").toString()
        }
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        try {
            assertTrue(service.startDownload(1L))
            assertTrue(service.startDownload(2L))
            waitersReady.countDown()
            assertTrue(blockerHolding.await(15, TimeUnit.SECONDS))

            awaitUntil(5_000) { service.queuedDownloadIdsInOrder() == listOf(1L) }
            assertEquals(1, longRow.state)
            assertEquals(budget, longRow.done)
            assertNull(longRow.error)
            assertTrue(saves.filter { it.id == 1L }.none { it.state == 4 })
            // 让出不递增重试计数：若让出排过 scheduleAutoRetry，这里会拿到第 2 次。
            assertEquals(1, service.nextAutoRetryAttempt(1L, budget))
            Thread.sleep(250)
            // 让出后无自动重试回调整改待跑行。
            assertEquals(1, longRow.state)
            assertNull(longRow.error)

            releaseBlocker.countDown()
            awaitUntil(30_000) { longRow.state == 3 && blockerRow.state == 3 }
            assertEquals(3, longRow.state)
            assertEquals(longTotal, longRow.done)
            assertEquals(3, blockerRow.state)
            assertEquals(1, blockerRow.done)
        } finally {
            waitersReady.countDown()
            releaseBlocker.countDown()
            awaitUntil(30_000) {
                (longRow.state == 3 || longRow.state == 4) && (blockerRow.state == 3 || blockerRow.state == 4)
            }
            server.shutdown()
        }
    }

    /** 一次 save 落库时的字段快照（行对象随后仍会被继续改写，不能只存引用）。 */
    private data class SaveSnap(val id: Long, val state: Int, val done: Int, val error: String?)

    /** 记录每次 save 落库的字段快照（写来自 worker/persister 线程，用线程安全列表）。 */
    private fun recordSaves(sink: CopyOnWriteArrayList<SaveSnap>) {
        `when`(downloadRepository.save(any(DownloadInfoEntity::class.java))).thenAnswer { inv ->
            val e = inv.getArgument<DownloadInfoEntity>(0)
            sink.add(SaveSnap(e.id, e.state, e.done, e.error))
            e
        }
    }

    /** 测试辅助：构造同 id 的独立副本（startDownload 会把 state 写进加载的行）。 */
    private fun DownloadInfoEntity.copyLike(): DownloadInfoEntity = DownloadInfoEntity().apply {
        id = this@copyLike.id
        gid = this@copyLike.gid
        token = this@copyLike.token
        title = this@copyLike.title
        state = this@copyLike.state
        total = this@copyLike.total
        done = this@copyLike.done
        label = this@copyLike.label
        downloadDir = this@copyLike.downloadDir
    }

    // ── P2-8: 下载完成评论补抓推进 commentsCheckedAt 水位 ──────────────────────

    /** 真实站点 UUID 形状的 token（36 字符），详情页夹具与抓取 URL 共用。 */
    private val CAPTURE_TOKEN = "0123456789abcdef0123456789abcdef0123"

    /**
     * 评论补抓用详情页夹具（与 MetadataRepairServiceTest.detailPage 同形状：
     * `var gid/token`、`#taglist`、`.gm`、`.ptt`、`Length:` 行缺一个
     * GalleryDetailParser.parse 就抛 ParseException，整次抓取会被记成失败）。
     */
    private fun captureDetailPage(gid: Long, commentsHtml: String = ""): String = """
        <html><body>
          <script>var gid = $gid; var token = "$CAPTURE_TOKEN"; var apiuid = -1; var apikey = "abcdef";</script>
          <div id="taglist"><table><tbody><tr>
            <td class="tc">artist:</td>
            <td><div id="td_artist"><a href="#">bob</a></div></td>
          </tr></tbody></table></div>
          <div id="gnd"></div>
          <div class="gm" id="gm"><div id="gd5">
            <table><tbody><tr><td>Length:</td><td>39 pages</td></tr></tbody></table>
          </div></div>
          <div class="ptt"><div><span><a href="#">1</a><a href="#">2</a><a href="#">3</a></span></div></div>
          <table><tbody><tr><td class="x"><a href="#">1</a></td><td class="y">&gt;</td></tr></tbody></table>
          <div id="cdiv">
            $commentsHtml
            <div id="chd"></div>
          </div>
        </body></html>
    """.trimIndent()

    /** 忠实于上游形状：`<a name="cN">` 是评论节点的前一个兄弟，id 由它给出。 */
    private fun captureCommentHtml(id: Long, user: String, text: String): String = """
        <a name="c$id"></a>
        <div class="c1">
          <div class="c3">Posted on 01 December 2026, 12:00 by: &nbsp; <a href="u">$user</a></div>
          <div class="c5"><span>3</span></div>
          <div class="c6">$text</div>
        </div>
    """.trimIndent()

    private fun captureRow(id: Long, gid: Long) = DownloadInfoEntity().apply {
        this.id = id
        this.gid = gid
        token = CAPTURE_TOKEN
        deleted = false
        commentsCheckedAt = 0L
        lastModified = 1L
    }

    /** Host 重写：详情页 URL 由 SiteUrl 拼死为真实站点，测试里落到本地（同 MetadataRepairServiceTest）。 */
    private fun captureClient(server: MockWebServer): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val rewritten = server.url("/").newBuilder()
                    .encodedPath(original.url.encodedPath)
                    .encodedQuery(original.url.encodedQuery)
                    .build()
                chain.proceed(original.newBuilder().url(rewritten).build())
            }
            .build()

    /** 评论补抓专用独立服务实例（自带 repo/comments/session，不动 setUp 的主 service）。 */
    private fun commentCaptureService(
        repo: DownloadInfoRepository,
        comments: GalleryCommentService,
        session: SiteSessionManager,
    ): DownloadService = DownloadService(
        repo,
        mock(DownloadLabelRepository::class.java),
        config,
        eventPublisher,
        mock(ImageCacheService::class.java),
        session,
        mock(GalleryLookupService::class.java),
        mock(ServerConfigService::class.java),
        mock(EhAvailabilityService::class.java),
        mock(DownloadDirIndex::class.java),
        mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java),
        stubProvider("test-user"),
        mock(PageFileHashRepository::class.java),
        subscriptionMetaRepository = mock(SubscriptionMetaRepository::class.java),
        galleryCommentService = comments,
    )

    /** 反射触达私有的 scheduleCommentCapture（任务落在静态单线程 COMMENT_EXECUTOR 上）。 */
    private fun invokeCommentCapture(target: DownloadService, gid: Long, token: String) {
        val method = DownloadService::class.java
            .getDeclaredMethod("scheduleCommentCapture", java.lang.Long.TYPE, String::class.java)
        method.isAccessible = true
        method.invoke(target, gid, token)
    }

    @Test
    fun `comment capture success advances the commentsCheckedAt watermark`() {
        val server = MockWebServer().apply {
            start()
        }
        try {
            val repo = mock(DownloadInfoRepository::class.java)
            val row = captureRow(id = 7L, gid = 5001L)
            `when`(repo.findAllByGid(5001L)).thenReturn(listOf(row))
            var captured: List<GalleryComment> = emptyList()
            val comments = mock(GalleryCommentService::class.java)
            `when`(comments.replace(anyLong(), anyList())).thenAnswer { inv ->
                captured = inv.getArgument<List<GalleryComment>>(1)
                captured.size
            }
            server.enqueue(
                MockResponse().setBody(captureDetailPage(5001L, captureCommentHtml(11L, "alice", "hello")))
            )
            val session = mock(SiteSessionManager::class.java)
            `when`(session.okHttpClient).thenReturn(captureClient(server))
            val svc = commentCaptureService(repo, comments, session)

            val before = System.currentTimeMillis()
            invokeCommentCapture(svc, 5001L, CAPTURE_TOKEN)

            awaitUntil { row.commentsCheckedAt > 0 }
            assertTrue(row.commentsCheckedAt >= before, "抓取成功后评论戳应推到 now")
            assertEquals(11L, captured.single().id)
            assertEquals("hello", captured.single().comment)
            verify(repo).saveAll(any<Iterable<DownloadInfoEntity>>())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `comment capture failure leaves the watermark untouched for the next repair round`() {
        val server = MockWebServer()
        server.start()
        try {
            val repo = mock(DownloadInfoRepository::class.java)
            val failing = captureRow(id = 7L, gid = 5001L)
            val succeeding = captureRow(id = 8L, gid = 5002L)
            `when`(repo.findAllByGid(5001L)).thenReturn(listOf(failing))
            `when`(repo.findAllByGid(5002L)).thenReturn(listOf(succeeding))
            val comments = mock(GalleryCommentService::class.java)
            `when`(comments.replace(anyLong(), anyList())).thenReturn(1)
            // 按 gid 路由：5001 的详情页永远 500，5002 给正常评论页（不依赖 enqueue 顺序）。
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path!!.contains("/g/5001/")) MockResponse().setResponseCode(500)
                    else MockResponse().setBody(captureDetailPage(5002L, captureCommentHtml(12L, "bob", "ok")))
            }
            val session = mock(SiteSessionManager::class.java)
            `when`(session.okHttpClient).thenReturn(captureClient(server))
            val svc = commentCaptureService(repo, comments, session)

            invokeCommentCapture(svc, 5001L, CAPTURE_TOKEN)
            invokeCommentCapture(svc, 5002L, CAPTURE_TOKEN)
            // COMMENT_EXECUTOR 单线程 FIFO：第二个任务推完戳即证明第一个已收尾。
            awaitUntil { succeeding.commentsCheckedAt > 0 }

            assertEquals(0L, failing.commentsCheckedAt, "抓取失败不推戳：留给巡检评论支下轮重试")
            verify(comments, never()).replace(eq(5001L), anyList())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `comment capture does not stamp a tombstoned row`() {
        val server = MockWebServer()
        server.start()
        try {
            val repo = mock(DownloadInfoRepository::class.java)
            val tombstoned = captureRow(id = 7L, gid = 5001L).apply { deleted = true }
            val live = captureRow(id = 8L, gid = 5002L)
            `when`(repo.findAllByGid(5001L)).thenReturn(listOf(tombstoned))
            `when`(repo.findAllByGid(5002L)).thenReturn(listOf(live))
            val comments = mock(GalleryCommentService::class.java)
            `when`(comments.replace(anyLong(), anyList())).thenReturn(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                    captureDetailPage(
                        if (request.path!!.contains("/g/5001/")) 5001L else 5002L,
                        captureCommentHtml(13L, "carol", "x"),
                    )
                )
            }
            val session = mock(SiteSessionManager::class.java)
            `when`(session.okHttpClient).thenReturn(captureClient(server))
            val svc = commentCaptureService(repo, comments, session)

            invokeCommentCapture(svc, 5001L, CAPTURE_TOKEN)
            invokeCommentCapture(svc, 5002L, CAPTURE_TOKEN)
            // FIFO 哨兵：live 行推完戳即证明 5001 的墓碑任务已收尾。
            awaitUntil { live.commentsCheckedAt > 0 }

            // 抓取本身成功（replace 已落库），但行是墓碑：不推戳、不 save。
            assertEquals(0L, tombstoned.commentsCheckedAt, "墓碑行不推戳：状态写不得复活墓碑（A7-2）")
            verify(comments).replace(eq(5001L), anyList())
            verify(repo, times(1)).saveAll(any<Iterable<DownloadInfoEntity>>())
        } finally {
            server.shutdown()
        }
    }
}
