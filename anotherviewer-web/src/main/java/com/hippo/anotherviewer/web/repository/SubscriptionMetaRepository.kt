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
     * 某一元数据层级的行数（`list` = 待详情补全，`detail` = 已补全）。
     *
     * 旧库升级后 `meta_level` 为 NULL 的行语义等同 `list`（尚未补详情）。
     * NULL 只归入 `list`，否则 `detail`/`failed` 会把旧行也算进去。
     */
    @Query(
        """
        SELECT COUNT(m) FROM SubscriptionMetaEntity m
        WHERE m.metaLevel = :level OR (:level = 'list' AND m.metaLevel IS NULL)
        """,
    )
    fun countByMetaLevel(@Param("level") level: String): Long

    /**
     * 待补详情页的缓存行（新的优先）。
     *
     * 每轮取一批；处理成功的行 `metaLevel` 变为 `detail`，自动退出本查询；
     * 连续失败达上限的行变为 `failed`，同样退出，不会无限重试。
     */
    @Query(
        """
        SELECT m FROM SubscriptionMetaEntity m
        WHERE (m.metaLevel IS NULL OR m.metaLevel = 'list')
          AND m.token IS NOT NULL
          AND m.token <> ''
        ORDER BY m.firstSeenAt DESC, m.id DESC
        """,
    )
    fun findPendingDetail(pageable: Pageable): Page<SubscriptionMetaEntity>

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

    /**
     * 待「判定层」评分的缓存行（2026-12-13）。
     *
     * 判定层 = 用完整元数据给候选打分并决定是否入下载队列，与列表层规则判定
     * 解耦。已评分（`triage_decision.score` 非空）的行退出本查询；只处理启用
     * 规则名下的行（规则停用则暂停评分，重新启用后自动续上）。
     *
     * 排序：已补详情的优先（分数依据更全），同层内按首次见到时间倒序。
     */
    @Query(
        """
        SELECT m FROM SubscriptionMetaEntity m
        WHERE NOT EXISTS (
            SELECT 1 FROM TriageDecisionEntity t
            WHERE t.gid = m.gid AND t.score IS NOT NULL
        )
          AND EXISTS (
            SELECT 1 FROM SubscriptionRuleEntity r
            WHERE r.id = m.subscriptionId AND r.enabled = true AND r.deleted = false
        )
        ORDER BY CASE WHEN m.metaLevel = 'detail' THEN 0 ELSE 1 END, m.firstSeenAt DESC, m.id DESC
        """,
    )
    fun findPendingJudgment(pageable: Pageable): Page<SubscriptionMetaEntity>
}
