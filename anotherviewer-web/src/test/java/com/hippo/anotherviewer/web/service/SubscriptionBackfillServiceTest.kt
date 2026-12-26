package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.client.parser.GalleryListParser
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
}
