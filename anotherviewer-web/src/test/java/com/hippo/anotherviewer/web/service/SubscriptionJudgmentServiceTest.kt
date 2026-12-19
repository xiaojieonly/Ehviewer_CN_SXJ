package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import java.util.Optional

/**
 * 判定层单测（2026-12-13）：覆盖评分排序、判定模式禁用、以及「评分 → 入队」主链路。
 *
 * 桩调用一律用**真实参数**（不用 any()），避免 Kotlin 非空参数在 Mockito 下被注入
 * null 触发 NPE（详情补全单测同款约定）；规则引擎用真实实例，经 keyword 命中
 * 走 ACCEPT，不 mock 纯函数。
 */
class SubscriptionJudgmentServiceTest {
    private lateinit var metaRepository: SubscriptionMetaRepository
    private lateinit var triageRepository: TriageDecisionRepository
    private lateinit var ruleRepository: SubscriptionRuleRepository
    private lateinit var downloadInfoRepository: DownloadInfoRepository
    private lateinit var downloadService: DownloadService
    private lateinit var blockFilterService: BlockFilterService
    private lateinit var availability: EhAvailabilityService
    private lateinit var serverConfig: ServerConfigService
    private lateinit var syncClock: SyncClock
    private lateinit var service: SubscriptionJudgmentService

    @BeforeEach
    fun setUp() {
        metaRepository = mock(SubscriptionMetaRepository::class.java)
        triageRepository = mock(TriageDecisionRepository::class.java)
        ruleRepository = mock(SubscriptionRuleRepository::class.java)
        downloadInfoRepository = mock(DownloadInfoRepository::class.java)
        downloadService = mock(DownloadService::class.java)
        blockFilterService = mock(BlockFilterService::class.java)
        availability = mock(EhAvailabilityService::class.java)
        serverConfig = mock(ServerConfigService::class.java)
        syncClock = mock(SyncClock::class.java)
        service = SubscriptionJudgmentService(
            metaRepository = metaRepository,
            triageRepository = triageRepository,
            ruleRepository = ruleRepository,
            downloadInfoRepository = downloadInfoRepository,
            downloadService = downloadService,
            ruleEngine = SubscriptionRuleEngine(),
            blockFilterService = blockFilterService,
            availability = availability,
            serverConfig = serverConfig,
            currentUsernameProvider = mock(CurrentUsernameProvider::class.java),
            syncClock = syncClock,
            paramsMapper = ObjectMapper(),
        )
        Mockito.lenient().`when`(syncClock.next()).thenReturn(1000L)
    }

    @Test
    fun `详情级元数据评分高于列表级同名条目`() {
        val detail = meta(gid = 1, pages = 60, favorites = 400, rating = 4.5f, metaLevel = "detail")
        val list = meta(gid = 2, pages = 60, favorites = 400, rating = 4.5f, metaLevel = null)
        assertTrue(service.scoreOf(detail) > service.scoreOf(list))
        assertTrue(service.scoreOf(detail) in 0f..1f)
    }

    @Test
    fun `页数与收藏数更高的候选项得分更高`() {
        val strong = meta(gid = 1, pages = 120, favorites = 2000, rating = 4.8f, metaLevel = "detail")
        val weak = meta(gid = 2, pages = 12, favorites = 3, rating = 3.2f, metaLevel = "detail")
        assertTrue(service.scoreOf(strong) > service.scoreOf(weak))
    }

    @Test
    fun `判定模式关闭时 tick 不评分也不入队`() {
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        val result = service.triggerOnce()
        assertEquals("disabled", result["skipped"])
        verify(metaRepository, never()).findPendingJudgment(PageRequest.of(0, 100))
    }

    @Test
    fun `评分后按分数把候选放入下载队列并记录 actedOn`() {
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(true)
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(blockFilterService.snapshot()).thenReturn(BlockedFilters.NONE)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_BATCH_SIZE, 100)).thenReturn(100L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA, 200)).thenReturn(200L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_START, 0)).thenReturn(0L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, 0)).thenReturn(0L)

        val rule = SubscriptionRuleEntity().apply {
            id = 3
            label = 3
            enabled = true
            deleted = false
            params = """{"keyword":"中文"}"""
        }
        val meta = meta(gid = 4400001, pages = 120, favorites = 2000, rating = 4.8f, metaLevel = "detail").apply {
            subscriptionId = 3
            token = "tok"
            title = "中文画集"
        }
        `when`(metaRepository.findPendingJudgment(PageRequest.of(0, 100)))
            .thenReturn(PageImpl(listOf(meta)))
        `when`(ruleRepository.findById(3L)).thenReturn(Optional.of(rule))

        val queued = TriageDecisionEntity().apply {
            gid = 4400001
            token = "tok"
            title = "中文画集"
            verdict = "ACCEPT"
            score = service.scoreOf(meta)
            subscriptionId = 3
        }

        // 入队请求与 service 内部构造的对象逐字段相同（data class equals 命中）。
        val request = com.hippo.anotherviewer.web.dto.DownloadAddRequest(
            gid = 4400001,
            token = "tok",
            title = "中文画集",
            thumb = null,
            label = 3,
            titleJpn = null,
            category = 0,
            posted = null,
            uploader = null,
            rating = 0f,
            auto = true,
        )
        `when`(downloadService.addDownload(request)).thenReturn(true)
        val downloadRow = DownloadInfoEntity().apply { id = 42; gid = 4400001 }
        `when`(downloadInfoRepository.findByGid(4400001)).thenReturn(downloadRow)
        `when`(triageRepository.findQueuedAccepts(PageRequest.of(0, 50)))
            .thenReturn(PageImpl(listOf(queued)))

        val result = service.triggerOnce()

        assertEquals(1, result["judged"])
        assertEquals(1, result["enqueued"])
        assertEquals(42L, queued.actedOn)
        verify(downloadService).startDownload(42L)
        verify(triageRepository).save(queued)
    }

    private fun meta(
        gid: Long,
        pages: Int,
        favorites: Int,
        rating: Float,
        metaLevel: String?,
    ) = SubscriptionMetaEntity().apply {
        this.gid = gid
        this.pages = pages
        this.favoriteCount = favorites
        this.rating = rating
        this.metaLevel = metaLevel
        this.posted = "2026-12-10 12:00"
    }
}
