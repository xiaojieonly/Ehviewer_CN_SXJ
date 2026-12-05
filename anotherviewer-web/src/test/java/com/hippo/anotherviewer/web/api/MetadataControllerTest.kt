package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.config.GlobalExceptionHandler
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.MetadataRepairRequest
import com.hippo.anotherviewer.web.dto.MetadataRepairStatsDto
import com.hippo.anotherviewer.web.dto.MetadataStatusDto
import com.hippo.anotherviewer.web.metadata.MetadataRepairScheduler
import com.hippo.anotherviewer.web.service.MetadataRepairService
import com.hippo.anotherviewer.web.service.ServerConfigService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/** [MetadataController] 的契约锁：状态快照、dry-run 抽样、409 单活、400 校验。 */
class MetadataControllerTest {

    private lateinit var scheduler: MetadataRepairScheduler
    private lateinit var repairService: MetadataRepairService
    private lateinit var serverConfig: ServerConfigService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        scheduler = mock(MetadataRepairScheduler::class.java)
        repairService = mock(MetadataRepairService::class.java)
        serverConfig = mock(ServerConfigService::class.java)
        mockMvc = MockMvcBuilders
            .standaloneSetup(MetadataController(scheduler, repairService, serverConfig))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
    }

    @Test
    fun `status exposes settings, watermark and candidate counts`() {
        `when`(serverConfig.getLong(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, 7L)).thenReturn(3L)
        `when`(serverConfig.getLong(ServerConfigService.KEY_METADATA_LAST_SCAN, 0L)).thenReturn(1_700_000_000_000L)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_METADATA_ENABLED, false)).thenReturn(true)
        `when`(serverConfig.get(ServerConfigService.KEY_METADATA_LAST_RESULT)).thenReturn("查 12 条，补 3 条")
        `when`(scheduler.effectiveIntervalMinutes()).thenReturn(10080L)
        `when`(scheduler.effectiveCommentRefreshDays()).thenReturn(7L)
        `when`(scheduler.commentOverview(MetadataRepairService.Scope.ALL)).thenReturn(mapOf("refreshDays" to 7L, "due" to 3L))
        `when`(repairService.countCandidates(com.hippo.anotherviewer.web.eq(MetadataRepairService.Scope.DOWNLOADS), anyLong())).thenReturn(12L)
        `when`(repairService.countCandidates(com.hippo.anotherviewer.web.eq(MetadataRepairService.Scope.HISTORY), anyLong())).thenReturn(4L)

        mockMvc.perform(get("/api/v1/metadata/status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.intervalMinutes").value(10080))
            .andExpect(jsonPath("$.lookbackDays").value(3))
            .andExpect(jsonPath("$.lastScan").value(1_700_000_000_000L))
            .andExpect(jsonPath("$.lastResult").value("查 12 条，补 3 条"))
            .andExpect(jsonPath("$.running").value(false))
            .andExpect(jsonPath("$.downloadCandidates").value(12))
            .andExpect(jsonPath("$.historyCandidates").value(4))
            // 评论没有独立开关，只有自己的重抓窗口与到期量。
            .andExpect(jsonPath("$.commentRefreshDays").value(7))
            .andExpect(jsonPath("$.commentCandidates").value(3))
    }

    @Test
    fun `status clamps an out-of-range lookback and omits an unset watermark`() {
        `when`(serverConfig.getLong(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, 7L)).thenReturn(9999L)
        `when`(serverConfig.get(ServerConfigService.KEY_METADATA_LAST_RESULT)).thenReturn("")
        `when`(scheduler.effectiveCommentRefreshDays()).thenReturn(7L)
        `when`(scheduler.commentOverview(MetadataRepairService.Scope.ALL)).thenReturn(mapOf("refreshDays" to 7L, "due" to 0L))

        mockMvc.perform(get("/api/v1/metadata/status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.lookbackDays").value(365))
            .andExpect(jsonPath("$.lastScan").doesNotExist())
            .andExpect(jsonPath("$.lastResult").doesNotExist())
    }

    @Test
    fun `preview defaults to the all scope with a 100 row sample`() {
        val stats = MetadataRepairStatsDto(100, 7, mapOf("titleJpn" to 7), 0, 1, 0, 4, false, true)
        `when`(scheduler.preview(MetadataRepairService.Scope.ALL, null, 100)).thenReturn(stats)

        mockMvc.perform(get("/api/v1/metadata/preview"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.rowsExamined").value(100))
            .andExpect(jsonPath("$.rowsChanged").value(7))
            .andExpect(jsonPath("$.dryRun").value(true))

        verify(scheduler).preview(MetadataRepairService.Scope.ALL, null, 100)
    }

    @Test
    fun `preview forwards scope, window and sample size`() {
        val stats = MetadataRepairStatsDto(5, 0, emptyMap(), 0, 0, 0, 1, false, true)
        `when`(scheduler.preview(MetadataRepairService.Scope.HISTORY, 3, 500)).thenReturn(stats)

        mockMvc.perform(
            get("/api/v1/metadata/preview")
                .param("scope", "history")
                .param("sinceDays", "3")
                .param("limit", "500"),
        ).andExpect(status().isOk)
    }

    @Test
    fun `preview clamps the sample size into 1 until 1000`() {
        `when`(scheduler.preview(MetadataRepairService.Scope.ALL, null, 1000))
            .thenReturn(MetadataRepairStatsDto(0, 0, emptyMap(), 0, 0, 0, 0, false, true))
        mockMvc.perform(get("/api/v1/metadata/preview").param("limit", "99999"))
            .andExpect(status().isOk)

        `when`(scheduler.preview(MetadataRepairService.Scope.ALL, null, 1))
            .thenReturn(MetadataRepairStatsDto(0, 0, emptyMap(), 0, 0, 0, 0, false, true))
        mockMvc.perform(get("/api/v1/metadata/preview").param("limit", "0"))
            .andExpect(status().isOk)

        verify(scheduler, never()).preview(MetadataRepairService.Scope.ALL, null, 99999)
    }

    @Test
    fun `preview with a blank scope yields 400 SCOPE_INVALID`() {
        mockMvc.perform(get("/api/v1/metadata/preview").param("scope", "nope"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("SCOPE_INVALID"))
    }

    @Test
    fun `repair accepts the request and returns 202 with the job id`() {
        `when`(scheduler.runNow(MetadataRepairRequest(scope = "downloads", sinceDays = 3, dryRun = false, limit = 50)))
            .thenReturn(JobSubmitResponse("job-abc12345", com.hippo.anotherviewer.web.dto.JobState.PENDING))

        mockMvc.perform(
            post("/api/v1/metadata/repair")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"scope":"downloads","sinceDays":3,"dryRun":false,"limit":50}"""),
        )
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.jobId").value("job-abc12345"))
    }

    @Test
    fun `repair with an unknown scope yields 400 SCOPE_INVALID`() {
        `when`(scheduler.runNow(MetadataRepairRequest(scope = "nope")))
            .thenThrow(IllegalArgumentException("scope 非法"))

        mockMvc.perform(
            post("/api/v1/metadata/repair")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"scope":"nope"}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("SCOPE_INVALID"))
    }

    @Test
    fun `a second repair while one runs yields 409 METADATA_REPAIR_RUNNING`() {
        `when`(scheduler.runNow(MetadataRepairRequest()))
            .thenThrow(IllegalStateException("已有巡检任务进行中"))

        mockMvc.perform(
            post("/api/v1/metadata/repair")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("METADATA_REPAIR_RUNNING"))
    }

    @Test
    fun `out-of-range request fields yield 400 VALIDATION_ERROR`() {
        mockMvc.perform(
            post("/api/v1/metadata/repair")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sinceDays":99999,"limit":-1}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))

        verifyNoInteractions(scheduler)
    }
}


