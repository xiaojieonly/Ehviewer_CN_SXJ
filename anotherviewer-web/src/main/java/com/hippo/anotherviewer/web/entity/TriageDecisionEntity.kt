package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

/**
 * 甄别判定记录（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * 功能①（规则引擎）与功能②（LLM 甄别）共享的判定表：每条 gid 一行，
 * source 标记判定来源（rule=服务端规则引擎 / llm=模型判定 / manual=用户裁决），
 * verdict 为判定结果。actedOn 指向真正落地的下载行 id（download_info.id）。
 *
 * 注意：本表由本 agent 建（实体文件归本功能所有），LLM 甄别（功能②）的
 * 服务代码 import 本实体与 TriageDecisionRepository——字段集冻结，改动需
 * 与功能②协调。
 */
@Entity
@Table(
    name = "triage_decision",
    indexes = [
        // (username, last_modified) 复合索引：按属主增量拉取派生查询
        Index(name = "idx_triagedecision_username_lm", columnList = "username, last_modified"),
        // findByGid / gid 级缓存命中查询（同一 gid 的判定行查重）
        Index(name = "idx_triagedecision_gid", columnList = "gid"),
    ],
)
class TriageDecisionEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    /** 画廊 gid（业务键）。 */
    @Column(nullable = false)
    var gid: Long = 0

    /** 画廊 token（下载参数；与 gid 一起唯一定位一条画廊）。 */
    @Column(length = 128)
    var token: String? = null

    @Column(length = 512)
    var title: String? = null

    @Column(length = 512)
    var titleJpn: String? = null

    /** 封面缩略图（站点绝对 URL；收件箱展示用，可空）。 */
    @Column(length = 512)
    var thumb: String? = null

    /** 简单标签（逗号连接；与 simpleTags 数组的落库形态对齐）。 */
    @Column(columnDefinition = "TEXT")
    var simpleTags: String? = null

    @Column(nullable = false)
    var category: Int = 0

    @Column(nullable = false)
    var rating: Float = 0f

    @Column(nullable = false)
    var pages: Int = 0

    /** 判定来源：rule（服务端规则引擎）/ llm（模型判定）/ manual（用户裁决）。 */
    @Column(nullable = false, length = 32)
    var source: String = "rule"

    /** 判定结果：ACCEPT / REJECT / SKIP / PENDING。 */
    @Column(nullable = false, length = 16)
    var verdict: String = "PENDING"

    /** 置信度（0..1；规则判定可给 1.0）。 */
    @Column(nullable = false)
    var confidence: Float = 0f

    /**
     * 元数据综合评分（0..1，2026-12-13 判定层引入）。
     *
     * 判定层用完整元数据（页数/收藏数/评分/新鲜度）给候选打分，下载队列按分数
     * 从高到低消费；null = 尚未被判定层评过（旧行或非订阅链路）。
     */
    @Column
    var score: Float? = null

    /** 判定理由（短文案，规则引擎的 reason / LLM 的 rationale）。 */
    @Column(length = 512)
    var rationale: String? = null

    /** 模型名（source=llm 时记录；rule/manual 为 null）。 */
    @Column(length = 128)
    var model: String? = null

    /** 本次判定消耗的 token 数（source=llm 时记录）。 */
    @Column(nullable = false)
    var costTokens: Int = 0

    @Column(nullable = false)
    var createdAt: Long = 0

    /** 落地下载行 id（download_info.id）；未落地为 null。 */
    @Column
    var actedOn: Long? = null

    /** 所属规则 id（功能①写入；null = 非订阅链路产生）。 */
    @Column(name = "subscription_id")
    var subscriptionId: Long? = null

    @Column(length = 256)
    var username: String? = null

    @Column(nullable = false)
    var deleted: Boolean = false

    /** 同步水位（服务器打戳 SyncClock；本表不接 merge/pull，仅观测）。 */
    @Column(nullable = false)
    var lastModified: Long = 0
}
