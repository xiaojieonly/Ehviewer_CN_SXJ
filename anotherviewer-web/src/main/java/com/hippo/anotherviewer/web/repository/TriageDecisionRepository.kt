package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository

/**
 * 甄别判定记录仓库（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * 共享表：功能①（规则引擎，本 agent）与功能②（LLM 甄别）都读写。
 * findByGid 是缓存命中查询（同一 gid 已有判定行则跳过重判）。
 */
interface TriageDecisionRepository : JpaRepository<TriageDecisionEntity, Long> {
    /** gid 级缓存命中：该 gid 是否已有判定行。 */
    fun findByGid(gid: Long): TriageDecisionEntity?

    /** gid 批量预检（轮内防重复插入）。 */
    fun findByGidIn(gids: Collection<Long>): List<TriageDecisionEntity>

    /** 收件箱视图（候选列表）：按属主分页，createdAt 倒序。 */
    fun findByUsernameAndDeletedFalseOrderByCreatedAtDesc(username: String, pageable: Pageable): Page<TriageDecisionEntity>

    fun findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(
        username: String,
        verdict: String,
        pageable: Pageable,
    ): Page<TriageDecisionEntity>

    /** 计数（收件箱角标）。 */
    fun countByUsernameAndVerdictAndDeletedFalse(username: String, verdict: String): Long

    /** 同步派生查询：按属主增量拉取（(username,last_modified) 索引）。 */
    fun findByUsernameAndLastModifiedGreaterThan(username: String, lastModified: Long): List<TriageDecisionEntity>

    /**
     * 行为反馈闭环（§4.2 L1）：按规则批量取判定行，一次折出转化率分母，
     * 避免逐规则 N+1（调用方按 verdict/subscriptionId 自行过滤）。
     */
    fun findBySubscriptionIdInAndDeletedFalse(subscriptionIds: Collection<Long>): List<TriageDecisionEntity>
}