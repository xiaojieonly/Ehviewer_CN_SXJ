package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.config.ApiErrorEnvelope
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.CandidateListResponse
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SyncClock
import com.hippo.anotherviewer.web.triage.LlmClient
import com.hippo.anotherviewer.web.triage.TriageScheduler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus

/**
 * [TriageController.inbox] 的 state 解析矩阵。
 *
 * 2026-12-05 线上事故：`state=all`（以及缺省值）返回 400 STATE_INVALID。
 * 根因是 [String.toVerdictFilter] 用 `String?` 承载两种相反语义——`null`
 * 既表示 all 也表示非法值，`?: BAD_REQUEST` 于是把 all 也判成非法。
 * 这里把矩阵钉死：all/accept/reject 别名/大小写/空白 + 非法值。
 */
class TriageControllerTest {

    private lateinit var repository: TriageDecisionRepository
    private lateinit var controller: TriageController
    private val pageables = mutableListOf<Pageable>()
    private val verdicts = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        repository = mock(TriageDecisionRepository::class.java)
        controller = TriageController(
            triageRepository = repository,
            scheduler = mock(TriageScheduler::class.java),
            llmClient = mock(LlmClient::class.java),
            usernameProvider = mock(CurrentUsernameProvider::class.java),
            serverConfig = mock(ServerConfigService::class.java),
            syncClock = mock(SyncClock::class.java),
        )
        pageables.clear()
        `when`(
            repository.findByUsernameAndDeletedFalseOrderByCreatedAtDesc(any(), any()),
        ).thenAnswer { inv ->
            pageables += inv.getArgument<Pageable>(1)
            PageImpl<TriageDecisionEntity>(emptyList())
        }
        `when`(
            repository.findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(any(), any(), any()),
        ).thenAnswer { inv ->
            pageables += inv.getArgument<Pageable>(2)
            verdicts += inv.getArgument<String>(1)
            PageImpl<TriageDecisionEntity>(emptyList())
        }
    }

    private fun inbox(state: String) = controller.inbox(state, 0, 100)

    @Test
    @DisplayName("state=all 走无 verdict 查询（不再 400）")
    fun allHitsUnfilteredQuery() {
        val response = inbox("all")

        assertEquals(HttpStatus.OK, response.statusCode)
        verify(repository).findByUsernameAndDeletedFalseOrderByCreatedAtDesc(any(), any())
        verify(repository, never())
            .findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(any(), any(), any())
    }

    @Test
    @DisplayName("缺省/空串 state 按 all 处理")
    fun blankBehavesLikeAll() {
        val response = inbox("  ")

        assertEquals(HttpStatus.OK, response.statusCode)
        verify(repository).findByUsernameAndDeletedFalseOrderByCreatedAtDesc(any(), any())
    }

    @Test
    @DisplayName("合法状态命中带 verdict 查询，大小写/空白/accept-reject 别名均接受")
    fun validStatesMapToVerdict() {
        listOf(
            "pending" to "PENDING",
            " Pending " to "PENDING",
            "accepted" to "ACCEPT",
            "accept" to "ACCEPT",
            "ACCEPTED" to "ACCEPT",
            "rejected" to "REJECT",
            "reject" to "REJECT",
            "skip" to "SKIP",
        ).forEach { (input, verdict) ->
            val before = pageables.size
            val response = inbox(input)

            assertEquals(HttpStatus.OK, response.statusCode, "state=$input 应被接受")
            assertEquals(verdict, verdicts[verdicts.size - 1], "state=$input 应映射到 $verdict")
            assertTrue(pageables.size > before)
        }
    }

    @Test
    @DisplayName("非法 state 返回 400 STATE_INVALID，且不触库")
    fun invalidStateIsBadRequest() {
        val response = inbox("nonsense")

        assertEquals(HttpStatus.BAD_REQUEST, response.statusCode)
        assertEquals("STATE_INVALID", (response.body as ApiErrorEnvelope).error.code)
        assertTrue(pageables.isEmpty())
    }

    @Test
    @DisplayName("offset 归零、limit 夹到 1..500")
    fun paginationIsClamped() {
        controller.inbox("all", -3, 9_999)
        val high = pageables.single()
        assertEquals(0, high.offset)
        assertEquals(500, high.pageSize)

        pageables.clear()
        controller.inbox("all", 40, 20)
        val normal = pageables.single()
        // PageRequest.page 不做 offset 归一化，做除法：offset=40/limit=20 → page=2。
        // 口径与 SubscriptionController./candidates（同一张表、同一分页）一致。
        assertEquals(40, normal.offset)
        assertEquals(20, normal.pageSize)
        assertEquals(2, normal.pageNumber)

        pageables.clear()
        controller.inbox("all", 0, 0)
        assertEquals(1, pageables.single().pageSize)
    }

    @Test
    @DisplayName("空页仍返回 total=0 的成功信封")
    fun emptyPageIsWellFormed() {
        val body = inbox("all").body as CandidateListResponse

        assertEquals(0, body.total)
        assertTrue(body.data.isEmpty())
        assertTrue(body.success)
    }

    private fun <T> any(): T = com.hippo.anotherviewer.web.any()

    private fun <T> eq(value: T): T = com.hippo.anotherviewer.web.eq(value)
}
