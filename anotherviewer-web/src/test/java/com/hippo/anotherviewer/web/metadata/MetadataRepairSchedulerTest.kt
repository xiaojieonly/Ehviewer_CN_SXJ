package com.hippo.anotherviewer.web.metadata

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.JobService
import com.hippo.anotherviewer.web.service.MetadataRepairService
import com.hippo.anotherviewer.web.service.ServerConfigService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

/**
 * [MetadataRepairScheduler] 的窗口口径 clamp（P2-10）。
 *
 * 写入口（PUT /settings）虽有 @Min(1)/@Max(365)，但 KV 可被直写脏值（如 99999）：
 * [MetadataRepairScheduler.effectiveCommentRefreshDays] 必须自己收敛到
 * 1..[MetadataRepairService.RETRY_DAYS_MAX]，与消费端
 * MetadataRepairService.commentsRetryBefore 的口径一致，脏值才进不了
 * commentOverview / 设置回显的统计口径。
 */
class MetadataRepairSchedulerTest {

    private lateinit var repairService: MetadataRepairService
    private lateinit var serverConfig: ServerConfigService
    private lateinit var scheduler: MetadataRepairScheduler

    @BeforeEach
    fun setUp() {
        repairService = mock(MetadataRepairService::class.java)
        serverConfig = mock(ServerConfigService::class.java)
        scheduler = MetadataRepairScheduler(
            repairService,
            serverConfig,
            mock(JobService::class.java),
            mock(EhAvailabilityService::class.java),
            60_000L,
        )
    }

    private fun stubRefreshDays(raw: Long) {
        `when`(serverConfig.getLong(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, MetadataRepairScheduler.DEFAULT_COMMENT_REFRESH_DAYS))
            .thenReturn(raw)
    }

    @Test
    fun `comment refresh days clamp a dirty KV value above the ceiling to 365`() {
        stubRefreshDays(99_999L)

        assertEquals(365L, scheduler.effectiveCommentRefreshDays())
    }

    @Test
    fun `comment refresh days clamp values below the floor up to 1`() {
        stubRefreshDays(0L)
        assertEquals(1L, scheduler.effectiveCommentRefreshDays())

        stubRefreshDays(-5L)
        assertEquals(1L, scheduler.effectiveCommentRefreshDays())
    }

    @Test
    fun `comment refresh days pass through in-range values untouched`() {
        stubRefreshDays(30L)

        assertEquals(30L, scheduler.effectiveCommentRefreshDays())
    }

    @Test
    fun `comment overview reports the clamped window instead of the raw KV value`() {
        stubRefreshDays(99_999L)
        `when`(repairService.countCommentCandidates(any(), anyLong())).thenReturn(3L)

        val overview = scheduler.commentOverview(MetadataRepairService.Scope.ALL)

        assertEquals(365L, overview["refreshDays"])
        assertEquals(3L, overview["due"])
    }
}