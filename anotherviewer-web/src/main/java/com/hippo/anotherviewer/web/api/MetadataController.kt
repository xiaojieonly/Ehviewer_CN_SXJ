package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.dto.MetadataRepairRequest
import com.hippo.anotherviewer.web.dto.MetadataRepairStatsDto
import com.hippo.anotherviewer.web.dto.MetadataStatusDto
import com.hippo.anotherviewer.web.metadata.MetadataRepairScheduler
import com.hippo.anotherviewer.web.service.MetadataRepairService
import com.hippo.anotherviewer.web.service.ServerConfigService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 元数据巡检端点（docs/plan-2026-12-06-metadata-repair.md §5）。
 *
 * - GET  /status          开关/节奏/水位 + 当前候选量（状态卡）。
 * - GET  /preview         同步限流 dry-run 抽样，供 UI 先确认量级。
 * - POST /repair          提交 METADATA_REPAIR 任务（202 + jobId；同 type 单活 → 409）。
 *
 * 开关与节奏走既有 PUT /api/v1/settings 的 metadata 段，不另开端点。
 */
@RestController
@RequestMapping("/api/v1/metadata")
class MetadataController(
    private val scheduler: MetadataRepairScheduler,
    private val repairService: MetadataRepairService,
    private val serverConfig: ServerConfigService,
) {

    @GetMapping("/status")
    fun status(): ResponseEntity<MetadataStatusDto> {
        val lookbackDays = serverConfig
            .getLong(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, 7L)
            .coerceIn(0L, 365L)
        val since = if (lookbackDays <= 0) 0L else System.currentTimeMillis() - lookbackDays * 86_400_000L
        val lastScan = serverConfig.getLong(ServerConfigService.KEY_METADATA_LAST_SCAN, 0L)
        return ResponseEntity.ok(
            MetadataStatusDto(
                enabled = serverConfig.getBoolean(ServerConfigService.KEY_METADATA_ENABLED, false),
                intervalMinutes = scheduler.effectiveIntervalMinutes(),
                lookbackDays = lookbackDays,
                lastScan = lastScan.takeIf { it > 0 },
                lastResult = serverConfig.get(ServerConfigService.KEY_METADATA_LAST_RESULT).takeIf { it.isNotBlank() },
                // running 由前端轮询 active job 判断，这里只给静态配置快照。
                running = false,
                downloadCandidates = repairService.countCandidates(MetadataRepairService.Scope.DOWNLOADS, since),
                historyCandidates = repairService.countCandidates(MetadataRepairService.Scope.HISTORY, since),
                // 评论没有独立开关，只有窗口与到期量；窗口按自身天数算，与回看无关。
                commentRefreshDays = scheduler.effectiveCommentRefreshDays(),
                commentCandidates = scheduler.commentOverview(MetadataRepairService.Scope.ALL)["due"] as? Long ?: 0L,
            ),
        )
    }

    /**
     * 第一段：同步 dry-run 抽样。默认 100 条（4 批 ≈ 4s），返回值即「跑全量会改多少」
     * 的量级参考；dry-run 不写库也不推进水位。
     */
    @GetMapping("/preview")
    fun preview(
        @RequestParam(defaultValue = "all") scope: String,
        @RequestParam(required = false) sinceDays: Int?,
        @RequestParam(defaultValue = "100") limit: Int,
    ): ResponseEntity<*> {
        val parsed = try {
            MetadataRepairScheduler.parseScope(scope)
        } catch (e: IllegalArgumentException) {
            return errorEnvelope(HttpStatus.BAD_REQUEST, "SCOPE_INVALID", e.message ?: "scope 非法")
        }
        val sample = limit.coerceIn(1, 1000)
        return ResponseEntity.ok(scheduler.preview(parsed, sinceDays, sample))
    }

    /** 第二段：提交任务（dryRun=true 时可当全量预演）。 */
    @PostMapping("/repair")
    fun repair(@Valid @RequestBody request: MetadataRepairRequest): ResponseEntity<*> = try {
        ResponseEntity.status(HttpStatus.ACCEPTED).body(scheduler.runNow(request))
    } catch (e: IllegalArgumentException) {
        errorEnvelope(HttpStatus.BAD_REQUEST, "SCOPE_INVALID", e.message ?: "scope 非法")
    } catch (e: IllegalStateException) {
        errorEnvelope(HttpStatus.CONFLICT, "METADATA_REPAIR_RUNNING", e.message ?: "已有巡检任务进行中")
    }

    /** 预览的返回类型占位（控制器泛型擦除，仅文档用）。 */
    @Suppress("unused")
    private val previewType = MetadataRepairStatsDto::class
}
