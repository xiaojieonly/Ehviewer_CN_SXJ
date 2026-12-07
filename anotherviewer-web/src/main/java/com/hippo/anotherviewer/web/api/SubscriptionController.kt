package com.hippo.anotherviewer.web.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.AmbiguousPolicy
import com.hippo.anotherviewer.web.dto.BlockedCleanupApplyRequest
import com.hippo.anotherviewer.web.dto.BlockedCleanupResponse
import com.hippo.anotherviewer.web.dto.BlockedCleanupResultDto
import com.hippo.anotherviewer.web.dto.BlockedDownloadRefDto
import com.hippo.anotherviewer.web.dto.BlockedFilterAddRequest
import com.hippo.anotherviewer.web.dto.BlockedFilterDto
import com.hippo.anotherviewer.web.dto.BlockedFilterListResponse
import com.hippo.anotherviewer.web.dto.BlockedUploaderGroupDto
import com.hippo.anotherviewer.web.dto.CandidateDto
import com.hippo.anotherviewer.web.dto.CandidateListResponse
import com.hippo.anotherviewer.web.dto.SubscriptionBackfillRequest
import com.hippo.anotherviewer.web.dto.SubscriptionBackfillResultDto
import com.hippo.anotherviewer.web.dto.SubscriptionRuleDto
import com.hippo.anotherviewer.web.dto.SubscriptionRuleListResponse
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.dto.SubscriptionSaveRequest
import com.hippo.anotherviewer.web.dto.TagSuggestResponse
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleKind
import com.hippo.anotherviewer.web.repository.FilterRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.BlockFilterService
import com.hippo.anotherviewer.web.service.BlockedUploaderCleanupService
import com.hippo.anotherviewer.web.service.SubscriptionBackfillService
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
import com.hippo.anotherviewer.web.service.TagDictionaryService
import com.hippo.anotherviewer.web.service.TagSuggestService
import com.hippo.anotherviewer.web.subscription.SubscriptionScheduler
import jakarta.validation.Valid
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * 自动订阅 REST（docs/plan-2026-11-29-autoharvest-llm-triage.md §5）。
 *
 * - GET  /list                规则列表（存活行）。
 * - POST /save                新建/更新规则（id 空 = 新建；墓碑复活语义）。
 * - POST /delete/{id}         墓碑化规则（deleted=true + lastModified bump）。
 * - POST /run/{id}            手动刷新：提交 SUBSCRIPTION_REFRESH 任务，202 + JobSubmitResponse；
 *                             同 type 已有任务 → 409（JobService 单活守卫）。
 * - GET  /candidates?state=   候选收件箱（triage_decision 行，分页同 DownloadController /list）。
 *
 * 单用户部署：写入口落 username（CurrentUsernameProvider），不做多用户仲裁。
 * 错误一律走 [errorEnvelope]（ApiErrors.kt）。
 */
@RestController
@RequestMapping("/api/v1/subscription")
class SubscriptionController(
    private val ruleRepository: SubscriptionRuleRepository,
    private val triageRepository: TriageDecisionRepository,
    private val refreshService: SubscriptionRefreshService,
    private val scheduler: SubscriptionScheduler,
    private val usernameProvider: CurrentUsernameProvider,
    private val tagSuggestService: TagSuggestService,
    private val tagDictionaryService: TagDictionaryService,
    private val filterRepository: FilterRepository,
    private val blockFilterService: BlockFilterService,
    private val blockedUploaderCleanupService: BlockedUploaderCleanupService,
    private val backfillService: SubscriptionBackfillService,
) {

    /** params JSON 编解码（与 SubscriptionRefreshService 同款）。 */
    private val mapper = jacksonObjectMapper()

    /** 规则列表（存活行，id 序）。 */
    @GetMapping("/list")
    fun list(): ResponseEntity<SubscriptionRuleListResponse> =
        ResponseEntity.ok(
            SubscriptionRuleListResponse(
                success = true,
                data = ruleRepository.findByDeletedFalseOrderByIdAsc().map { it.toDto() },
            ),
        )

    /**
     * 标签补全（规则表单的标签 chip 输入）：`q` 是前缀，可带 `namespace:`。
     *
     * 先查本地词库，查不到才回退站点；两边都空了也返回空 data 而不是错误——
     * 补全只是输入辅助，不该让表单报错。
     */
    @GetMapping("/tag-suggest")
    fun tagSuggest(@RequestParam(defaultValue = "") q: String): ResponseEntity<*> =
        ResponseEntity.ok(TagSuggestResponse(success = true, data = tagSuggestService.suggest(q)))

    /**
     * 手动刷新本地标签词库（设置页「立即更新词库」用）。
     *
     * 同步执行：全量约 4.5 万条、一两秒，没必要排队；接口回导入条数，
     * 0 表示源没变或拉取失败（失败时旧库原样保留）。
     */
    @PostMapping("/tag-dictionary/refresh")
    fun refreshTagDictionary(): ResponseEntity<*> =
        ResponseEntity.ok(mapOf("success" to true, "imported" to tagDictionaryService.refresh()))

    /** 新建/更新规则。id 空 = 新建（重名 409）；非空 = 更新（不存在 404，墓碑复活）。 */
    @PostMapping("/save")
    fun save(@Valid @RequestBody request: SubscriptionSaveRequest): ResponseEntity<*> {
        val kind = SubscriptionRuleKind.fromValue(request.kind)
            ?: return errorEnvelope(HttpStatus.BAD_REQUEST, "KIND_INVALID", "kind 必须在 0..3：${request.kind}")
        val existing = request.id?.let { ruleRepository.findById(it).orElse(null) }
        if (request.id != null && existing == null) {
            return errorEnvelope(HttpStatus.NOT_FOUND, "RULE_NOT_FOUND", "规则不存在: ${request.id}")
        }
        // 重名查重（新建时；墓碑名占用也拒——复活走更新路径）。
        val duplicate = ruleRepository.findByName(request.name)
        if (duplicate != null && duplicate.id != existing?.id) {
            return errorEnvelope(HttpStatus.CONFLICT, "RULE_NAME_EXISTS", "规则名已存在: ${request.name}")
        }
        val entity = existing?.let { reviveOrPatch(it, request, kind) } ?: newRule(request, kind)
        ruleRepository.save(entity)
        return ResponseEntity.ok(entity.toDto())
    }

    /** 墓碑化规则（deleted=true + lastModified bump；seen 水位保留供审计）。 */
    @PostMapping("/delete/{id}")
    fun delete(@PathVariable id: Long): ResponseEntity<*> {
        val entity = ruleRepository.findById(id).orElse(null)
            ?: return errorEnvelope(HttpStatus.NOT_FOUND, "RULE_NOT_FOUND", "规则不存在: $id")
        if (entity.deleted) return ResponseEntity.ok(entity.toDto()) // 幂等
        entity.deleted = true
        entity.lastModified = System.currentTimeMillis()
        ruleRepository.save(entity)
        return ResponseEntity.ok(entity.toDto())
    }

    /** 手动刷新：提交 SUBSCRIPTION_REFRESH 任务（202 + jobId；单活守卫 409）。 */
    @PostMapping("/run/{id}")
    fun run(@PathVariable id: Long): ResponseEntity<*> {
        val entity = ruleRepository.findById(id).orElse(null)
            ?: return errorEnvelope(HttpStatus.NOT_FOUND, "RULE_NOT_FOUND", "规则不存在: $id")
        if (entity.deleted) return errorEnvelope(HttpStatus.BAD_REQUEST, "RULE_DELETED", "规则已删除: $id")
        return try {
            val response = scheduler.runNow(id)
            ResponseEntity.status(HttpStatus.ACCEPTED).body(response)
        } catch (e: IllegalStateException) {
            errorEnvelope(HttpStatus.CONFLICT, "SUBSCRIPTION_REFRESH_RUNNING", e.message ?: "已有刷新任务进行中")
        }
    }

    /**
     * 手机端拉黑清单（只读）。
     *
     * 数据来自 Android `Filter` 表经 sync 上行的 `filter` 实体，订阅刷新按它做最高
     * 优先级硬拒（[BlockFilterService]）。这里只暴露给 WebUI 展示：写入仍只在手机端，
     * 服务端不提供编辑入口——`filter` 行没有时间戳，双端同时改会互相覆盖。
     */
    @GetMapping("/blocks")
    fun blocks(): ResponseEntity<BlockedFilterListResponse> =
        ResponseEntity.ok(
            BlockedFilterListResponse(
                success = true,
                data = filterRepository.findAll()
                    .filter { !it.deleted && it.enabled }
                    .map { BlockedFilterDto(id = it.id, type = it.type, text = it.text, enabled = it.enabled) },
            ),
        )

    /**
     * 从 WebUI 拉黑（标题 / 上传者 / 标签 / 标签命名空间）。
     *
     * 与手机端共写同一张 `filter` 表，来源标记为 "server"，因此会随 sync 回显到
     * 手机——两端口径一致。已存在同 (type,text) 的行走复活，不新增重复行。
     */
    @PostMapping("/blocks/add")
    fun addBlock(@Valid @RequestBody request: BlockedFilterAddRequest): ResponseEntity<*> {
        val total = blockFilterService.add(request.type, request.text)
        return ResponseEntity.ok(mapOf("success" to true, "total" to total))
    }

    /** 从 WebUI 撤销一条拉黑（墓碑化，与手机端删除同语义）。 */
    @PostMapping("/blocks/delete")
    fun deleteBlock(@Valid @RequestBody request: BlockedFilterAddRequest): ResponseEntity<*> {
        val removed = blockFilterService.remove(request.type, request.text)
        return ResponseEntity.ok(mapOf("success" to true, "removed" to removed))
    }

    /**
     * 拉黑上传者后：列出名下仍存在的下载行，供 UI 提示是否清理。
     *
     * 只覆盖上传者类拉黑——只有上传者能可靠归属到下载行（标签/标题无法从
     * `download_info` 反查）。清单按需计算，因此手机端拉黑同样会体现在这里。
     */
    @GetMapping("/blocks/pending-cleanup")
    fun pendingCleanup(): ResponseEntity<BlockedCleanupResponse> =
        ResponseEntity.ok(
            BlockedCleanupResponse(
                success = true,
                data = blockedUploaderCleanupService.pendingCleanups().map { group ->
                    BlockedUploaderGroupDto(
                        uploader = group.uploader,
                        total = group.total,
                        downloading = group.downloading,
                        finished = group.finished,
                        downloads = group.downloads.map {
                            BlockedDownloadRefDto(
                                id = it.id,
                                gid = it.gid,
                                title = it.title,
                                state = it.state,
                                time = it.time,
                                done = it.done,
                                total = it.total,
                            )
                        },
                    )
                },
            ),
        )

    /**
     * 执行清理：进行中/排队的取消（文件留盘），已完成/失败的删除（移入回收站）。
     *
     * 必须由用户显式触发——服务端不会在拉黑瞬间自动处置任何下载。
     */
    @PostMapping("/blocks/pending-cleanup/apply")
    fun applyPendingCleanup(
        @Valid @RequestBody request: BlockedCleanupApplyRequest,
    ): ResponseEntity<BlockedCleanupResultDto> {
        val result = blockedUploaderCleanupService.apply(
            uploaders = request.uploaders,
            downloadIds = request.downloadIds,
        )
        return ResponseEntity.ok(
            BlockedCleanupResultDto(
                cancelled = result.cancelled,
                deleted = result.deleted,
                uploaders = result.uploaders,
            ),
        )
    }

    /**
     * 历史追补：从第 1 页往后翻，把时间窗内的作品补进规则引擎。
     *
     * 常规刷新只看列表前 2 页且恒从第 1 页开始，所以规则生效之前那段是空洞；
     * 这个端点把那段补上。同步执行、逐页 5 秒间隔，一次最多 500 页（约 40 分钟）——
     * 调用方应把它当长任务（前端按钮 + 进度轮询，或直接 curl 后等）。
     *
     * 可重复调用：省略 `startPage` 时自动从上次断点续跑。
     */
    @PostMapping("/backfill/{ruleId}")
    fun backfill(
        @PathVariable ruleId: Long,
        @Valid @RequestBody(required = false) request: SubscriptionBackfillRequest?,
    ): ResponseEntity<SubscriptionBackfillResultDto> {
        val result = backfillService.backfill(
            ruleId = ruleId,
            postedAfter = request?.postedAfter,
            startPage = request?.startPage,
        )
        return ResponseEntity.ok(
            SubscriptionBackfillResultDto(
                ruleId = result.ruleId,
                pagesScanned = result.pagesScanned,
                newCandidates = result.newCandidates,
                accepted = result.accepted,
                rejected = result.rejected,
                ambiguous = result.ambiguous,
                downloadsStarted = result.downloadsStarted,
                stoppedReason = result.stoppedReason,
                nextPage = result.nextPage,
                finished = result.finished,
            ),
        )
    }

    /** 当前追补断点（0 = 未开始或已完成）。 */
    @GetMapping("/backfill/{ruleId}/cursor")
    fun backfillCursor(@PathVariable ruleId: Long): ResponseEntity<Map<String, Any>> =
        ResponseEntity.ok(mapOf("ruleId" to ruleId, "nextPage" to backfillService.cursorOf(ruleId)))

    /** 候选收件箱：triage_decision 行（state 过滤 ACCEPT/REJECT/PENDING/SKIP/all），分页。 */
    @GetMapping("/candidates")
    fun candidates(
        @RequestParam(defaultValue = "all") state: String,
        @RequestParam(defaultValue = "0") offset: Int,
        @RequestParam(defaultValue = "100") limit: Int,
    ): ResponseEntity<*> {
        val username = usernameProvider.currentUsername()
        // offset 是行偏移、limit 是每页条数（A5 契约，同 DownloadService.listDownloads）：
        // PageRequest 收页码，必须换算 pageIndex = offset / size，否则第 2 页跳过 20×size 行。
        val size = limit.coerceIn(1, 500)
        val pageable = PageRequest.of(offset.coerceAtLeast(0) / size, size)
        val verdict = state.takeIf { it.isNotBlank() && it != "all" }?.uppercase()
        val page = if (verdict == null) {
            triageRepository.findByUsernameAndDeletedFalseOrderByCreatedAtDesc(username, pageable)
        } else {
            triageRepository.findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(username, verdict, pageable)
        }
        return ResponseEntity.ok(
            CandidateListResponse(
                success = true,
                data = page.content.map { it.toDto() },
                total = page.totalElements,
            ),
        )
    }

    // ── 内部：实体构造/更新 ──

    private fun newRule(request: SubscriptionSaveRequest, kind: SubscriptionRuleKind): SubscriptionRuleEntity {
        val now = System.currentTimeMillis()
        return SubscriptionRuleEntity().apply {
            name = request.name
            this.kind = kind.value
            params = refreshService.serializeParams(request.toParams())
            llmHint = request.llmHint?.take(512)
            enabled = request.enabled
            label = request.label
            intervalOverride = request.intervalOverride
            lastRunAt = 0L
            lastResult = null
            cursor = null
            time = now
            username = usernameProvider.currentUsername()
            lastModified = now
        }
    }

    /** 更新既有行（含墓碑复活：deleted 翻回 false，字段全量回填）。 */
    private fun reviveOrPatch(
        entity: SubscriptionRuleEntity,
        request: SubscriptionSaveRequest,
        kind: SubscriptionRuleKind,
    ): SubscriptionRuleEntity {
        val now = System.currentTimeMillis()
        entity.name = request.name
        entity.kind = kind.value
        entity.params = refreshService.serializeParams(request.toParams())
        entity.llmHint = request.llmHint?.take(512)
        entity.enabled = request.enabled
        entity.label = request.label
        entity.intervalOverride = request.intervalOverride
        entity.deleted = false
        if (entity.username == null) entity.username = usernameProvider.currentUsername()
        entity.lastModified = now
        return entity
    }

    private fun SubscriptionSaveRequest.toParams() = SubscriptionRuleParams(
        keyword = keyword,
        category = category,
        advanceSearch = advanceSearch,
        minRating = minRating,
        pageFrom = pageFrom,
        pageTo = pageTo,
        sort = sort,
        language = language,
        uploader = uploader,
        includeTags = includeTags,
        excludeTags = excludeTags,
        titleRegex = titleRegex,
        ambiguousPolicy = AmbiguousPolicy.normalize(ambiguousPolicy),
    )

    // ── 内部：DTO 映射 ──

    private fun SubscriptionRuleEntity.toDto() = SubscriptionRuleDto(
        id = id,
        name = name,
        kind = kind,
        params = parseParamsJson(),
        llmHint = llmHint,
        enabled = enabled,
        label = label,
        intervalOverride = intervalOverride,
        lastRunAt = lastRunAt,
        lastResult = lastResult,
        cursor = cursor,
        time = time,
        lastModified = lastModified,
    )

    /** params JSON → SubscriptionRuleParams（损坏回落空参数 = 纯拉取流）。 */
    private fun SubscriptionRuleEntity.parseParamsJson(): SubscriptionRuleParams {
        val parsed = params?.let { p ->
            runCatching { mapper.readValue<SubscriptionRuleParams>(p) }.getOrNull()
        }
        return parsed ?: SubscriptionRuleParams()
    }

    private fun com.hippo.anotherviewer.web.entity.TriageDecisionEntity.toDto() = CandidateDto(
        id = id,
        gid = gid,
        token = token,
        title = title,
        titleJpn = titleJpn,
        thumb = thumb,
        simpleTags = simpleTags?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        category = category,
        rating = rating,
        pages = pages,
        source = source,
        verdict = verdict,
        confidence = confidence,
        rationale = rationale,
        model = model,
        costTokens = costTokens,
        createdAt = createdAt,
        actedOn = actedOn,
        subscriptionId = subscriptionId,
    )
}