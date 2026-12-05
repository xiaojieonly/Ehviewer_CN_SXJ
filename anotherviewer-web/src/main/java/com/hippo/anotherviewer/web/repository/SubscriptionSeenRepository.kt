package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.SubscriptionSeenEntity
import org.springframework.data.jpa.repository.JpaRepository

/**
 * 订阅增量去重水位仓库（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * existsBySubscriptionIdAndGid 是每轮候选判重的热路径（(subscription_id,gid)
 * 唯一索引命中）。
 */
interface SubscriptionSeenRepository : JpaRepository<SubscriptionSeenEntity, Long> {
    /** 候选判重：该规则是否已见过此 gid。 */
    fun existsBySubscriptionIdAndGid(subscriptionId: Long, gid: Long): Boolean

    /** 该规则的全部已见 gid（轮内批量加载，防 N 次单查）。 */
    fun findBySubscriptionId(subscriptionId: Long): List<SubscriptionSeenEntity>

    /** 规则删除后的水位清理（本期由墓碑清理顺带调用）。 */
    fun deleteBySubscriptionId(subscriptionId: Long)
}