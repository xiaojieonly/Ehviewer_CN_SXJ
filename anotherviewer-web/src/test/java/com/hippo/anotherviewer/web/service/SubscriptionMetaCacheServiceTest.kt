package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.DownloadAddRequest
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable

/**
 * P0（2026-12-12）：离线批筛单条失败隔离的回归测试。
 *
 * 线上故障：`evaluatePending` 原本只把 `startDownload` 包在 runCatching 里，
 * `addDownload` / `recordDecision` 抛错会冒泡出逐条循环，把整批离线批筛打成
 * 500——同批里尚未处理的条目全部丢失，而坏条目在 triage_decision 没有行，
 * 下一批仍会从它开始再炸一次。修复后逐条兜底：坏条目 log.warn（ruleId/gid/
 * 异常消息）后继续下一条，成功路径语义不变。
 */
class SubscriptionMetaCacheServiceTest {

    private val metaRepository = mock(SubscriptionMetaRepository::class.java)
    private val triageRepository = mock(TriageDecisionRepository::class.java)
    private val downloadInfoRepository = mock(DownloadInfoRepository::class.java)
    private val downloadService = mock(DownloadService::class.java)

    private val service = SubscriptionMetaCacheService(
        metaRepository = metaRepository,
        triageRepository = triageRepository,
        downloadInfoRepository = downloadInfoRepository,
        downloadService = downloadService,
        ruleEngine = SubscriptionRuleEngine(),
        usernameProvider = CurrentUsernameProvider(),
    )

    /** 无谓词参数的规则：空 [SubscriptionRuleParams] 对任何候选都判 ACCEPT。 */
    private fun rule() = SubscriptionRuleEntity().apply {
        id = 11L
        name = "rule-11"
        label = 3
    }

    private fun meta(gid: Long) = SubscriptionMetaEntity().apply {
        this.gid = gid
        token = "tok$gid"
        title = "Gallery $gid"
        firstSeenAt = 1_000L
        lastSeenAt = 1_000L
    }

    /**
     * 待筛队列替身：批筛首页（pageSize = batchSize）返回 [rows]；`remaining`
     * 统计用的 size=1 查询返回空页。批量固定 3，首页即处理完，循环自然退出。
     */
    private fun stubPending(rows: List<SubscriptionMetaEntity>) {
        `when`(metaRepository.findPendingEvaluation(anyLong(), any(Pageable::class.java))).thenAnswer { inv ->
            val pageable = inv.getArgument<Pageable>(1)
            if (pageable.pageSize <= 1) {
                PageImpl(emptyList<SubscriptionMetaEntity>(), pageable, 0L)
            } else {
                PageImpl(rows, pageable, rows.size.toLong())
            }
        }
    }

    /** 下载 / 判定两侧的最小可用替身（成功路径默认全通过）。 */
    private fun stubDownloadSide() {
        `when`(downloadInfoRepository.findAllByGid(anyLong())).thenReturn(emptyList())
        `when`(downloadInfoRepository.findByGid(anyLong())).thenAnswer { inv ->
            val gid = inv.getArgument<Long>(0)
            DownloadInfoEntity().apply {
                id = gid
                this.gid = gid
                token = "tok$gid"
                title = "Gallery $gid"
            }
        }
        `when`(triageRepository.findByGid(anyLong())).thenReturn(null)
        `when`(triageRepository.save(any(TriageDecisionEntity::class.java))).thenAnswer { it.getArgument(0) }
        `when`(downloadService.startDownload(anyLong())).thenReturn(true)
    }

    @Test
    fun `evaluatePending isolates addDownload failure and keeps processing the rest`() {
        stubPending(listOf(meta(1L), meta(2L), meta(3L)))
        stubDownloadSide()
        // 中间那条（gid=2）在 addDownload 抛错：整批不得中断。
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenAnswer { inv ->
            val request = inv.getArgument<DownloadAddRequest>(0)
            if (request.gid == 2L) throw IllegalStateException("addDownload boom")
            true
        }

        val result = service.evaluatePending(rule(), SubscriptionRuleParams(), batchSize = 3)

        // 三条都检查过；失败条目之外的条目正常派发。
        assertEquals(3, result.examined)
        assertEquals(3, result.accepted)
        assertEquals(2, result.downloadsStarted)
        assertEquals(0, result.remaining)

        // 失败条目没有落 triage_decision 行（仍是 pending，下批重试），
        // 且位于它之后的 gid=3 仍被处理——证明失败只跳过当前条。
        val saved = ArgumentCaptor.forClass(TriageDecisionEntity::class.java)
        verify(triageRepository, times(2)).save(captureK(saved))
        assertEquals(setOf(1L, 3L), saved.allValues.map { it.gid }.toSet())
        // addDownload 抛错时根本走不到 startDownload。
        verify(downloadService, never()).startDownload(2L)
        verify(downloadService, times(2)).startDownload(anyLong())
    }

    @Test
    fun `evaluatePending isolates recordDecision failure and keeps processing the rest`() {
        stubPending(listOf(meta(1L), meta(2L), meta(3L)))
        stubDownloadSide()
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)
        // 中间那条判定行写入失败（例如唯一约束/锁冲突）：不得中断整批。
        `when`(triageRepository.save(any(TriageDecisionEntity::class.java))).thenAnswer { inv ->
            val decision = inv.getArgument<TriageDecisionEntity>(0)
            if (decision.gid == 2L) throw IllegalStateException("decision insert boom")
            decision
        }

        val result = service.evaluatePending(rule(), SubscriptionRuleParams(), batchSize = 3)

        assertEquals(3, result.examined)
        assertEquals(3, result.accepted)
        // 下载侧先于判定写入，失败条目也已派发；关键在于批次没有中断。
        assertEquals(3, result.downloadsStarted)
        // 三行都尝试过写判定（含失败的那行），失败之后的一条仍写入成功。
        verify(triageRepository, times(3)).save(any(TriageDecisionEntity::class.java))
    }

    // ── P2-6 同族：tryAutoDownload 元数据透传 ─────────────────────────────
    // 缓存行里已有的列表页元数据（titleJpn/category/posted/uploader/rating）
    // 建行时必须一并落进 DownloadAddRequest（口径模板：
    // SubscriptionBackfillServiceTest）。捕获用 captureK（returnsNotNull 契约）：
    // addDownload 是 Kotlin 非空参数方法，裸 captor.capture() 会在调用点被空检查
    // NPE。

    @Test
    fun `evaluatePending passes cached metadata into the download row`() {
        stubPending(listOf(
            meta(1L).apply {
                titleJpn = "日本語タイトル"
                thumb = "https://example.net/1.jpg"
                category = 2
                posted = "2024-05-01 12:00"
                uploader = "artist-x"
                rating = 4.5f
            },
        ))
        stubDownloadSide()
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)

        val result = service.evaluatePending(rule(), SubscriptionRuleParams(), batchSize = 3)

        assertEquals(1, result.accepted)
        assertEquals(1, result.downloadsStarted)
        val captor = ArgumentCaptor.forClass(DownloadAddRequest::class.java)
        verify(downloadService).addDownload(captureK<DownloadAddRequest>(captor))
        val request = captor.value
        // 既有字段原样（auto/label/token/title 回退逻辑不受 P2-6 影响）。
        assertEquals(1L, request.gid)
        assertEquals("tok1", request.token)
        assertEquals("Gallery 1", request.title)
        assertEquals("https://example.net/1.jpg", request.thumb)
        assertEquals(3, request.label)
        assertEquals(true, request.auto)
        // P2-6：缓存行元数据全部透传。
        assertEquals("日本語タイトル", request.titleJpn)
        assertEquals(2, request.category)
        assertEquals("2024-05-01 12:00", request.posted)
        assertEquals("artist-x", request.uploader)
        assertEquals(4.5f, request.rating)
    }

    @Test
    fun `evaluatePending treats blank metadata as unknown`() {
        stubPending(listOf(
            meta(2L).apply {
                titleJpn = "   "
                posted = ""
                uploader = "  "
                // category/rating 保持默认 0/0f——两侧共用的「未知」哨兵。
            },
        ))
        stubDownloadSide()
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)

        service.evaluatePending(rule(), SubscriptionRuleParams(), batchSize = 3)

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
    fun `evaluatePending truncates oversized metadata to column widths`() {
        stubPending(listOf(
            meta(3L).apply {
                titleJpn = "t".repeat(600)
                posted = "2024-05-01 12:00" + "p".repeat(100)
                uploader = "u".repeat(300)
            },
        ))
        stubDownloadSide()
        `when`(downloadService.addDownload(any(DownloadAddRequest::class.java))).thenReturn(true)

        service.evaluatePending(rule(), SubscriptionRuleParams(), batchSize = 3)

        val captor = ArgumentCaptor.forClass(DownloadAddRequest::class.java)
        verify(downloadService).addDownload(captureK<DownloadAddRequest>(captor))
        val request = captor.value
        // 截断上限对齐实体列宽（titleJpn 512 / posted 64 / uploader 256）。
        assertEquals(512, request.titleJpn?.length)
        assertEquals(64, request.posted?.length)
        assertEquals(256, request.uploader?.length)
    }
}
