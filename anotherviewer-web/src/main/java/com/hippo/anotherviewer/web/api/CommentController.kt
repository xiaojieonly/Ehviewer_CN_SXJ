package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.dto.CommentListResponse
import com.hippo.anotherviewer.web.dto.CommentPostRequest
import com.hippo.anotherviewer.web.dto.CommentVoteRequest
import com.hippo.anotherviewer.web.service.CommentService
import com.hippo.anotherviewer.web.service.GalleryCommentService
import jakarta.validation.Valid
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

/**
 * 评论端点。评论是**元数据的一部分**（2026-12-06 裁决），因此这里不再有
 * `/refresh`、`/status` 这类排程口径——抓取由元数据巡检统一驱动，
 * 见 `MetadataRepairScheduler` 与 `POST /api/v1/metadata/repair`。
 *
 * 只剩三件事：
 * - `GET /list/{gid}` 读库里抓到的站点评论（上游不可达也有）。
 * - `POST /post`、`POST /vote` 是**本地留言板**（[CommentService]，内存，重启即空），
 *   往上游发评论要 API key，本轮不做。
 */
@RestController
@RequestMapping("/api/v1/comment")
class CommentController(
    private val commentService: CommentService,
    private val galleryCommentService: GalleryCommentService,
) {

    private val logger = LoggerFactory.getLogger(CommentController::class.java)

    @GetMapping("/list/{gid}")
    fun listComments(@PathVariable gid: Long): ResponseEntity<CommentListResponse> {
        // 纯读库：不在这里打上游。列表/详情路径都不该阻塞在网络，库空就先回空
        // （前端照常渲染「No comments」）；补抓由打开详情或元数据巡检负责。
        return ResponseEntity.ok(CommentListResponse(galleryCommentService.list(gid)))
    }

    @PostMapping("/post")
    fun postComment(
        @Valid @RequestBody request: CommentPostRequest,
        // 匿名可写（standalone 单测里也能不带 principal）：缺省落到 "anonymous"。
        authentication: Authentication?
    ): ResponseEntity<Map<String, Boolean>> {
        val uploader = authentication?.name?.takeUnless { it.isBlank() || it == "anonymousUser" }
            ?: "anonymous"
        // 只写库（/list 读库）：本地留言也走同一张表，刷新后仍在。内存表退化为
        // 纯兼容层（CommentService 仍有单测在跑，投递与投票留在它上面）。
        val result = commentService.postComment(request.gid, uploader, request.comment)
        // appendLocal 吞异常只回 false：落库失败必须如实传播到响应（P2-9），否则
        // 接口回 success:true，用户以为留言已存住，刷新后却消失（/list 读库）。
        val persisted = result && galleryCommentService.appendLocal(request.gid, uploader, request.comment)
        if (result && !persisted) {
            logger.warn("本地留言落库失败，响应报失败：gid={} user={}", request.gid, uploader)
        }
        return ResponseEntity.ok(mapOf("success" to persisted))
    }

    @PostMapping("/vote")
    fun voteComment(@Valid @RequestBody request: CommentVoteRequest): ResponseEntity<Map<String, Boolean>> {
        // `commentId` 语义变了：以前是内存表自增 id，现在 /list 返回的是库行 id，
        // 所以先按行改分；行不存在（老客户端/纯内存入口）再回落内存表。
        val result = galleryCommentService.vote(request.gid, request.commentId, request.vote) ||
            commentService.voteComment(request.gid, request.commentId, request.vote)
        return ResponseEntity.ok(mapOf("success" to result))
    }
}
