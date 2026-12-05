package com.hippo.anotherviewer.web.dto

import com.hippo.anotherviewer.web.service.Job

/**
 * 统一后台任务契约（方案 plan-2026-08-06 附录 A1/A2）。
 *
 * [JobType] 枚举同时是 GET /api/v1/jobs/active 的 type 参数取值；
 * [JobSubmitResponse] 是所有异步提交端点的 202 响应体。
 */
enum class JobType {
    IMPORT, EXPORT, RESTORE, CACHE_CLEAR, REVERIFY,
    // 自动订阅（docs/plan-2026-11-29-autoharvest-llm-triage.md §2/§3）：
    // SUBSCRIPTION_REFRESH = 定时/手动拉取 EH 列表并按规则引擎分流的候选入库；
    // LLM_TRIAGE = 对候选跑 OpenAI 兼容模型判定（accept/reject）。两者都走
    // JobService 单活 + STOMP /topic/jobs 进度，不新增 WS topic。
    SUBSCRIPTION_REFRESH, LLM_TRIAGE,
    // 元数据巡检（docs/plan-2026-12-06-metadata-repair.md §3）：按 gdata 批量
    // 补 titleJpn/tags/uploader 等残缺字段，dry-run 与落库同一 worker 实现。
    METADATA_REPAIR,
    // 评论抓取巡检（docs/plan-2026-12-06-comment-capture.md §3）：按 gid 打详情页
    // `?hc=1` 整组抓取评论落库，手动全量刷新也走这条。
    COMMENT_REFRESH
}
// REVERIFY：文件完整性 W0 契约（contracts/openapi.yaml JobType 枚举）已声明、
// Wave 3 落地的整本复验任务——POST /api/v1/integrity/reverify/{gid} 提交
// （S6），worker 调 DownloadService.reverifyGallery（S7），终态 result 为
// ReverifyStats。

enum class JobState {
    PENDING, RUNNING, COMPLETED, FAILED
}

/** 202 提交响应：异步端点立即返回 jobId + 初始状态。 */
data class JobSubmitResponse(
    val jobId: String,
    val state: JobState,
)

/** Job 的 JSON 视图（percent 由 processed/total 计算，total<=0 时为 0）。 */
data class JobDto(
    val jobId: String,
    val type: JobType,
    val state: JobState,
    val stage: String?,
    val percent: Double,
    val processed: Long,
    val total: Long,
    val startedAt: Long?,
    val completedAt: Long?,
    val error: String?,
    val result: Any?,
)

fun Job.toDto(): JobDto = JobDto(
    jobId = jobId,
    type = type,
    state = state,
    stage = stage,
    percent = if (total <= 0) 0.0 else (processed.toDouble() / total * 100).coerceIn(0.0, 100.0),
    processed = processed,
    total = total,
    startedAt = startedAt,
    completedAt = completedAt,
    error = error,
    result = result,
)
