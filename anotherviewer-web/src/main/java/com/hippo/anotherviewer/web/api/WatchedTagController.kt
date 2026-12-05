package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.dto.AddWatchedTagRequest
import com.hippo.anotherviewer.web.dto.DeleteWatchedTagRequest
import com.hippo.anotherviewer.web.dto.WatchedTagListResponse
import com.hippo.anotherviewer.web.service.EhUnavailableException
import com.hippo.anotherviewer.web.service.SiteSessionExpiredException
import com.hippo.anotherviewer.web.service.WatchedTagService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * EH 账号 watched tags 同步（docs/plan-2026-11-29-autoharvest-llm-triage.md §5）。
 *
 * 服务器与 Android 共用同一个 EH 账号，`/mytags` 是账号级共享状态：这里写下的标签
 * 会立刻出现在 Android 的订阅页，反之亦然。因此本组接口只是 EH 原生列表的薄封装，
 * 不落库、不做本地副本（ddl-auto N/A）。
 *
 * - GET  /          当前账号全部 user tag。
 * - POST /add       新增（可同时订阅 / 隐藏），返回操作后的整表。
 * - POST /delete    按名字删除，返回操作后的整表（名字不存在则幂等返回）。
 *
 * 三个入口的响应都是整表：EH 每次提交都回整页，前端无需补一次 GET。错误一律走
 * [errorEnvelope]：[SiteSessionExpiredException] → 401 `SESSION_EXPIRED`，
 * [EhUnavailableException] → 503 `EH_UNAVAILABLE`。
 */
@RestController
@RequestMapping("/api/v1/subscription/watched")
class WatchedTagController(
    private val watchedTagService: WatchedTagService,
) {

    /** 当前账号的 user tag 列表（含未订阅项）。 */
    @GetMapping("")
    fun list(): ResponseEntity<*> = guard {
        ResponseEntity.ok(WatchedTagListResponse(tags = watchedTagService.listTags()))
    }

    /** 新增标签并返回整表。 */
    @PostMapping("/add")
    fun add(@Valid @RequestBody request: AddWatchedTagRequest): ResponseEntity<*> = guard {
        ResponseEntity.ok(
            WatchedTagListResponse(
                tags = watchedTagService.addTag(request.name, request.watch, request.hidden),
            ),
        )
    }

    /** 删除标签并返回整表。 */
    @PostMapping("/delete")
    fun delete(@Valid @RequestBody request: DeleteWatchedTagRequest): ResponseEntity<*> = guard {
        ResponseEntity.ok(WatchedTagListResponse(tags = watchedTagService.deleteTag(request.name)))
    }

    // ── 内部：错误映射 ──

    /** 会话过期 401、EH 熔断 503；其余异常交给全局 handler。 */
    private inline fun guard(block: () -> ResponseEntity<*>): ResponseEntity<*> = try {
        block()
    } catch (e: SiteSessionExpiredException) {
        errorEnvelope(HttpStatus.UNAUTHORIZED, SESSION_EXPIRED, e.message ?: SESSION_EXPIRED)
    } catch (e: EhUnavailableException) {
        errorEnvelope(HttpStatus.SERVICE_UNAVAILABLE, EhUnavailableException.CODE, EhUnavailableException.USER_MESSAGE)
    }

    private companion object {
        /** 与 AuthExceptionHandler 的 401 语义对齐的机器码。 */
        const val SESSION_EXPIRED = "SESSION_EXPIRED"
    }
}
