package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.client.parser.GalleryListParser
import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.DownloadAddRequest
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleKind
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.SubscriptionSeenRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import java.util.Optional

/**
 * 历史追补「只收集」分支定向测试（2026-12-26 P2#3）。
 *
 * 覆盖 [SubscriptionBackfillService] 的 `cacheOnly || judgmentLayerEnabled()`
 * continue 分支（判定层开启时同样只采集）：不 evaluate、不 markSeen、不下载、
 * 不落判定行，但 metaCache.cache 照旧；以及判定层关闭时的原判定链路对照。
 *
 * 列表拉取是 SiteEngine 的静态调用，用 mockStatic 桩住；单页（nextHref=null，
 * END_OF_LIST 收尾）避免 5s/页的追补节奏 sleep。桩调用遵循本包约定：
 * Kotlin 非空参数方法一律传真实值（Mockito.any() 返回 null 会触发空检查
 * NPE）；「整个协作者零交互」用 verifyNoMoreInteractions；any() 只留给
 * 平台类型（Java 继承方法）的调用。
 */
class SubscriptionBackfillServiceTest {
    private lateinit var ruleRepository: SubscriptionRuleRepository
    private lateinit var seenRepository: SubscriptionSeenRepository
    private lateinit var triageRepository: TriageDecisionRepository
    private lateinit var downloadInfoRepository: DownloadInfoRepository
    private lateinit var downloadService: DownloadService
    private lateinit var sessionManager: SiteSessionManager
    private lateinit var serverConfig: ServerConfigService
    private lateinit var syncClock: SyncClock
    private lateinit var usernameProvider: CurrentUsernameProvider
    private lateinit var ruleEngine: SubscriptionRuleEngine
    private lateinit var blockFilterService: BlockFilterService
    private lateinit var budget: SubscriptionBudgetService
    private lateinit var metaCache: SubscriptionMetaCacheService
    private lateinit var availability: EhAvailabilityService
    private lateinit var service: SubscriptionBackfillService

    @BeforeEach
    fun setUp() {
        ruleRepository = mock(SubscriptionRuleRepository::class.java)
        seenRepository = mock(SubscriptionSeenRepository::class.java)
        triageRepository = mock(TriageDecisionRepository::class.java)
        downloadInfoRepository = mock(DownloadInfoRepository::class.java)
        downloadService = mock(DownloadService::class.java)
        sessionManager = mock(SiteSessionManager::class.java)
        serverConfig = mock(ServerConfigService::class.java)
        syncClock = mock(SyncClock::class.java)
        usernameProvider = mock(CurrentUsernameProvider::class.java)
        ruleEngine = mock(SubscriptionRuleEngine::class.java)
        blockFilterService = mock(BlockFilterService::class.java)
        budget = mock(SubscriptionBudgetService::class.java)
        metaCache = mock(SubscriptionMetaCacheService::class.java)
        availability = mock(EhAvailabilityService::class.java)
        service = SubscriptionBackfillService(
            ruleRepository = ruleRepository,
            seenRepository = seenRepository,
            triageRepository = triageRepository,
            downloadInfoRepository = downloadInfoRepository,
            downloadService = downloadService,
            sessionManager = sessionManager,
            serverConfig = serverConfig,
            syncClock = syncClock,
            usernameProvider = usernameProvider,
            ruleEngine = ruleEngine,
            blockFilterService = blockFilterService,
            budget = budget,
            metaCache = metaCache,
            availability = availability,
        )
        Mockito.lenient().`when`(syncClock.next()).thenReturn(1000L)
        Mockito.lenient().`when`(usernameProvider.currentUsername()).thenReturn("tester")
    }

    private fun rule() = SubscriptionRuleEntity().apply {
        id = 3
        name = "rule-3"
        kind = SubscriptionRuleKind.KEYWORD.value
        enabled = true
        deleted = false
        label = 7
    }

    private fun info(gid: Long) = GalleryInfo().apply {
        this.gid = gid
        token = "tok$gid"
        title = "中文画集"
    }

    private fun page(items: List<GalleryInfo>) = GalleryListParser.Result().apply {
        galleryInfoList = items
        nextHref = null
    }

    /** 一轮追补的公共桩：熔断开、规则在、无断点（startPage=0 显式给）。 */
    private fun stubRound(rule: SubscriptionRuleEntity) {
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(ruleRepository.findById(rule.id)).thenReturn(Optional.of(rule))
        `when`(blockFilterService.snapshot()).thenReturn(BlockedFilters.NONE)
        `when`(seenRepository.findBySubscriptionId(rule.id)).thenReturn(emptyList())
        `when`(serverConfig.getLong("subscription.backfill.rule.${rule.id}", -1L)).thenReturn(-1L)
    }

    @Test
    fun `判定层开启时追补只缓存元数据不判定不记 seen 不下载`() {
        val rule = rule()
        val item = info(111L)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(true)
        stubRound(rule)

        lateinit var result: SubscriptionBackfillService.BackfillResult
        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            result = service.backfill(ruleId = 3L, startPage = 0, pageLimit = 1)
        }

        assertEquals(1, result.pagesScanned)
        assertEquals(0, result.newCandidates)
        assertEquals(0, result.accepted)
        assertEquals("END_OF_LIST", result.stoppedReason)
        assertTrue(result.finished)
        // 采集照旧
        verify(metaCache).cache(item, 3L)
        // 判定分支 continue：不判定、不记 seen、不下载、不落判定行
        // evaluate/addDownload 是 Kotlin 非空参数方法（any() 会 NPE）→ 零交互断言；
        // save 继承自 Java JpaRepository（平台类型）→ any() 安全。
        verifyNoMoreInteractions(ruleEngine, downloadService)
        verify(seenRepository, never()).save(Mockito.any())
        verify(triageRepository, never()).save(Mockito.any())
    }

    @Test
    fun `cacheOnly 模式同样只缓存不判定`() {
        val rule = rule()
        val item = info(111L)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        stubRound(rule)

        lateinit var result: SubscriptionBackfillService.BackfillResult
        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            result = service.backfill(ruleId = 3L, startPage = 0, cacheOnly = true, pageLimit = 1)
        }

        assertEquals(1, result.pagesScanned)
        assertEquals(0, result.newCandidates)
        assertEquals("END_OF_LIST", result.stoppedReason)
        verify(metaCache).cache(item, 3L)
        verifyNoMoreInteractions(ruleEngine, downloadService)
        verify(seenRepository, never()).save(Mockito.any())
        verify(triageRepository, never()).save(Mockito.any())
    }

    @Test
    fun `判定层关闭时追补走原链路并落 backfill 判定行`() {
        val rule = rule()
        val item = info(111L)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        stubRound(rule)
        // params=null → parseParams 回落默认 SubscriptionRuleParams；快照 = NONE。
        `when`(ruleEngine.evaluate(item, SubscriptionRuleParams(), BlockedFilters.NONE))
            .thenReturn(SubscriptionRuleEngine.Verdict(SubscriptionRuleEngine.RuleVerdict.ACCEPT, "keyword hit"))
        `when`(budget.canAutoDownload()).thenReturn(true)
        `when`(downloadInfoRepository.findAllByGid(111L)).thenReturn(emptyList())
        val request = DownloadAddRequest(
            gid = 111L,
            token = "tok111",
            title = "中文画集",
            thumb = null,
            label = 7,
            auto = true,
        )
        `when`(downloadService.addDownload(request)).thenReturn(true)
        `when`(downloadInfoRepository.findByGid(111L)).thenReturn(DownloadInfoEntity().apply { id = 42L; gid = 111L })
        `when`(seenRepository.existsBySubscriptionIdAndGid(3L, 111L)).thenReturn(false)
        `when`(triageRepository.findByGid(111L)).thenReturn(null)

        lateinit var result: SubscriptionBackfillService.BackfillResult
        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            result = service.backfill(ruleId = 3L, startPage = 0, pageLimit = 1)
        }

        assertEquals(1, result.newCandidates)
        assertEquals(1, result.accepted)
        assertEquals(1, result.downloadsStarted)
        assertEquals("END_OF_LIST", result.stoppedReason)
        verify(downloadService).startDownload(42L)
        val triageCaptor = ArgumentCaptor.forClass(TriageDecisionEntity::class.java)
        verify(triageRepository).save(triageCaptor.capture())
        assertEquals("backfill", triageCaptor.value.source)
        assertEquals("ACCEPT", triageCaptor.value.verdict)
        assertEquals(42L, triageCaptor.value.actedOn)
        verify(seenRepository).save(Mockito.any())
    }

    // ── P2-6：tryAutoDownload 元数据透传 ───────────────────────────────
    // 列表页已带 titleJpn/category/posted/uploader/rating；建行时必须一并
    // 落进 DownloadAddRequest，否则空 titleJpn backlog 只会随追补增长。
    // 捕获用 captureK（returnsNotNull 契约）：addDownload 是 Kotlin 非空
    // 参数方法，裸 captor.capture()/Mockito.any() 会在调用点被空检查 NPE。

    @Test
    fun `追补自动下载把列表页已有元数据透传进下载行`() {
        val rule = rule()
        val item = info(222L).apply {
            titleJpn = "日本語タイトル"
            category = 2
            posted = "2024-05-01 12:00"
            uploader = "artist-x"
            rating = 4.5f
        }
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        stubRound(rule)
        `when`(ruleEngine.evaluate(item, SubscriptionRuleParams(), BlockedFilters.NONE))
            .thenReturn(SubscriptionRuleEngine.Verdict(SubscriptionRuleEngine.RuleVerdict.ACCEPT, "keyword hit"))
        `when`(budget.canAutoDownload()).thenReturn(true)
        `when`(downloadInfoRepository.findAllByGid(222L)).thenReturn(emptyList())
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)
        `when`(downloadInfoRepository.findByGid(222L)).thenReturn(DownloadInfoEntity().apply { id = 43L; gid = 222L })
        `when`(seenRepository.existsBySubscriptionIdAndGid(3L, 222L)).thenReturn(false)
        `when`(triageRepository.findByGid(222L)).thenReturn(null)

        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            service.backfill(ruleId = 3L, startPage = 0, pageLimit = 1)
        }

        val captor = ArgumentCaptor.forClass(DownloadAddRequest::class.java)
        verify(downloadService).addDownload(captureK<DownloadAddRequest>(captor))
        val request = captor.value
        // 既有字段原样（auto/label/token/title 回退逻辑不受 P2-6 影响）。
        assertEquals(222L, request.gid)
        assertEquals("tok222", request.token)
        assertEquals("中文画集", request.title)
        assertNull(request.thumb)
        assertEquals(7, request.label)
        assertEquals(true, request.auto)
        // P2-6：列表页元数据全部透传。
        assertEquals("日本語タイトル", request.titleJpn)
        assertEquals(2, request.category)
        assertEquals("2024-05-01 12:00", request.posted)
        assertEquals("artist-x", request.uploader)
        assertEquals(4.5f, request.rating)
    }

    @Test
    fun `追补自动下载对空白元数据按未知处理`() {
        val rule = rule()
        val item = info(333L).apply {
            titleJpn = "   "
            posted = ""
            uploader = "  "
            // category/rating 保持默认 0/0f——两侧共用的「未知」哨兵。
        }
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        stubRound(rule)
        `when`(ruleEngine.evaluate(item, SubscriptionRuleParams(), BlockedFilters.NONE))
            .thenReturn(SubscriptionRuleEngine.Verdict(SubscriptionRuleEngine.RuleVerdict.ACCEPT, "keyword hit"))
        `when`(budget.canAutoDownload()).thenReturn(true)
        `when`(downloadInfoRepository.findAllByGid(333L)).thenReturn(emptyList())
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)
        `when`(downloadInfoRepository.findByGid(333L)).thenReturn(DownloadInfoEntity().apply { id = 44L; gid = 333L })
        `when`(seenRepository.existsBySubscriptionIdAndGid(3L, 333L)).thenReturn(false)
        `when`(triageRepository.findByGid(333L)).thenReturn(null)

        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            service.backfill(ruleId = 3L, startPage = 0, pageLimit = 1)
        }

        val captor = ArgumentCaptor.forClass(DownloadAddRequest::class.java)
        verify(downloadService).addDownload(captureK<DownloadAddRequest>(captor))
        val request = captor.value
        // 空白字符串归一成 null（未知），不把 '' 当有效值硬传。
        assertNull(request.titleJpn)
        assertNull(request.posted)
        assertNull(request.uploader)
        // 0/0f 本来就是「未知」哨兵，原样透传。
        assertEquals(0, request.category)
        assertEquals(0f, request.rating)
    }

    @Test
    fun `追补自动下载超长元数据按实体列宽截断`() {
        val rule = rule()
        val item = info(444L).apply {
            titleJpn = "t".repeat(600)
            posted = "2024-05-01 12:00" + "p".repeat(100)
            uploader = "u".repeat(300)
        }
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        stubRound(rule)
        `when`(ruleEngine.evaluate(item, SubscriptionRuleParams(), BlockedFilters.NONE))
            .thenReturn(SubscriptionRuleEngine.Verdict(SubscriptionRuleEngine.RuleVerdict.ACCEPT, "keyword hit"))
        `when`(budget.canAutoDownload()).thenReturn(true)
        `when`(downloadInfoRepository.findAllByGid(444L)).thenReturn(emptyList())
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)
        `when`(downloadInfoRepository.findByGid(444L)).thenReturn(DownloadInfoEntity().apply { id = 45L; gid = 444L })
        `when`(seenRepository.existsBySubscriptionIdAndGid(3L, 444L)).thenReturn(false)
        `when`(triageRepository.findByGid(444L)).thenReturn(null)

        Mockito.mockStatic(SiteEngine::class.java).use { mocked ->
            mocked.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt())
            }.thenReturn(page(listOf(item)))
            service.backfill(ruleId = 3L, startPage = 0, pageLimit = 1)
        }

        val captor = ArgumentCaptor.forClass(DownloadAddRequest::class.java)
        verify(downloadService).addDownload(captureK<DownloadAddRequest>(captor))
        val request = captor.value
        // 截断上限对齐 GalleryInfoBase 列宽（titleJpn 512 / posted 64 / uploader 256）。
        assertEquals(512, request.titleJpn?.length)
        assertEquals(64, request.posted?.length)
        assertEquals(256, request.uploader?.length)
    }
}
