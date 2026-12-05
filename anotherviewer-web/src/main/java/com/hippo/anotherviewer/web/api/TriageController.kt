package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.CandidateDto
import com.hippo.anotherviewer.web.dto.CandidateListResponse
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.TriageDecideRequest
import com.hippo.anotherviewer.web.dto.TriageTestResponse
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SyncClock
import com.hippo.anotherviewer.web.triage.LlmClient
import com.hippo.anotherviewer.web.triage.TriageScheduler
import jakarta.validation.Valid
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * LLM 甄别 REST（docs/plan-2026-11-29-autoharvest-llm-triage.md §3 / §5）。
 *
 * - GET  /inbox?state=        收件箱（triage_decision 行，state 过滤
 *                             pending/accepted/rejected/all，分页）。
 * - POST /decide/{gid}        人工改判（金标准信号）：写/改 triage_decision
 *                             行 source="manual"。
 * - POST /run                 手动批量判定：提交 LLM_TRIAGE 任务，202 +
 *                             JobSubmitResponse；同 type 已有任务 → 409。
 * - POST /test                LLM 连通测试：一次极小 completion，返回
 *                             {success, latencyMs, error}（形状对齐
 *                             ProxyController /test）。
 *
 * 单用户部署：写入口落 username（CurrentUsernameProvider），不做多用户仲裁。
 * 错误一律走 [errorEnvelope]（ApiErrors.kt）。
 */
@RestController
@RequestMapping("/api/v1/triage")
class TriageController(
    private val triageRepository: TriageDecisionRepository,
    private val scheduler: TriageScheduler,
    private val llmClient: LlmClient,
    private val usernameProvider: CurrentUsernameProvider,
    private val serverConfig: ServerConfigService,
    private val syncClock: SyncClock,
) {

    /**
     * 收件箱：triage_decision 行分页（createdAt 倒序）。
     *
     * @param state pending / accepted / rejected / all（大小写不敏感；默认 all）。
     *              pending→PENDING、accepted→ACCEPT、rejected→REJECT（落库
     *              大写值）；SKIP 档经 state=skip 也可取（模型非法输出兜底）。
     * @param offset 分页偏移（≥0）。
     * @param limit  页大小（1..500，默认 100）。
     */
    @GetMapping("/inbox")
    fun inbox(
        @RequestParam(defaultValue = "all") state: String,
        @RequestParam(defaultValue = "0") offset: Int,
        @RequestParam(defaultValue = "100") limit: Int,
    ): ResponseEntity<*> {
        val username = usernameProvider.currentUsername()
        // A5 契约（同 DownloadService.listDownloads）：offset 是行偏移、limit 是
        // 每页条数；PageRequest 收的是页码，故换算 pageIndex = offset / size。
        // 直接 PageRequest.of(offset, limit) 会让第 2 页跳过 20×size 行。
        val size = limit.coerceIn(1, 500)
        val pageable = PageRequest.of(offset.coerceAtLeast(0) / size, size)
        val stateFilter = state.toVerdictFilter()
        if (!stateFilter.valid) {
            return errorEnvelope(
                HttpStatus.BAD_REQUEST, "STATE_INVALID",
                "state 必须是 pending/accepted/rejected/skip/all：$state",
            )
        }
        val verdict = stateFilter.verdict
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

    /**
     * 人工改判（金标准信号，计划 §4.1）：对 gid 写/改 triage_decision 行，
     * source="manual"、verdict=请求值、rationale=改判理由。
     *
     * 行不存在 → 404（人工只能改判已有候选，不凭空造行）；行已存在 →
     * 覆盖 verdict/rationale/source=manual，lastModified bump（同步水位）。
     */
    @PostMapping("/decide/{gid}")
    fun decide(
        @PathVariable gid: Long,
        @Valid @RequestBody request: TriageDecideRequest,
    ): ResponseEntity<*> {
        val existing = triageRepository.findByGid(gid)
            ?: return errorEnvelope(HttpStatus.NOT_FOUND, "CANDIDATE_NOT_FOUND", "候选不存在: gid=$gid")
        if (existing.deleted) {
            return errorEnvelope(HttpStatus.BAD_REQUEST, "CANDIDATE_DELETED", "候选已删除: gid=$gid")
        }
        val now = System.currentTimeMillis()
        existing.source = "manual"
        existing.verdict = request.verdict.uppercase()
        existing.rationale = request.reason?.take(512)
        existing.confidence = if (request.verdict.equals("ACCEPT", ignoreCase = true)) 1f else 0f
        existing.actedOn = null // 人工改判不自动触发下载（建议语义；下载走 /api/v1/download）
        existing.lastModified = syncClock.next()
        if (existing.username == null) existing.username = usernameProvider.currentUsername()
        triageRepository.save(existing)
        return ResponseEntity.ok(existing.toDto())
    }

    /** 手动批量判定：提交 LLM_TRIAGE 任务（202 + jobId；单活守卫 409）。 */
    @PostMapping("/run")
    fun run(): ResponseEntity<*> = try {
        val response: JobSubmitResponse = scheduler.runNow()
        ResponseEntity.status(HttpStatus.ACCEPTED).body(response)
    } catch (e: IllegalStateException) {
        errorEnvelope(HttpStatus.CONFLICT, "LLM_TRIAGE_RUNNING", e.message ?: "已有 LLM 判定任务进行中")
    }

    /**
     * LLM 连通测试（计划 §3.1）：一次极小 completion，验证 base_url/model/
     * api_key/system_prompt 配置可用。形状对齐 ProxyController /test：
     * 永远 200，成败经 {success, latencyMs, error} 表达。
     *
     * 测试 prompt 用固定小样本（不花用户候选的配额语义——但确实花一次
     * API 调用，故仅手动触发）。verdict 解析成功（含 SKIP 兜底）即算连通。
     */
    @PostMapping("/test")
    fun test(): ResponseEntity<TriageTestResponse> {
        val start = System.currentTimeMillis()
        return try {
            val result = llmClient.complete(
                systemPrompt = "",
                userPrompt = "连通测试：请只输出 {\"verdict\":\"accept\",\"confidence\":1.0,\"matched\":[],\"reason\":\"test\"}",
            )
            val latency = System.currentTimeMillis() - start
            val ok = result.error == null
            ResponseEntity.ok(
                TriageTestResponse(
                    success = ok,
                    latencyMs = latency,
                    error = result.error ?: "",
                ),
            )
        } catch (e: Exception) {
            ResponseEntity.ok(
                TriageTestResponse(
                    success = false,
                    latencyMs = System.currentTimeMillis() - start,
                    error = e.message ?: e.javaClass.simpleName,
                ),
            )
        }
    }

    // ── 内部 ──

    /** state 查询参数 → 落库 verdict 过滤值（null = 不过滤=all）。 */
    private fun String.toVerdictFilter(): StateFilter = when (trim().lowercase()) {
        "", "all" -> StateFilter(valid = true, verdict = null)
        "pending" -> StateFilter(verdict = "PENDING")
        "accepted", "accept" -> StateFilter(verdict = "ACCEPT")
        "rejected", "reject" -> StateFilter(verdict = "REJECT")
        "skip" -> StateFilter(verdict = "SKIP")
        else -> StateFilter(valid = false)
    }

    /**
     * state 参数的解析结果。
     *
     * 用三元结构而非 `String?`：`null` 既可能是「all（无 verdict 过滤）」也可能是
     * 「非法值」，两者语义相反，单值无法区分。
     */
    private data class StateFilter(val valid: Boolean = true, val verdict: String? = null)

    /** triage_decision 行 → 收件箱 DTO（与功能① SubscriptionController 同形）。 */
    private fun TriageDecisionEntity.toDto() = CandidateDto(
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
