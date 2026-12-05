package com.hippo.anotherviewer.web.feedback

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.eq
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SyncClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import com.hippo.anotherviewer.web.captureK
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/**
 * L1 转化率统计与降级判据（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2）。
 *
 * 锁四件事：零除保护、upsert 只自增不新增行、忽略窗口排除、降级双阈值。
 */
class FeedbackServiceTest {

    private lateinit var statRepository: RuleStatRepository
    private lateinit var triageRepository: TriageDecisionRepository
    private lateinit var ruleRepository: SubscriptionRuleRepository
    private lateinit var serverConfig: ServerConfigService
    private lateinit var service: FeedbackService

    @BeforeEach
    fun setUp() {
        statRepository = mock(RuleStatRepository::class.java)
        triageRepository = mock(TriageDecisionRepository::class.java)
        ruleRepository = mock(SubscriptionRuleRepository::class.java)
        serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getLong(eq(FeedbackService.KEY_FEEDBACK_IGNORE_DAYS), anyLong())).thenReturn(7L)
        service = FeedbackService(
            statRepository,
            triageRepository,
            ruleRepository,
            mock(CurrentUsernameProvider::class.java),
            serverConfig,
            SyncClock(),
        )
    }

    // ── 转化率数学 ──

    @Test
    fun `conversion rate is acted over accepted and guards divide by zero`() {
        val rule = rule(1L)
        `when`(ruleRepository.findByDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any()))
            .thenReturn(List(4) { accept(1L, 100L + it, actedOn = null, createdAt = 0L) })
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(
            listOf(stat(1L, 100L, FeedbackService.ACTION_DOWNLOADED), stat(1L, 101L, FeedbackService.ACTION_READ)),
        )

        val stats = service.stats().single()
        assertEquals(4, stats.acceptCount)
        assertEquals(2, stats.actedOnCount)
        assertEquals(0.5f, stats.conversionRate)
    }

    @Test
    fun `empty rule reports zero rate instead of NaN`() {
        `when`(ruleRepository.findByDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule(2L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any())).thenReturn(emptyList())
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        val stats = service.stats().single()
        assertEquals(0, stats.acceptCount)
        assertEquals(0f, stats.conversionRate)
    }

    @Test
    fun `actedOn alone counts as landed and other verdicts are ignored`() {
        `when`(ruleRepository.findByDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule(3L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any())).thenReturn(
            listOf(
                accept(3L, 1L, actedOn = 9L, createdAt = 0L),
                decision(3L, 2L, verdict = "REJECT", createdAt = 0L),
                decision(3L, 3L, verdict = "PENDING", createdAt = 0L),
            ),
        )
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        val stats = service.stats().single()
        assertEquals(1, stats.acceptCount)
        assertEquals(1, stats.actedOnCount)
        assertEquals(1f, stats.conversionRate)
    }

    // ── 忽略窗口 ──

    @Test
    fun `only accepts older than the ignore window count as ignored`() {
        val now = System.currentTimeMillis()
        val old = now - 10L * 86_400_000L
        val fresh = now - 1L * 86_400_000L
        `when`(ruleRepository.findByDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule(4L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any())).thenReturn(
            listOf(accept(4L, 1L, actedOn = null, createdAt = old), accept(4L, 2L, actedOn = null, createdAt = fresh)),
        )
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        val stats = service.stats().single()
        assertEquals(1, stats.ignoredCount, "只有过期未落地的那条算忽略")
        assertEquals(0f, stats.conversionRate)
    }

    @Test
    fun `walking a fresh candidate keeps it out of the ignored bucket`() {
        val old = System.currentTimeMillis() - 30L * 86_400_000L
        `when`(ruleRepository.findByDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule(5L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any()))
            .thenReturn(listOf(accept(5L, 1L, actedOn = null, createdAt = old)))
        `when`(statRepository.findByRuleIdIn(any()))
            .thenReturn(listOf(stat(5L, 1L, FeedbackService.ACTION_BOOKMARKED)))

        val stats = service.stats().single()
        assertEquals(0, stats.ignoredCount)
        assertEquals(1, stats.actedOnCount)
    }

    // ── upsert ──

    @Test
    fun `recording the same tuple increments the existing row`() {
        `when`(triageRepository.findByGid(7L)).thenReturn(decision(9L, 7L, verdict = "ACCEPT", createdAt = 0L))
        val existing = stat(9L, 7L, FeedbackService.ACTION_DOWNLOADED)
        `when`(statRepository.findByRuleIdAndGidAndActionType(9L, 7L, FeedbackService.ACTION_DOWNLOADED))
            .thenReturn(existing)

        service.recordUserAction(7L, FeedbackService.ACTION_DOWNLOADED)

        assertEquals(2, existing.count, "重复行为只自增")
        assertTrue(existing.lastSeenAt > 0)
        verify(statRepository).save(eq(existing))
    }

    @Test
    fun `manual action without a decision row still records with null rule`() {
        `when`(triageRepository.findByGid(8L)).thenReturn(null)
        `when`(statRepository.findByRuleIdIsNullAndGidAndActionType(8L, FeedbackService.ACTION_DOWNLOADED))
            .thenReturn(null)

        service.recordUserAction(8L, FeedbackService.ACTION_DOWNLOADED)

        verify(statRepository).save(any<RuleStatEntity>())
        verify(statRepository, never()).findByRuleIdAndGidAndActionType(anyLong(), anyLong(), any())
    }

    @Test
    fun `recordOutcome maps to READ and IGNORED`() {
        `when`(triageRepository.findByGid(11L)).thenReturn(null)
        service.recordOutcome(11L, userActed = true)
        service.recordOutcome(11L, userActed = false)

        val captor = ArgumentCaptor.forClass(RuleStatEntity::class.java)
        verify(statRepository, org.mockito.Mockito.times(2)).save(captureK(captor))
        assertEquals(
            listOf(FeedbackService.ACTION_READ, FeedbackService.ACTION_IGNORED),
            captor.allValues.map { it.actionType },
        )
    }

    // ── 降级阈值 ──

    @Test
    fun `low conversion with enough samples suggests downgrade`() {
        `when`(ruleRepository.findById(6L)).thenReturn(java.util.Optional.of(rule(6L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any()))
            .thenReturn(List(FeedbackService.MIN_SAMPLES) { accept(6L, 200L + it, actedOn = null, createdAt = 0L) })
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        assertTrue(service.suggestDowngrade(6L))
    }

    @Test
    fun `low conversion with too few samples does not downgrade`() {
        `when`(ruleRepository.findById(7L)).thenReturn(java.util.Optional.of(rule(7L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any()))
            .thenReturn(List(FeedbackService.MIN_SAMPLES - 1) { accept(7L, 300L + it, actedOn = null, createdAt = 0L) })
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        assertFalse(service.suggestDowngrade(7L))
    }

    @Test
    fun `high conversion does not downgrade`() {
        `when`(ruleRepository.findById(8L)).thenReturn(java.util.Optional.of(rule(8L)))
        `when`(triageRepository.findBySubscriptionIdInAndDeletedFalse(any()))
            .thenReturn(List(FeedbackService.MIN_SAMPLES) { accept(8L, 400L + it, actedOn = 1L, createdAt = 0L) })
        `when`(statRepository.findByRuleIdIn(any())).thenReturn(emptyList())

        assertFalse(service.suggestDowngrade(8L))
    }

    // ── 夹具 ──

    private fun rule(id: Long) = SubscriptionRuleEntity().apply {
        this.id = id
        name = "rule-$id"
    }

    private fun decision(ruleId: Long, gid: Long, verdict: String, createdAt: Long) = TriageDecisionEntity().apply {
        this.gid = gid
        this.verdict = verdict
        this.subscriptionId = ruleId
        this.createdAt = createdAt
    }

    private fun accept(ruleId: Long, gid: Long, actedOn: Long?, createdAt: Long) =
        decision(ruleId, gid, "ACCEPT", createdAt).also { it.actedOn = actedOn }

    private fun stat(ruleId: Long, gid: Long, actionType: String) = RuleStatEntity().apply {
        this.ruleId = ruleId
        this.gid = gid
        this.actionType = actionType
        count = 1
    }
}
