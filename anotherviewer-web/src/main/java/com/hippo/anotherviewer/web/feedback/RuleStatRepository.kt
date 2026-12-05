package com.hippo.anotherviewer.web.feedback

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

/**
 * 规则转化观测仓库（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2 L1）。
 *
 * 检索面按「四元组业务键 + 规则 + gid」设计：四元组派生查询供
 * [FeedbackService.recordUserAction] upsert 命中，规则/gid 派生查询供统计与
 * 收件箱侧引用。
 */
interface RuleStatRepository : JpaRepository<RuleStatEntity, Long> {
    /** upsert 命中（有规则归因）。 */
    fun findByRuleIdAndGidAndActionType(ruleId: Long, gid: Long, actionType: String): RuleStatEntity?

    /** upsert 命中（无规则归因，rule_id IS NULL）。 */
    fun findByRuleIdIsNullAndGidAndActionType(gid: Long, actionType: String): RuleStatEntity?

    /** 规则维度全量行（统计用；调用方过滤 deleted/tombstone）。 */
    fun findByRuleId(ruleId: Long): List<RuleStatEntity>

    /** 规则 + 行为类型（"该规则下载转化了多少"一类定点查询）。 */
    fun findByRuleIdAndActionType(ruleId: Long, actionType: String): List<RuleStatEntity>

    /** 多规则批量（统计一次取全量，避免逐规则 N+1）。 */
    fun findByRuleIdIn(ruleIds: Collection<Long>): List<RuleStatEntity>

    /** gid 维度（该画廊的全部行为留痕）。 */
    fun findByGid(gid: Long): List<RuleStatEntity>

    /** 批量 gid（round 内防 N 次查询）。 */
    fun findByGidIn(gids: Collection<Long>): List<RuleStatEntity>

    /** 同步增量派生的同款（同步拉取恒 since=0，故不过滤 lastModified=0 合法行）。 */
    fun findByUsernameAndLastModifiedGreaterThan(username: String, lastModified: Long): List<RuleStatEntity>

    /** 审计水位初始化预留（当前未接入 SyncClock，供后续清理任务使用）。 */
    @Query("SELECT COALESCE(MAX(e.lastModified), 0) FROM RuleStatEntity e")
    fun maxLastModified(): Long
}
