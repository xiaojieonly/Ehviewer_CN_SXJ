package com.hippo.anotherviewer.web.feedback

import jakarta.persistence.*

/**
 * 规则转化观测行（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.2 L1）。
 *
 * 一行 = 「某条规则（或无从属）产生的某个 gid 上发生过某类用户行为」，[count]
 * 是命中次数（同一 tuple 重复发生时自增，不做去重——这里是行为频次而非唯一性
 * 约束）。[ruleId] 可空：null 表示该 gid 没有可归因的判定行（手工下载/浏览），
 * 仍要留痕，否则无规则来源的行为完全不可见。
 *
 * 本表是**只增不改语义的观测表**：不参与同步 pull 的合并仲裁（没有对应的
 * App 端实体），所以 [lastModified] 只借用 SyncClock 的单调性做审计排序，
 * 不当作同步水位用。[deleted] 仅为将来清理预留，读取路径一律按 tombstone
 * 过滤（与全库口径一致）。
 *
 * username 只在插入时落（请求线程才有 SecurityContext；worker 线程回落
 * "default"，单用户部署下无歧义，见 ADR-0001）。
 */
@Entity
@Table(
    name = "rule_stat",
    indexes = [
        // upsert 业务键（ruleId + gid + actionType）与按规则聚合统计的主索引；
        // ddl-auto: update 自动建表建索引。
        Index(name = "idx_rulestat_rule_gid_action", columnList = "rule_id, gid, action_type"),
        // (username, last_modified)：与全库同款的属主 + 审计排序派生查询。
        Index(name = "idx_rulestat_username_lm", columnList = "username, last_modified"),
    ],
)
class RuleStatEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    /** 归属规则 id（triage_decision.subscription_id）；null = 无规则归因（手工行为）。 */
    @Column(name = "rule_id")
    var ruleId: Long? = null

    /** 画廊 id。批量（无 gid 解析）计数行用 [FeedbackService.BULK_GID]。 */
    @Column(nullable = false)
    var gid: Long = 0

    /** 行为类型：DOWNLOADED / FAVORITED / READ / BOOKMARKED / IGNORED（见 [FeedbackService]）。 */
    @Column(nullable = false, length = 32)
    var actionType: String = ""

    /** 命中次数（同一 tuple 重复发生时自增）。 */
    @Column(nullable = false)
    var count: Int = 1

    /** 首次观测时刻（epoch millis，墙钟）。 */
    @Column(nullable = false)
    var firstSeenAt: Long = 0

    /** 最近观测时刻（epoch millis，墙钟）。 */
    @Column(nullable = false)
    var lastSeenAt: Long = 0

    /** 审计排序水位（SyncClock 单调戳，非同步水位）。 */
    @Column(nullable = false)
    var lastModified: Long = 0

    @Column(length = 256)
    var username: String? = null

    @Column(nullable = false)
    var deleted: Boolean = false
}
