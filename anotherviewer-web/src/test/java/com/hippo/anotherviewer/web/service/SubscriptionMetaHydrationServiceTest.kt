package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryDetail
import com.hippo.anotherviewer.client.data.GalleryTagGroup
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest

/**
 * 详情补全收集层（2026-12-13）：把列表级元数据逐条补成详情级，供离线筛选。
 *
 * 只测补全本身（字段合并 / 标签落库 / 失败计数 / DOWN 跳过），不改判定语义。
 * 桩调用一律用真实参数（不用 any()），避免 Kotlin 非空参数在 Mockito 下被
 * 注入 null 触发 NPE。
 */
class SubscriptionMetaHydrationServiceTest {

    private val metaRepository = mock(SubscriptionMetaRepository::class.java)
    private val lookupService = mock(GalleryLookupService::class.java)
    private val tagService = mock(GalleryTagService::class.java)
    private val availability = mock(EhAvailabilityService::class.java)
    private val serverConfig = mock(ServerConfigService::class.java)
    private val budget = mock(SubscriptionBudgetService::class.java)

    private val service = SubscriptionMetaHydrationService(
        metaRepository = metaRepository,
        lookupService = lookupService,
        tagService = tagService,
        availability = availability,
        serverConfig = serverConfig,
    )

    private fun row(gid: Long) = SubscriptionMetaEntity().apply {
        this.gid = gid
        token = "tok$gid"
        firstSeenAt = 100L
        lastSeenAt = 100L
        metaLevel = "list"
    }

    private fun group(name: String, tag: String) = GalleryTagGroup().apply {
        groupName = name
        addTag(tag)
    }

    private fun detail() = GalleryDetail().apply {
        size = "123.4 MB"
        favoriteCount = 7
        torrentCount = 2
        pages = 20
        rating = 4.5f
        language = "chinese"
        tags = arrayOf(group("language", "chinese"), group("female", "sole female"))
    }

    private fun stubConfig(batch: Long = 20L, maxAttempts: Long = 3L) {
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_DETAIL_BATCH_SIZE, 20L))
            .thenReturn(batch)
        `when`(serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_DETAIL_MAX_ATTEMPTS, 3L))
            .thenReturn(maxAttempts)
    }

    @Test
    fun `detail hydration merges fields, writes tags and marks detail`() {
        val row = row(1L)
        stubConfig()
        `when`(metaRepository.findPendingDetail(PageRequest.of(0, 20)))
            .thenReturn(PageImpl(listOf(row)))
        `when`(lookupService.fetchDetailFresh(1L, "tok1", false)).thenReturn(detail())
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(metaRepository.countByMetaLevel("list")).thenReturn(9L)

        assertEquals(1, service.hydrateOnce())

        assertEquals("detail", row.metaLevel)
        assertEquals("123.4 MB", row.size)
        assertEquals(7, row.favoriteCount ?: -1)
        assertEquals(2, row.torrentCount ?: -1)
        assertEquals(20, row.pages)
        assertEquals("language:chinese,female:sole female", row.simpleTags)
        verify(tagService).replaceTags(1L, listOf("language:chinese", "female:sole female"))
        verify(metaRepository).save(row)
    }

    @Test
    fun `failed hydration marks failed after attempts limit`() {
        val row = row(2L).apply { detailAttempts = 1 }
        stubConfig(maxAttempts = 2L)
        `when`(metaRepository.findPendingDetail(PageRequest.of(0, 20)))
            .thenReturn(PageImpl(listOf(row)))
        `when`(lookupService.fetchDetailFresh(2L, "tok2", false)).thenReturn(null)
        `when`(availability.isBlocked()).thenReturn(false)

        assertEquals(0, service.hydrateOnce())

        assertEquals("failed", row.metaLevel)
        assertEquals(2, row.detailAttempts ?: -1)
        verify(metaRepository).save(row)
    }

    @Test
    fun `eh down skips the whole round`() {
        `when`(availability.isBlocked()).thenReturn(true)

        assertEquals(0, service.hydrateOnce())

        verify(metaRepository, never()).findPendingDetail(PageRequest.of(0, 20))
    }

    private fun gatedService() = SubscriptionMetaHydrationService(
        metaRepository = metaRepository,
        lookupService = lookupService,
        tagService = tagService,
        availability = availability,
        serverConfig = serverConfig,
        budget = budget,
    )

    @Test
    fun `rate-limited cooldown skips the hydration round`() {
        val gated = gatedService()
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(budget.isRateLimited()).thenReturn(true)

        assertEquals(0, gated.hydrateOnce())

        verify(metaRepository, never()).findPendingDetail(PageRequest.of(0, 20))
    }

    @Test
    fun `hydration proceeds once the cooldown is over`() {
        val gated = gatedService()
        `when`(availability.isBlocked()).thenReturn(false)
        `when`(budget.isRateLimited()).thenReturn(false)
        stubConfig()
        `when`(metaRepository.findPendingDetail(PageRequest.of(0, 20)))
            .thenReturn(PageImpl(emptyList()))

        assertEquals(0, gated.hydrateOnce())

        verify(metaRepository).findPendingDetail(PageRequest.of(0, 20))
    }
}
