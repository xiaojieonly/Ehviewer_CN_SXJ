package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.config.ApiErrorEnvelope
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.CandidateDto
import com.hippo.anotherviewer.web.dto.CandidateListResponse
import com.hippo.anotherviewer.web.dto.TriageDecideRequest
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SyncClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
 * [TriageController.inbox] 的 state 解析矩阵 + [TriageController.decide] 人工改判。
 *
 * 2026-12-05 线上事故：`state=all`（以及缺省值）返回 400 STATE_INVALID。
 * 根因是 [String.toVerdictFilter] 用 `String?` 承载两种相反语义——`null`
 * 既表示 all 也表示非法值，`?: BAD_REQUEST` 于是把 all 也判成非法。
 * 这里把矩阵钉死：all/accept/reject 别名/大小写/空白 + 非法值。
 *
 * 2026-12-12：内置 LLM 甄别废弃，`/run`、`/test` 端点与 triage 包一起移除；
 * 本测试只覆盖保留的 inbox / decide 两端点（下方另有端点已移除的反射断言）。
 */
class TriageControllerTest {

    private lateinit var repository: TriageDecisionRepository
    private lateinit var usernameProvider: CurrentUsernameProvider
    private lateinit var syncClock: SyncClock
    private lateinit var controller: TriageController
    private val pageables = mutableListOf<Pageable>()
    private val verdicts = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        repository = mock(TriageDecisionRepository::class.java)
        usernameProvider = mock(CurrentUsernameProvider::class.java)
        syncClock = mock(SyncClock::class.java)
        controller = TriageController(
            triageRepository = repository,
            usernameProvider = usernameProvider,
            serverConfig = mock(ServerConfigService::class.java),
            syncClock = syncClock,
        )
        pageables.clear()
        verdicts.clear()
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

    // ── inbox ──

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

    // ── decide ──

    @Test
    @DisplayName("decide 覆盖 verdict/rationale/source=manual 并保存")
    fun decideOverwritesRow() {
        val entity = TriageDecisionEntity().apply {
            gid = 123
            source = "rule"
            verdict = "PENDING"
            rationale = "规则命中"
            confidence = 0.5f
            actedOn = 42
        }
        `when`(repository.findByGid(123L)).thenReturn(entity)

        val response = controller.decide(123L, TriageDecideRequest(verdict = "ACCEPT", reason = "人工确认"))
        val body = response.body as CandidateDto

        assertEquals(HttpStatus.OK, response.statusCode)
        assertEquals("manual", body.source)
        assertEquals("ACCEPT", body.verdict)
        assertEquals("人工确认", body.rationale)
        assertEquals(1f, body.confidence)
        // 人工改判只记信号，不自动触发下载。
        assertNull(body.actedOn)
        verify(repository).save(entity)
    }

    @Test
    @DisplayName("decide 对不存在的候选返回 404 CANDIDATE_NOT_FOUND，且不写库")
    fun decideMissingIsNotFound() {
        `when`(repository.findByGid(999L)).thenReturn(null)

        val response = controller.decide(999L, TriageDecideRequest(verdict = "REJECT"))

        assertEquals(HttpStatus.NOT_FOUND, response.statusCode)
        assertEquals("CANDIDATE_NOT_FOUND", (response.body as ApiErrorEnvelope).error.code)
        verify(repository, never()).save(any())
    }

    @Test
    @DisplayName("decide 对已删除候选返回 400 CANDIDATE_DELETED，且不写库")
    fun decideDeletedIsBadRequest() {
        `when`(repository.findByGid(7L)).thenReturn(TriageDecisionEntity().apply {
            gid = 7
            deleted = true
        })

        val response = controller.decide(7L, TriageDecideRequest(verdict = "REJECT"))

        assertEquals(HttpStatus.BAD_REQUEST, response.statusCode)
        assertEquals("CANDIDATE_DELETED", (response.body as ApiErrorEnvelope).error.code)
        verify(repository, never()).save(any())
    }

    @Test
    @DisplayName("decide 缺少修改理由时 rationale 置空、REJECT 置信度归零")
    fun decideRejectClearsRationale() {
        val entity = TriageDecisionEntity().apply {
            gid = 55
            rationale = "旧理由"
            verdict = "ACCEPT"
            confidence = 1f
        }
        `when`(repository.findByGid(55L)).thenReturn(entity)

        val body = controller.decide(55L, TriageDecideRequest(verdict = "REJECT")).body as CandidateDto

        assertEquals("REJECT", body.verdict)
        assertNull(body.rationale)
        assertEquals(0f, body.confidence)
    }

    // ── 已移除的 LLM 端点 ──

    @Test
    @DisplayName("/run 与 /test 端点已随内置 LLM 甄别一并移除")
    fun llmEndpointsAreGone() {
        val methodNames = TriageController::class.java.declaredMethods.map { it.name }
        assertFalse(methodNames.contains("run"), "TriageController.run 应已删除")
        assertFalse(methodNames.contains("test"), "TriageController.test 应已删除")
    }

    private fun <T> any(): T = com.hippo.anotherviewer.web.any()
}
