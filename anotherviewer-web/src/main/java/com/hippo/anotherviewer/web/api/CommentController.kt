package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.dto.CommentListResponse
import com.hippo.anotherviewer.web.dto.CommentPostRequest
import com.hippo.anotherviewer.web.dto.CommentVoteRequest
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.service.CommentCaptureService
import com.hippo.anotherviewer.web.service.CommentFetchService
import com.hippo.anotherviewer.web.service.CommentService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

/**
 * 评论端点。
 *
 * 两条来源，别混：
 * - `GET /list/{gid}` 读**库里抓到的站点评论**（[CommentFetchService]），上游不可达也有；
 * - `POST /post`、`POST /vote` 是**本地留言板**（[CommentService]，内存、重启即空），
 *   往上游发评论要 API key，本轮不做。
 */
@RestController
@RequestMapping("/api/v1/comment")
class CommentController(
    private val commentService: CommentService,
    private val fetchService: CommentFetchService,
    private val captureService: CommentCaptureService,
) {

    @GetMapping("/list/{gid}")
    fun listComments(@PathVariable gid: Long): ResponseEntity<CommentListResponse> {
        // 库里有就直出；一条都没有时先回空（前端照常渲染「No comments」），
        // 后台补一次抓取后下次打开就有了——列表路径不阻塞在网络上。
        val stored = fetchService.list(gid)
        if (stored.isEmpty()) {
            captureService.captureByGid(gid, fetchService.tokenOf(gid))
        }
        return ResponseEntity.ok(CommentListResponse(stored))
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
        if (result) fetchService.appendLocal(request.gid, uploader, request.comment)
        return ResponseEntity.ok(mapOf("success" to result))
    }

    @PostMapping("/vote")
    fun voteComment(@Valid @RequestBody request: CommentVoteRequest): ResponseEntity<Map<String, Boolean>> {
        // `commentId` 语义变了：以前是内存表自增 id，现在 /list 返回的是库行 id，
        // 所以先按行改分；行不存在（老客户端/纯内存入口）再回落内存表。
        val result = fetchService.vote(request.gid, request.commentId, request.vote) ||
            commentService.voteComment(request.gid, request.commentId, request.vote)
        return ResponseEntity.ok(mapOf("success" to result))
    }

    /** 手动整库刷新评论（202 + jobId，每 type 单活）。 */
    @PostMapping("/refresh")
    fun refresh(): ResponseEntity<JobSubmitResponse> =
        ResponseEntity.accepted().body(captureService.runNow())

    /** 抓取概览：开关、间隔、到期候选数、上轮结果。 */
    @GetMapping("/status")
    fun status(): ResponseEntity<Map<String, Any>> = ResponseEntity.ok(captureService.overview())
}
