package com.hippo.anotherviewer.web.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * 自动订阅 REST 契约（docs/plan-2026-11-29-autoharvest-llm-triage.md §5）。
 *
 * [SubscriptionSaveRequest] 的搜索参数字段集与 QuickSearchDto 对齐
 * （keyword/category/advanceSearch/minRating/pageFrom/pageTo/sort），另加
 * 规则引擎谓词字段（language/uploader/includeTags/excludeTags/titleRegex）。
 * 校验注解沿用 QuickSearchDto 的 `@field:` 形态。
 */

/**
 * 规则参数（落 subscription_rule.params 的 JSON 形态；也是规则引擎的输入）。
 *
 * 前 7 个字段 = quick_search 搜索参数集；后 5 个 = 服务端规则引擎谓词
 * （计划 §2.3 point 1）。category 是前端**排除位掩码**（与 quick_search 同
 * 语义），由服务端反转后发 f_cats。
 */
data class SubscriptionRuleParams(
    val keyword: String? = null,
    val category: Int = 0,
    val advanceSearch: Int = 0,
    val minRating: Int = 0,
    val pageFrom: Int = 0,
    val pageTo: Int = 0,
    val sort: Int = 0,
    /** 语言谓词：ISO 639-1 大写码（如 "EN"/"ZH"）；null = 不设语言谓词。 */
    val language: String? = null,
    /** 上传者谓词：大小写不敏感匹配；null = 不设上传者谓词。 */
    val uploader: String? = null,
    /** 标签命名空间「包含」谓词：simpleTags 须全含这些标签。 */
    val includeTags: List<String> = emptyList(),
    /** 标签命名空间「排除」谓词：simpleTags 须不含这些标签。 */
    val excludeTags: List<String> = emptyList(),
    /** 可选标题正则（大小写不敏感）；null = 不设正则谓词。 */
    val titleRegex: String? = null,
)

/** 订阅规则 JSON 视图（GET /list 与 POST /save 的响应体）。 */
data class SubscriptionRuleDto(
    val id: Long,
    val name: String,
    val kind: Int,
    val params: SubscriptionRuleParams,
    val llmHint: String?,
    val enabled: Boolean,
    val label: Int,
    val intervalOverride: Int?,
    val lastRunAt: Long,
    val lastResult: String?,
    val cursor: String?,
    val time: Long,
    val lastModified: Long,
)

/** POST /save 请求体：id 为空 = 新建，非空 = 更新既有规则。 */
data class SubscriptionSaveRequest(
    val id: Long? = null,
    @field:NotBlank(message = "name is required")
    @field:Size(max = 256, message = "name must be at most 256 characters")
    val name: String,
    /** SubscriptionRuleKind.value：0=SUB_TAG 1=KEYWORD 2=TORRENT 3=TOPLIST。 */
    @field:Min(0, message = "kind must be within 0..3")
    @field:Max(3, message = "kind must be within 0..3")
    val kind: Int = 1,
    @field:Size(max = 512, message = "keyword must be at most 512 characters")
    val keyword: String? = null,
    @field:Min(0, message = "category must be non-negative")
    val category: Int = 0,
    @field:Min(0, message = "advanceSearch must be within the AdvanceSearchTable bitmask (0..2047)")
    @field:Max(2047, message = "advanceSearch must be within the AdvanceSearchTable bitmask (0..2047)")
    val advanceSearch: Int = 0,
    @field:Min(0, message = "minRating must be between 0 and 5")
    @field:Max(5, message = "minRating must be between 0 and 5")
    val minRating: Int = 0,
    @field:Min(0, message = "pageFrom must be non-negative")
    val pageFrom: Int = 0,
    @field:Min(0, message = "pageTo must be non-negative")
    val pageTo: Int = 0,
    @field:Min(0, message = "sort must be between 0 and 3")
    @field:Max(3, message = "sort must be between 0 and 3")
    val sort: Int = 0,
    @field:Size(max = 16, message = "language must be at most 16 characters")
    val language: String? = null,
    @field:Size(max = 256, message = "uploader must be at most 256 characters")
    val uploader: String? = null,
    val includeTags: List<String> = emptyList(),
    val excludeTags: List<String> = emptyList(),
    @field:Size(max = 512, message = "titleRegex must be at most 512 characters")
    val titleRegex: String? = null,
    @field:Size(max = 512, message = "llmHint must be at most 512 characters")
    val llmHint: String? = null,
    val enabled: Boolean = true,
    @field:Min(0, message = "label must be non-negative")
    val label: Int = 0,
    @field:Min(15, message = "intervalOverride must be at least 15 minutes")
    val intervalOverride: Int? = null,
)

/** 候选（triage_decision 行）的收件箱视图。 */
data class CandidateDto(
    val id: Long,
    val gid: Long,
    val token: String?,
    val title: String?,
    val titleJpn: String?,
    /** 封面缩略图（站点绝对 URL；收件箱经 /api/v1/image/proxy 改写后展示）。 */
    val thumb: String?,
    val simpleTags: List<String>,
    val category: Int,
    val rating: Float,
    val pages: Int,
    val source: String,
    val verdict: String,
    val confidence: Float,
    val rationale: String?,
    val model: String?,
    val costTokens: Int,
    val createdAt: Long,
    val actedOn: Long?,
    val subscriptionId: Long?,
)

data class SubscriptionRuleListResponse(
    val success: Boolean,
    val data: List<SubscriptionRuleDto>,
)

data class CandidateListResponse(
    val success: Boolean,
    val data: List<CandidateDto>,
    val total: Long,
)