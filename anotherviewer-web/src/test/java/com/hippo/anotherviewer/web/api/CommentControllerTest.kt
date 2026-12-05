package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.GlobalExceptionHandler
import com.hippo.anotherviewer.web.dto.CommentItem
import com.hippo.anotherviewer.web.dto.JobState
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.service.CommentCaptureService
import com.hippo.anotherviewer.web.service.CommentFetchService
import com.hippo.anotherviewer.web.service.CommentService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class CommentControllerTest {

    private lateinit var commentService: CommentService
    private lateinit var fetchService: CommentFetchService
    private lateinit var captureService: CommentCaptureService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        commentService = mock(CommentService::class.java)
        fetchService = mock(CommentFetchService::class.java)
        captureService = mock(CommentCaptureService::class.java)
        mockMvc = MockMvcBuilders
            .standaloneSetup(CommentController(commentService, fetchService, captureService))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
    }

    private fun principal(name: String): RequestPostProcessor = RequestPostProcessor { request ->
        request.userPrincipal = UsernamePasswordAuthenticationToken(
            name, null, listOf(SimpleGrantedAuthority("ROLE_USER"))
        )
        request
    }

    @Test
    fun `post forwards gid comment and authenticated uploader`() {
        `when`(commentService.postComment(123L, "alice", "nice")).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .with(principal("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"nice"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
        verify(commentService).postComment(123L, "alice", "nice")
    }

    @Test
    fun `post persists the comment into the store`() {
        `when`(commentService.postComment(123L, "alice", "nice")).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .with(principal("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"nice"}""")
        ).andExpect(status().isOk)

        verify(fetchService).appendLocal(123L, "alice", "nice")
    }

    @Test
    fun `post does not persist when the in-memory board rejects`() {
        `when`(commentService.postComment(123L, "alice", "nice")).thenReturn(false)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .with(principal("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"nice"}""")
        ).andExpect(status().isOk)

        verify(fetchService, never()).appendLocal(anyLong(), any(), any())
    }

    @Test
    fun `post falls back to anonymous when unauthenticated`() {
        `when`(commentService.postComment(123L, "anonymous", "hi")).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"hi"}""")
        ).andExpect(status().isOk)

        verify(commentService).postComment(123L, "anonymous", "hi")
    }

    @Test
    fun `post rejects blank comment with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/comment/post")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"  "}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("comment is required"))
            .andExpect(jsonPath("$.error.traceId").exists())
        verify(commentService, never()).postComment(anyLong(), any(), any())
    }

    @Test
    fun `post rejects overlong comment with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/comment/post")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"${"x".repeat(1001)}"}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        verify(commentService, never()).postComment(anyLong(), any(), any())
    }

    @Test
    fun `vote rejects out-of-range vote with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/comment/vote")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"commentId":5,"vote":7}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        verify(commentService, never()).voteComment(anyLong(), anyLong(), anyInt())
    }

    @Test
    fun `vote prefers the stored row over the in-memory board`() {
        `when`(fetchService.vote(123L, 5L, 1)).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/vote")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"commentId":5,"vote":1}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))

        verify(fetchService).vote(123L, 5L, 1)
        verify(commentService, never()).voteComment(anyLong(), anyLong(), anyInt())
    }

    @Test
    fun `vote falls back to the in-memory board when the row is gone`() {
        `when`(fetchService.vote(123L, 5L, 1)).thenReturn(false)
        `when`(commentService.voteComment(123L, 5L, 1)).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/vote")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"commentId":5,"vote":1}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
    }

    @Test
    fun `list serves the stored comments`() {
        `when`(fetchService.list(123L)).thenReturn(
            listOf(CommentItem(id = 7L, uploader = "bob", comment = "nice", time = "2026-12-01", score = 3))
        )

        mockMvc.perform(get("/api/v1/comment/list/123"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.comments[0].uploader").value("bob"))
            .andExpect(jsonPath("$.comments[0].comment").value("nice"))

        // 有货就不必再抓。
        verify(captureService, never()).captureByGid(anyLong(), any())
    }

    @Test
    fun `list triggers a background capture when the store is empty`() {
        `when`(fetchService.list(123L)).thenReturn(emptyList())
        `when`(fetchService.tokenOf(123L)).thenReturn("tok")

        mockMvc.perform(get("/api/v1/comment/list/123"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.comments").isEmpty)

        // 仍然立刻回空（不阻塞），抓取丢给后台。
        verify(captureService).captureByGid(123L, "tok")
    }

    @Test
    fun `refresh submits a job and answers 202`() {
        `when`(captureService.runNow()).thenReturn(JobSubmitResponse("job-1", JobState.PENDING))

        mockMvc.perform(post("/api/v1/comment/refresh"))
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.jobId").value("job-1"))
    }

    @Test
    fun `status exposes the scheduler overview`() {
        `when`(captureService.overview()).thenReturn(
            mapOf<String, Any>("enabled" to true, "refreshDays" to 7, "lastScan" to 0L, "lastResult" to "", "due" to 42)
        )

        mockMvc.perform(get("/api/v1/comment/status"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.due").value(42))
    }
}
