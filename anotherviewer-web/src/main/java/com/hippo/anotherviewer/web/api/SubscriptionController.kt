package com.hippo.anotherviewer.web.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.CandidateDto
import com.hippo.anotherviewer.web.dto.CandidateListResponse
import com.hippo.anotherviewer.web.dto.SubscriptionRuleDto
import com.hippo.anotherviewer.web.dto.SubscriptionRuleListResponse
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.dto.SubscriptionSaveRequest
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleKind
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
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