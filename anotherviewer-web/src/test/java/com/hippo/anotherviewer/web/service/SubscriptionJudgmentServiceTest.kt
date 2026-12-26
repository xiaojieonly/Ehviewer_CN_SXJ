package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionSeenEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.SubscriptionSeenRepository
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
 * 2026-12-26 增补：判定关闭期的积压释放（P1）、软删重评与复活（P2#1）、
 * triggerOnce 并发让行（P2#2）、stats 积压计数。
 *
 * 桩调用一律用**真实参数**（不用 any()），避免 Kotlin 非空参数在 Mockito 下被注入
 * null 触发 NPE（详情补全单测同款约定）；规则引擎用真实实例，经 keyword 命中
 * 走 ACCEPT，不 mock 纯函数。
 */
class SubscriptionJudgmentServiceTest {
    private lateinit var metaRepository: SubscriptionMetaRepository
    private lateinit var triageRepository: TriageDecisionRepository
    private lateinit var seenRepository: SubscriptionSeenRepository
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
        seenRepository = mock(SubscriptionSeenRepository::class.java)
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
            seenRepository = seenRepository,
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

    @Test
    fun `判定关闭时心跳释放判定时期积压`() {
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        `when`(metaRepository.countJudgmentBacklog()).thenReturn(1L)
        val rule = SubscriptionRuleEntity().apply {
            id = 3
            enabled = true
            deleted = false
        }
        `when`(ruleRepository.findAll()).thenReturn(listOf(rule))
        val backlogRow = TriageDecisionEntity().apply {
            gid = 4400001
            subscriptionId = 3
            source = "judgment"
            verdict = "ACCEPT"
            score = 0.5f
            actedOn = null
            deleted = false
        }
        val ruleSourceRow = TriageDecisionEntity().apply {
            gid = 4400002
            subscriptionId = 3
            source = "rule"
            verdict = "REJECT"
            score = 0.9f
            actedOn = null
            deleted = false
        }
        val enqueuedRow = TriageDecisionEntity().apply {
            gid = 4400003
            subscriptionId = 3
            source = "judgment"
            verdict = "ACCEPT"
            score = 0.6f
            actedOn = 42L
            deleted = false
        }
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(listOf(3L)))
            .thenReturn(listOf(backlogRow, ruleSourceRow, enqueuedRow))
        val seenBacklog = SubscriptionSeenEntity().apply {
            subscriptionId = 3
            gid = 4400001
        }
        val seenOther = SubscriptionSeenEntity().apply {
            subscriptionId = 3
            gid = 4400009
        }
        `when`(seenRepository.findBySubscriptionId(3L)).thenReturn(listOf(seenBacklog, seenOther))

        service.judgmentTick()

        // 只删 judgment 来源、未入队、已评分的积压行；rule 来源与已入队行不动
        verify(triageRepository).delete(backlogRow)
        verify(triageRepository, never()).delete(ruleSourceRow)
        verify(triageRepository, never()).delete(enqueuedRow)
        // 对应 (ruleId, gid) 的 seen 水位解除，其余保留
        verify(seenRepository).delete(seenBacklog)
        verify(seenRepository, never()).delete(seenOther)
        // 关闭期不走评分路径
        verify(metaRepository, never()).findPendingJudgment(PageRequest.of(0, 100))
    }

    @Test
    fun `无积压时关闭期心跳不做重扫`() {
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(false)
        `when`(metaRepository.countJudgmentBacklog()).thenReturn(0L)

        service.judgmentTick()

        verify(ruleRepository, never()).findAll()
        verify(seenRepository, never()).findBySubscriptionId(Mockito.anyLong())
        verify(metaRepository, never()).findPendingJudgment(PageRequest.of(0, 100))
    }

    @Test
    fun `stats 报告判定时期积压计数`() {
        `when`(triageRepository.findQueuedAccepts(PageRequest.of(0, 1)))
            .thenReturn(PageImpl(emptyList()))
        `when`(metaRepository.count()).thenReturn(10L)
        `when`(triageRepository.countByScoreIsNotNull()).thenReturn(7L)
        `when`(metaRepository.countJudgmentBacklog()).thenReturn(5L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA, 200)).thenReturn(200L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_START, 0)).thenReturn(0L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, 0)).thenReturn(0L)

        val stats = service.stats()

        assertEquals(5L, stats["judgmentBacklog"])
        assertEquals(7L, stats["scoredRows"])
    }

    @Test
    fun `triggerOnce 与调度并发时后到者让行`() {
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_ENABLED, false))
            .thenReturn(true)
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(blockFilterService.snapshot()).thenReturn(BlockedFilters.NONE)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_BATCH_SIZE, 100)).thenReturn(100L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA, 200)).thenReturn(200L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_START, 0)).thenReturn(0L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT, 0)).thenReturn(0L)
        var inner: Map<String, Any>? = null
        // 外层轮还在跑（running 已占）时桩内重入 triggerOnce：模拟「调度 tick
        // 进行中用户手动触发」——CAS 应拒绝后到者，不再进入评分路径。
        `when`(metaRepository.findPendingJudgment(PageRequest.of(0, 100))).thenAnswer {
            inner = service.triggerOnce()
            PageImpl(emptyList<SubscriptionMetaEntity>())
        }
        `when`(triageRepository.findQueuedAccepts(PageRequest.of(0, 50))).thenReturn(PageImpl(emptyList()))

        val outer = service.triggerOnce()

        assertEquals("already_running", inner?.get("skipped"))
        assertEquals(0, outer["judged"])
        assertEquals(0, outer["enqueued"])
        // 外层结束后 running 必须已在 finally 释放，否则后续手动触发永远让行
        val after = service.triggerOnce()
        assertEquals(null, after["skipped"])
    }

    @Test
    fun `软删的已评分判定行重评后复活`() {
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
        val meta = meta(gid = 4400010, pages = 100, favorites = 10, rating = 4.0f, metaLevel = "detail").apply {
            subscriptionId = 3
            token = "tok"
            title = "中文画集"
        }
        `when`(metaRepository.findPendingJudgment(PageRequest.of(0, 100)))
            .thenReturn(PageImpl(listOf(meta)))
        `when`(ruleRepository.findById(3L)).thenReturn(Optional.of(rule))
        val deletedRow = TriageDecisionEntity().apply {
            gid = 4400010
            subscriptionId = 3
            source = "judgment"
            verdict = "REJECT"
            score = 0.2f
            actedOn = null
            deleted = true
        }
        `when`(triageRepository.findByGid(4400010)).thenReturn(deletedRow)
        `when`(triageRepository.findQueuedAccepts(PageRequest.of(0, 50)))
            .thenReturn(PageImpl(emptyList()))

        val result = service.triggerOnce()

        assertEquals(1, result["judged"])
        // 软删行被复活并覆写为新判定（而不是只补 score 留在软删态每轮空转）
        assertEquals(false, deletedRow.deleted)
        assertEquals("judgment", deletedRow.source)
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT.name, deletedRow.verdict)
        verify(triageRepository).save(deletedRow)
    }

    @Test
    fun `已入队未软删的行只补 score 不回改判定`() {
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
        val meta = meta(gid = 4400011, pages = 50, favorites = 5, rating = 3.0f, metaLevel = "detail").apply {
            subscriptionId = 3
            token = "tok"
            title = "中文画集"
        }
        `when`(metaRepository.findPendingJudgment(PageRequest.of(0, 100)))
            .thenReturn(PageImpl(listOf(meta)))
        `when`(ruleRepository.findById(3L)).thenReturn(Optional.of(rule))
        val actedRow = TriageDecisionEntity().apply {
            gid = 4400011
            subscriptionId = 3
            source = "rule"
            verdict = "REJECT"
            score = 0.1f
            actedOn = 42L
            deleted = false
        }
        `when`(triageRepository.findByGid(4400011)).thenReturn(actedRow)
        `when`(triageRepository.findQueuedAccepts(PageRequest.of(0, 50)))
            .thenReturn(PageImpl(emptyList()))

        val result = service.triggerOnce()

        assertEquals(1, result["judged"])
        assertEquals(service.scoreOf(meta), actedRow.score)
        assertEquals("REJECT", actedRow.verdict)
        assertEquals(42L, actedRow.actedOn)
        verify(triageRepository).save(actedRow)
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
