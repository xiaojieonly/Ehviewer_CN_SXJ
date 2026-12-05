package com.hippo.anotherviewer.web.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * EH 账号原生 watched tags（「我的标签」页 `/mytags` 的子集）REST 契约。
 *
 * 单账号语义：服务器与 Android 共用同一个 EH 账号（`eh_session` 单例 LWW 同步），
 * 因此本组接口读写的是**账号级共享状态**——WebUI 改动会立刻反映到 Android 订阅页，
 * 反之亦然（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.4）。
 *
 * 只暴露 watched 语义下真正有用的字段；EH 的排序权重/颜色仅为回显（`tagWeight`、
 * `color` 可为空，服务端默认权重 10、无颜色）。
 */

/**
 * 单条 watched tag。
 *
 * `name` 与 `tagName` 同时下发：`name` 供请求体复用（删除时直接回填），
 * `tagName` 与 EH 页面/核心 `UserTag` 字段同名，便于前端按 EH 习惯渲染。
 */
data class WatchedTagDto(
    val name: String,
    val tagName: String,
    val watched: Boolean,
    val hidden: Boolean,
    val color: String? = null,
    val tagWeight: Int? = null,
)

/** GET /api/v1/subscription/watched 响应体。 */
data class WatchedTagListResponse(
    val tags: List<WatchedTagDto>,
)

/**
 * POST /api/v1/subscription/watched/add 请求体。
 *
 * @param name 标签名（如 `language:chinese`）。
 * @param watch 建立订阅（EH `tagwatch_new`）；false = 只登记不订阅。
 * @param hidden 订阅时隐藏（EH `taghidden_new`）；仅在 [watch] 为 true 时有意义。
 */
data class AddWatchedTagRequest(
    @field:NotBlank(message = "name is required")
    @field:Size(max = 128, message = "name must be at most 128 characters")
    val name: String,
    val watch: Boolean = true,
    val hidden: Boolean = false,
)

/**
 * POST /api/v1/subscription/watched/delete 请求体。
 *
 * EH 原生「批量修改标签」按条目标识提交，但本接口接受标签名：同名标签只可能在
 * 列表中唯一出现（EH 以标签名为键），服务端先查列表再按标识删除。
 */
data class DeleteWatchedTagRequest(
    @field:NotBlank(message = "name is required")
    @field:Size(max = 128, message = "name must be at most 128 characters")
    val name: String,
)
