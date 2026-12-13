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
    /**
     * 标签**前缀**排除（预设规范用）：任一 simpleTags 以这些前缀开头即硬拒，
     * 如 `["language:"]` = 只收不带语言标签的原画集/CG 包，不碰英文/日文等
     * 带语言的资源。
     *
     * 与 [excludeTags] 一样属于「显式排除」：即便规则设置了 [expr]，本谓词
     * 也在表达式之前生效，表达式只能决定“要不要”，不能推翻排除。只对列表
     * 可见标签生效——标签预览缺席不代表没有，因此不会把它判成 AMBIGUOUS。
     */
    val excludeTagPrefixes: List<String> = emptyList(),
    /** 可选标题正则（大小写不敏感）；null = 不设正则谓词。 */
    val titleRegex: String? = null,
    /**
     * 信息不足（AMBIGUOUS）时怎么办，见 [AmbiguousPolicy]：默认 DOWNLOAD。
     *
     * 这是「只要中文但不想要日文原版」那类需求的开关——语言推断不出来时，
     * DOWNLOAD 会连没打语言标签的作品一起下，SKIP 则只留判得准的。
     */
    val ambiguousPolicy: String = AmbiguousPolicy.DOWNLOAD,
    /**
     * 可选的逻辑表达式，**设置后取代上面全部扁平谓词**。
     *
     * 为什么要它：扁平字段只能表达「全部包含 ∧ 任一排除」，而真实需求会出现
     * 分支——允许多选成员、同时排除一组否定项，形如
     * `and(or(a1, a2), not(or(x1, x2)))`。这个在扁平模型里写不出来。
     *
     * 保持 null 时行为**逐字节不变**，既有规则零迁移。三值语义（真/假/不确定）
     * 见 [RuleExprEvaluator]：标签数据只是列表预览子集，缺席不能当反证。
     */
    val expr: RuleExpr? = null,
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
    /** 信息不足时的策略，见 [AmbiguousPolicy]；非法值回落 DOWNLOAD。 */
    val ambiguousPolicy: String? = null,
    /**
     * 可选逻辑表达式；设置后取代上面的扁平谓词。
     *
     * 表单 UI 不会逐字段构造它（没有树编辑器），只做**原样透传**——编辑对话框
     * 里那个 JSON 文本框改什么就存什么。为 null 时行为与加这个字段之前完全一致。
     */
    val expr: RuleExpr? = null,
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

/**
 * 标签补全候选（规则表单的标签输入用，见 [TagSuggestService]）。
 *
 * [namespace] 是 EH 命名空间（`female`/`misc`/`parody`…，无则 null），[tag] 是
 * 去命名空间的标签名。[id] 是稳定键（站点标签 id 或本地 `namespace:tag`），
 * 前端拿来做 `:key`——同一标签名可以在不同命名空间下重复（`female:yuri` 与
 * `character:yuri`），名字本身不唯一。[translated] 是中文译名，只有本地词库
 * 命中时才有，供候选行显示。
 */
data class TagSuggestionDto(
    val namespace: String?,
    val tag: String,
    val id: String? = null,
    val translated: String? = null,
)

data class TagSuggestResponse(
    val success: Boolean,
    val data: List<TagSuggestionDto>,
)

/**
 * 手机端拉黑项的一条（GET /subscription/blocks）。
 *
 * Android 的 `Filter` 表经 sync 全量上行落服务端 `filter` 表，这里只做展示：
 * 这些条目由手机上增删，WebUI 与订阅刷新都只读——写入仍走手机端，
 * 避免两边同时改一份没有时间戳的状态。
 */
data class BlockedFilterDto(
    val id: Long,
    /** Android SiteFilter.MODE_*：0=标题 1=上传者 2=标签 3=标签命名空间。 */
    val type: Int,
    val text: String,
    val enabled: Boolean,
)

data class BlockedFilterListResponse(
    val success: Boolean,
    val data: List<BlockedFilterDto>,
)

/**
 * 拉黑写入请求（POST /subscription/blocks/add）。
 *
 * `type` 用 Android `SiteFilter.MODE_*` 同值；`text` 由服务端按类型归一化
 * （标题/标签小写、上传者原样）。这条写入走 `filter` 表，与手机端同步链路同一份
 * 数据，所以 WebUI 上拉黑会随 sync 回显到手机。
 */
data class BlockedFilterAddRequest(
    @field:Min(0, message = "type must be within 0..3")
    @field:Max(3, message = "type must be within 0..3")
    val type: Int,
    @field:NotBlank(message = "text is required")
    @field:Size(max = 512, message = "text must be at most 512 characters")
    val text: String,
)

/**
 * 拉黑上传者后的「已下载作品」清理清单（GET /subscription/blocks/pending-cleanup）。
 *
 * 只列**确实有命中**的上传者：没有下载记录的拉黑不产生条目。`total` 是命中
 * 总条数，`downloads` 明细可能被服务端截断（响应体保护），UI 上的数字应取
 * `total` 而非明细长度。
 */
data class BlockedCleanupResponse(
    val success: Boolean,
    val data: List<BlockedUploaderGroupDto>,
)

data class BlockedUploaderGroupDto(
    val uploader: String,
    /** 命中总条数（全量，不受 `downloads` 截断影响）。 */
    val total: Int,
    /** state 1/2：将被取消（停止下载，文件留盘）。 */
    val downloading: Int,
    /** state 3/4：将被删除（墓碑 + 移入回收站，可恢复）。 */
    val finished: Int,
    val downloads: List<BlockedDownloadRefDto>,
)

/** 清理清单里的单条下载引用。 */
data class BlockedDownloadRefDto(
    val id: Long,
    val gid: Long,
    val title: String?,
    val state: Int,
    /** 加入下载列表的时刻（epoch 毫秒）。 */
    val time: Long = 0,
    val done: Int = 0,
    val total: Int = 0,
)

/**
 * 执行清理（POST /subscription/blocks/pending-cleanup/apply）。
 *
 * 两种目标形式，**优先按条目**：
 * - [downloadIds]：管理页勾选后提交的具体下载行（推荐）。服务端逐行复核
 *   （仍被拉黑、仍在基线之后、仍可处置），状态变化的行会被跳过。
 * - [uploaders]：按上传者整组处理（忽略大小写）。
 * - 两者都省略：处理全部命中项——仅用于显式「全部处理」。
 */
data class BlockedCleanupApplyRequest(
    @field:Size(max = 200, message = "at most 200 uploaders per request")
    val uploaders: List<String>? = null,
    @field:Size(max = 5000, message = "at most 5000 download ids per request")
    val downloadIds: List<Long>? = null,
)

data class BlockedCleanupResultDto(
    val cancelled: Int,
    val deleted: Int,
    val uploaders: Int,
)

/**
 * 历史追补（POST /subscription/backfill/{ruleId}）。
 *
 * 常规刷新每轮只看列表前 2 页且恒从第 1 页开始，更早的内容永远进不了判定。
 * 追补从第 1 页一路往后翻，把时间窗内的作品补进规则引擎。
 *
 * [postedAfter] 为 `yyyy-MM-dd`：翻到早于该日期的作品就停。省略则只受页数上限约束。
 * [startPage] 省略 = 从上一次的断点续跑（0 基页码）。
 */
data class SubscriptionBackfillRequest(
    val postedAfter: String? = null,
    val startPage: Int? = null,
    /**
     * 只缓存元数据、不判定不下载。
     *
     * 配合 `POST /subscription/meta-cache/evaluate/{ruleId}` 使用：先把订阅流抓完
     * （受 EH 频率限制，慢），再离线反复用不同规则筛选（纯本地，零请求）。
     */
    val cacheOnly: Boolean = false,
)

data class SubscriptionBackfillResultDto(
    val ruleId: Long,
    val pagesScanned: Int,
    val newCandidates: Int,
    val accepted: Int,
    val rejected: Int,
    val ambiguous: Int,
    val downloadsStarted: Int,
    /** MAX_PAGES / CUTOFF_REACHED / END_OF_LIST / RATE_LIMITED / FETCH_FAILED / … */
    val stoppedReason: String,
    /** 下次续跑的起始页。 */
    val nextPage: Int,
    val finished: Boolean,
)

/**
 * 规则命中「信息不足」时的处置（params.ambiguousPolicy）。
 *
 * 规则引擎本来就分三档：ACCEPT（筛过了）、REJECT（明确不符）、AMBIGUOUS
 * （资料不全，判不了）。前两档没有余地，第三档要用户拿主意：
 *
 *  - [DOWNLOAD]（默认，即 2026-12-06 之前的行为）：照下。宁可多收，漏了下
 *    载源是实打实的损失。
 *  - [SKIP]：只记候选不下载。适合「只要中文」这类——没打语言标签的日文原版
 *    靠 ACCEPT 拦不住，靠这条才挡得掉。
 */
object AmbiguousPolicy {
    const val DOWNLOAD = "DOWNLOAD"
    const val SKIP = "SKIP"

    /** 未知/空值回落 [DOWNLOAD]（旧规则 JSON 没有这个字段，语义必须是照旧下载）。 */
    fun normalize(raw: String?): String {
        val value = raw?.trim()?.uppercase() ?: return DOWNLOAD
        return if (value == SKIP) SKIP else DOWNLOAD
    }
}

/**
 * 导入请求（POST /subscription/import）：直接接收导出的 `rule` 对象。
 *
 * 与 [SubscriptionSaveRequest] 的区别：那个是**表单**载荷（字段平铺、由 UI 编辑），
 * 这个是**文件**载荷（整条规则的 JSON 快照，含 [SubscriptionRuleParams.expr]）。
 * 两者最终都走同一条保存路径。
 */
data class SubscriptionImportRequest(
    /** 导出时的结构版本；缺省按 1 处理（向后兼容最初的导出文件）。 */
    val schemaVersion: Int = 1,
    val rule: SubscriptionRuleDto,
)

/** 把导入的文件对象转成保存请求（丢弃 id，导入一律新建）。 */
fun SubscriptionRuleDto.toSaveRequest(): SubscriptionSaveRequest = SubscriptionSaveRequest(
    id = null,
    name = name,
    kind = kind,
    keyword = params.keyword,
    category = params.category,
    advanceSearch = params.advanceSearch,
    minRating = params.minRating,
    pageFrom = params.pageFrom,
    pageTo = params.pageTo,
    sort = params.sort,
    language = params.language,
    uploader = params.uploader,
    includeTags = params.includeTags,
    excludeTags = params.excludeTags,
    titleRegex = params.titleRegex,
    llmHint = llmHint,
    enabled = enabled,
    label = label,
    intervalOverride = intervalOverride,
    ambiguousPolicy = params.ambiguousPolicy,
    expr = params.expr,
)
