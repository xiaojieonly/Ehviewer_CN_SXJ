package com.hippo.anotherviewer.web.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

/**
 * 元数据巡检（docs/plan-2026-12-06-metadata-repair.md）请求/响应契约。
 *
 * 巡检只补**空位**：titleJpn/uploader/pages/tags/category 等字段在本地为空、
 * 为 0 或与 title 重复时，按 gdata 返回值填回；已有值从不覆盖（title 例外：
 * 仅打码标题 `#gid` 会被真实标题替换）。因此重复执行是幂等的。
 */

/** POST /api/v1/metadata/repair 请求体。 */
data class MetadataRepairRequest(
    /** downloads | history | all（缺省 all）。 */
    val scope: String? = null,
    /** >0 = 只补最近 N 天改过的行；0/缺省 = 全库。 */
    @field:Min(0, message = "sinceDays must be non-negative")
    @field:Max(3650, message = "sinceDays must be at most 3650")
    val sinceDays: Int? = null,
    /** true = 只统计不落库。 */
    val dryRun: Boolean = false,
    /** >0 = 只处理前 N 条候选（抽样用）。 */
    @field:Min(0, message = "limit must be non-negative")
    @field:Max(100000, message = "limit must be at most 100000")
    val limit: Int? = null,
)

/** 一次巡检的统计（Job.result / 预览响应）。 */
data class MetadataRepairStatsDto(
    val rowsExamined: Int,
    val rowsChanged: Int,
    /** 字段名 → 实际补全条数（titleJpn/uploader/rating/pages/category/tags/title）。 */
    val fields: Map<String, Int>,
    val missingToken: Int,
    val notFound: Int,
    val keyRejected: Int,
    val requests: Int,
    val blocked: Boolean,
    val dryRun: Boolean,
)

/** GET /api/v1/metadata/status：巡检开关、节奏、水位与当前候选量。 */
data class MetadataStatusDto(
    val enabled: Boolean,
    val intervalMinutes: Long,
    val lookbackDays: Long,
    val lastScan: Long?,
    val lastResult: String?,
    val running: Boolean,
    val downloadCandidates: Long,
    val historyCandidates: Long,
    /**
     * 评论：没有独立开关（它是元数据的一部分），只有独立的刷新窗口与到期量。
     * 到期量单列，因为评论撞在同一个巡检里、是最贵的那部分。
     */
    val commentRefreshDays: Long = 7,
    val commentCandidates: Long = 0,
)
