package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.Mockito.`when`
import org.springframework.context.ApplicationEventPublisher

/**
 * P0-2 启动恢复限量 + P2-1 失败日志聚合（DownloadService 部分）测试。
 *
 * - 恢复限量：孤儿行超过 RECOVERY_BATCH_LIMIT 时只有排序后前 N 行被 startDownload，
 *   超出的行保持原态；排序键 =「同优先级层 → 剩余页数(total-done)升序 → gid 升序」，
 *   与仓库返回顺序无关。风格参照 DownloadServiceTest：直构 + spy 打桩 startDownload。
 * - 聚合器：DownloadAnomalyAggregator 是文件级纯逻辑类（注入时钟），直接测
 *   「窗口内首次全量 + 重复只计数 + flush 一条汇总并清零计数 + 5 分钟静默过期移除」。
 */
class DownloadServiceRecoveryBatchTest {

    @TempDir
    lateinit var tempDir: java.io.File

    private lateinit var downloadRepository: DownloadInfoRepository
    private lateinit var labelRepository: DownloadLabelRepository
    private lateinit var availability: EhAvailabilityService
    private lateinit var downloadDirIndex: DownloadDirIndex
    private lateinit var historyRepository: com.hippo.anotherviewer.web.repository.HistoryInfoRepository
    private lateinit var service: DownloadService
    private lateinit var config: SiteCoreConfigProperties

    @BeforeEach
    fun setUp() {
        downloadRepository = mock(DownloadInfoRepository::class.java)
        labelRepository = mock(DownloadLabelRepository::class.java)
        availability = mock(EhAvailabilityService::class.java)
        downloadDirIndex = mock(DownloadDirIndex::class.java)
        historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java)
        // download.path 指到临时目录，不污染模块 CWD（同 DownloadServiceTest）。
        config = SiteCoreConfigProperties().apply {
            dataDir = tempDir.absolutePath
            download.path = java.io.File(tempDir, "downloads").absolutePath
        }
        service = DownloadService(
            downloadRepository,
            labelRepository,
            config,
            mock(ApplicationEventPublisher::class.java),
            mock(ImageCacheService::class.java),
            mock(SiteSessionManager::class.java),
            mock(GalleryLookupService::class.java),
            mock(ServerConfigService::class.java),
            availability,
            downloadDirIndex,
            historyRepository,
            stubProvider("test-user"),
        )
    }

    private fun stubProvider(name: String): com.hippo.anotherviewer.web.config.CurrentUsernameProvider =
        mock(com.hippo.anotherviewer.web.config.CurrentUsernameProvider::class.java)
            .apply { `when`(currentUsername()).thenReturn(name) }

    private fun orphan(
        id: Long,
        gid: Long,
        state: Int,
        total: Int = 0,
        done: Int = 0,
        error: String? = null,
    ) = DownloadInfoEntity().apply {
        this.id = id
        this.gid = gid
        this.state = state
        this.total = total
        this.done = done
        this.error = error
    }

    /** spy：记录 startDownload 收到的 id 顺序，恒返回「入队成功」（不触真实队列/库）。 */
    private fun spyRecordingStarts(startedIds: MutableList<Long>): DownloadService {
        val spied = spy(service)
        doAnswer { inv ->
            startedIds.add(inv.getArgument<Long>(0))
            true
        }.`when`(spied).startDownload(org.mockito.ArgumentMatchers.anyLong())
        return spied
    }

    // ── P0-2：启动恢复限量 ──

    @Test
    fun `recovery starts at most RECOVERY_BATCH_LIMIT rows and leaves the rest untouched`() {
        // 600 条 state=1 孤儿行，剩余页数（total-done）=gid，排序顺序完全确定。
        val rows = (1..600).map { i -> orphan(i.toLong(), i.toLong(), state = 1, total = i) }
        `when`(downloadRepository.findByStateAndDeletedFalse(1)).thenReturn(rows)
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())
        val startedIds = mutableListOf<Long>()
        val spied = spyRecordingStarts(startedIds)

        val resumed = spied.recoverOrphanedDownloads()

        assertEquals(500, DownloadService.RECOVERY_BATCH_LIMIT)
        assertEquals(DownloadService.RECOVERY_BATCH_LIMIT, resumed)
        // 剩余页数升序（=gid 升序）：恰好前 500 行被启动，501..600 行不入队。
        assertEquals((1L..500L).toList(), startedIds)
        // 超出行保持原态：state 仍是 1（不修改、不入队）。
        assertEquals(1, rows[599].state)
    }

    @Test
    fun `recovery orders by priority tier then remaining pages asc then gid asc`() {
        val resumeRow = orphan(1L, 100L, state = 1, total = 100, done = 5)
        val pageCountRow = orphan(4L, 9L, state = 4, error = "Failed to fetch page count for gallery 9")
        val newSmallGid = orphan(5L, 10L, state = 1, total = 5)
        val newBigGid = orphan(3L, 50L, state = 1, total = 5)
        val newMorePages = orphan(2L, 200L, state = 1, total = 10)
        // 仓库返回乱序：证明排序键与输入顺序无关。
        `when`(downloadRepository.findByStateAndDeletedFalse(1))
            .thenReturn(listOf(newMorePages, newSmallGid, resumeRow, newBigGid))
        `when`(downloadRepository.findByStateAndDeletedFalse(2)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(emptyList())
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(listOf(pageCountRow))
        val startedIds = mutableListOf<Long>()
        val spied = spyRecordingStarts(startedIds)

        val resumed = spied.recoverOrphanedDownloads()

        assertEquals(5, resumed)
        // RESUME 层（done>0）在前；NEW 层内：剩余 0（抓页数行）→ 剩余 5 且 gid 10 先于 gid 50 → 剩余 10。
        assertEquals(listOf(1L, 4L, 5L, 3L, 2L), startedIds)
    }

    // ── P2-1：失败日志聚合器（纯逻辑、注入时钟） ──

    @Test
    fun `aggregator emits first occurrence in full then one summary per flush and clears counts`() {
        var now = 1_000_000L
        val agg = DownloadAnomalyAggregator { now }
        // 窗口内首次出现：返回 true，调用方原样打印原始日志。
        assertTrue(agg.report("gid=4382450", DownloadAnomalyAggregator.FORM_IMAGE_URL, 258))
        // 窗口内后续出现：只计数不打印。
        assertFalse(agg.report("gid=4382450", DownloadAnomalyAggregator.FORM_IMAGE_URL, 259))
        assertFalse(agg.report("gid=4382450", DownloadAnomalyAggregator.FORM_IMAGE_URL, 269))
        // 不同 key 相互独立：它的首次出现同样全量打印。
        assertTrue(agg.report("gid=6055", DownloadAnomalyAggregator.FORM_PAGE_COUNT))

        val summaries = agg.flush()
        assertEquals(2, summaries.size)
        assertTrue(summaries.any {
            it.contains("gid=4382450") && it.contains("页 258-269") &&
                it.contains("形态=fetchImageUrl") && it.contains("累计 3 条")
        })
        // 画廊级失败无页码：页范围显示 "-"。
        assertTrue(summaries.any {
            it.contains("gid=6055") && it.contains("页 -") &&
                it.contains("形态=fetchPageCount") && it.contains("累计 1 条")
        })
        // 再次刷新：计数已清零 → 无汇总。
        assertTrue(agg.flush().isEmpty())
    }

    @Test
    fun `aggregator starts a new window after five minutes`() {
        var now = 0L
        val agg = DownloadAnomalyAggregator { now }
        assertTrue(agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 7))
        assertFalse(agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 8))
        now += 4 * 60_000L
        // 距首次出现仍在 5 分钟窗口内：继续抑制。
        assertFalse(agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 9))
        now += 60_000L
        // 窗口跨过 5 分钟：新窗口首条重新全量打印。
        assertTrue(agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 10))
        assertFalse(agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 11))
    }

    @Test
    fun `aggregator expires keys silent for five minutes on flush`() {
        var now = 0L
        val agg = DownloadAnomalyAggregator { now }
        agg.report("gid=1", DownloadAnomalyAggregator.FORM_IMAGE_URL, 7)
        agg.report("gid=2", DownloadAnomalyAggregator.FORM_PAGE_COUNT)
        assertEquals(2, agg.keyCount())
        now += 4 * 60_000L
        // gid=2 窗口内仍有新失败（被抑制）；gid=1 开始静默。
        assertFalse(agg.report("gid=2", DownloadAnomalyAggregator.FORM_PAGE_COUNT))
        now += 60_000L + 1_000L
        // gid=1 静默 5min+（过期移除）；gid=2 lastSeen 仍在 5min 内（保留并汇总，累计 2 条）。
        val summaries = agg.flush()
        assertEquals(1, summaries.size)
        assertTrue(summaries[0].contains("gid=2"))
        assertTrue(summaries[0].contains("累计 2 条"))
        assertEquals(1, agg.keyCount())
    }
}
