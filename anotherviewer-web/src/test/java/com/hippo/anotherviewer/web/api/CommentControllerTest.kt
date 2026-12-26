package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.GlobalExceptionHandler
import com.hippo.anotherviewer.web.dto.CommentItem
import com.hippo.anotherviewer.web.service.CommentService
import com.hippo.anotherviewer.web.service.GalleryCommentService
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
    private lateinit var galleryCommentService: GalleryCommentService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        commentService = mock(CommentService::class.java)
        galleryCommentService = mock(GalleryCommentService::class.java)
        mockMvc = MockMvcBuilders
            .standaloneSetup(CommentController(commentService, galleryCommentService))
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
        `when`(galleryCommentService.appendLocal(123L, "alice", "nice")).thenReturn(true)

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
        `when`(galleryCommentService.appendLocal(123L, "alice", "nice")).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .with(principal("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"nice"}""")
        ).andExpect(status().isOk)

        verify(galleryCommentService).appendLocal(123L, "alice", "nice")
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

        verify(galleryCommentService, never()).appendLocal(anyLong(), any(), any())
    }

    @Test
    fun `post reports failure when the store write fails`() {
        // P2-9：appendLocal 吞异常只回 false——落库失败必须如实报败（响应形状跟随
        // 本控制器既有约定：200 + success 标志），否则用户以为留言存住了，刷新后消失。
        `when`(commentService.postComment(123L, "alice", "nice")).thenReturn(true)
        `when`(galleryCommentService.appendLocal(123L, "alice", "nice")).thenReturn(false)

        mockMvc.perform(
            post("/api/v1/comment/post")
                .with(principal("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"comment":"nice"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(false))

        verify(galleryCommentService).appendLocal(123L, "alice", "nice")
    }

    @Test
    fun `post falls back to anonymous when unauthenticated`() {
        `when`(commentService.postComment(123L, "anonymous", "hi")).thenReturn(true)
        `when`(galleryCommentService.appendLocal(123L, "anonymous", "hi")).thenReturn(true)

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
        `when`(galleryCommentService.vote(123L, 5L, 1)).thenReturn(true)

        mockMvc.perform(
            post("/api/v1/comment/vote")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"commentId":5,"vote":1}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))

        verify(galleryCommentService).vote(123L, 5L, 1)
        verify(commentService, never()).voteComment(anyLong(), anyLong(), anyInt())
    }

    @Test
    fun `vote falls back to the in-memory board when the row is gone`() {
        `when`(galleryCommentService.vote(123L, 5L, 1)).thenReturn(false)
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
    fun `list serves the stored comments without touching the network`() {
        `when`(galleryCommentService.list(123L)).thenReturn(
            listOf(CommentItem(id = 7L, uploader = "bob", comment = "nice", time = "2026-12-01", score = 3))
        )

        mockMvc.perform(get("/api/v1/comment/list/123"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.comments[0].uploader").value("bob"))
            .andExpect(jsonPath("$.comments[0].comment").value("nice"))
    }

    @Test
    fun `list answers empty when the store has nothing yet`() {
        `when`(galleryCommentService.list(123L)).thenReturn(emptyList())

        // 抓取已经并入元数据巡检，列表不再自己触发网络请求，空就回空。
        mockMvc.perform(get("/api/v1/comment/list/123"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.comments").isEmpty)
    }
}
