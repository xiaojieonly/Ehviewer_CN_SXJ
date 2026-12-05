package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import org.springframework.data.jpa.repository.JpaRepository

/**
 * 自动订阅规则仓库（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * 约定与 FilterRepository 同款：带 deleted 条件的查询仅供列表/回收站视图；
 * 调度器的 enabled 拉取不含 deleted 条件由调用方按业务需要组合。
 */
interface SubscriptionRuleRepository : JpaRepository<SubscriptionRuleEntity, Long> {
    /** 调度器入口：存活且启用的规则（单用户部署，无属主过滤）。 */
    fun findByEnabledTrueAndDeletedFalseOrderByIdAsc(): List<SubscriptionRuleEntity>

    /** 业务键查重（规则名唯一性校验）。 */
    fun findByName(name: String): SubscriptionRuleEntity?

    /** 墓碑复活查重（同 DownloadInfoRepository 复活语义）。 */
    fun findByNameAndDeletedTrue(name: String): SubscriptionRuleEntity?

    /** 规则列表（存活行，id 序）。 */
    fun findByDeletedFalseOrderByIdAsc(): List<SubscriptionRuleEntity>

    /** 同步派生查询：按属主增量拉取（(username,last_modified) 索引）。 */
    fun findByUsernameAndLastModifiedGreaterThan(username: String, lastModified: Long): List<SubscriptionRuleEntity>
}