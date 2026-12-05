package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

/**
 * 订阅增量去重水位（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * (subscriptionId, gid) 唯一：每轮列表解析出的新 gid 才成为候选，seen 行
 * 只增不删（规则删除后可随墓碑清理，本期不做级联）。firstSeenAt 记录
 * 首次见到该 gid 的时刻（墙钟观测）。
 */
@Entity
@Table(
    name = "subscription_seen",
    indexes = [
        // (subscription_id, gid) 唯一约束：增量去重的判重键；ddl-auto: update 自动建
        Index(name = "uk_subscriptionseen_sub_gid", columnList = "subscription_id, gid", unique = true),
    ],
)
class SubscriptionSeenEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    /** 所属订阅规则 id（subscription_rule.id）。 */
    @Column(name = "subscription_id", nullable = false)
    var subscriptionId: Long = 0

    /** 已见过的 gid。 */
    @Column(nullable = false)
    var gid: Long = 0

    /** 首次见到该 gid 的时刻（epoch millis，墙钟）。 */
    @Column(nullable = false)
    var firstSeenAt: Long = 0

    @Column(length = 256)
    var username: String? = null
}