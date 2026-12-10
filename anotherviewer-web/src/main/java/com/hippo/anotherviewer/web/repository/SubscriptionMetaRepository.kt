package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

/** 订阅流元数据缓存（[SubscriptionMetaEntity]）。 */
interface SubscriptionMetaRepository : JpaRepository<SubscriptionMetaEntity, Long> {

    fun findByGid(gid: Long): SubscriptionMetaEntity?

    fun countByGidIn(gids: Collection<Long>): Long

    /** 按首次见到时间倒序分页（最新的在前）。 */
    fun findAllByOrderByFirstSeenAtDesc(pageable: Pageable): Page<SubscriptionMetaEntity>

    /**
     * 缓存里带标签的行数。
     *
     * 用来回答「这份缓存够不够做标签筛选」：标签为空的行只能判 UNKNOWN。
     */
    @Query("SELECT COUNT(m) FROM SubscriptionMetaEntity m WHERE m.simpleTags IS NOT NULL AND m.simpleTags <> ''")
    fun countWithTags(): Long

    @Query("SELECT COUNT(m) FROM SubscriptionMetaEntity m")
    fun countAllRows(): Long

    /**
     * 未判定过的缓存行（离线批筛用）：按 gid 键集推进。
     *
     * `triage_decision` 按 gid 缓存判定，所以「缓存里但还没有判定」的行就是
     * 待筛队列。
     */
    @Query(
        """
        SELECT m FROM SubscriptionMetaEntity m
        WHERE m.gid > :afterGid
          AND NOT EXISTS (
            SELECT 1 FROM TriageDecisionEntity t WHERE t.gid = m.gid AND t.deleted = false
          )
        ORDER BY m.gid
        """,
    )
    fun findPendingEvaluation(
        @Param("afterGid") afterGid: Long,
        pageable: Pageable,
    ): Page<SubscriptionMetaEntity>
}
