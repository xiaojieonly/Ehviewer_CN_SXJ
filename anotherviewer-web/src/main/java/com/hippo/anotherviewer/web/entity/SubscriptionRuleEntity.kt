package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

/**
 * 自动订阅规则（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.2）。
 *
 * 一条规则 = 上游列表参数（params JSON，字段集与 QuickSearchEntity 相同）
 * + 服务端布尔规则引擎谓词（language/rating/category/keyword/uploader/tag）
 * + 刷新节流（intervalOverride）与运行水位（lastRunAt/lastResult/cursor）。
 *
 * 软删（deleted 墓碑）与 username 属主打戳沿用 quick_search/filter 的既有
 * 形态；username 只在写入口落（请求线程才有 SecurityContext），worker 线程
 * 只 bump lastModified。
 */
@Entity
@Table(
    name = "subscription_rule",
    indexes = [
        // (username, last_modified) 复合索引：与 quick_search/filter 同款的
        // 按属主增量拉取派生查询；ddl-auto: update 自动建索引
        Index(name = "idx_subscriptionrule_username_lm", columnList = "username, last_modified"),
        // findByName（订阅规则业务键查重）
        Index(name = "idx_subscriptionrule_name", columnList = "name"),
    ],
)
class SubscriptionRuleEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    /** 规则名（用户可读，业务键查重）。 */
    @Column(nullable = false, length = 256)
    var name: String = ""

    /** 规则种类：0=SUB_TAG 1=KEYWORD 2=TORRENT 3=TOPLIST（见 SubscriptionRuleKind）。 */
    @Column(nullable = false)
    var kind: Int = 0

    /**
     * 上游搜索参数 JSON（与 quick_search 同一字段集：keyword/category
     * （前端排除位掩码）/advanceSearch/minRating/pageFrom/pageTo/sort）。
     */
    @Column(columnDefinition = "TEXT")
    var params: String? = null

    /** 给 LLM 甄别（功能②）的补充说明；可空。 */
    @Column(length = 512)
    var llmHint: String? = null

    /** 总开关：关掉的规则调度器直接跳过。 */
    @Column(nullable = false)
    var enabled: Boolean = true

    /** 下载标签（写入 triage_decision 与自动下载行的 label）。 */
    @Column(nullable = false)
    var label: Int = 0

    /** 单规则刷新间隔覆盖（分钟）；null = 用全局 subscription.refresh_interval_minutes。 */
    @Column
    var intervalOverride: Int? = null

    /** 上次运行时刻（epoch millis，墙钟观测；水位走 lastModified）。 */
    @Column(nullable = false)
    var lastRunAt: Long = 0

    /** 上次运行结果摘要（可空，长度受限）。 */
    @Column(length = 1024)
    var lastResult: String? = null

    /** 分页游标水位（上次见到的 gid/token；可空）。 */
    @Column(length = 128)
    var cursor: String? = null

    @Column(nullable = false)
    var time: Long = 0

    @Column(nullable = false)
    var lastModified: Long = 0

    @Column(nullable = false)
    var deleted: Boolean = false

    @Column(length = 256)
    var username: String? = null
}

/** [SubscriptionRuleEntity.kind] 的取值枚举（Int 落库，避免 enum 映射）。 */
enum class SubscriptionRuleKind(val value: Int) {
    /** 订阅标签流：按 params.keyword（tag 语法）拉列表。 */
    SUB_TAG(0),

    /** 关键词搜索：MODE_NORMAL + f_search。 */
    KEYWORD(1),

    /**  torrent 类规则（保留给 TORRENT 参数形态）。 */
    TORRENT(2),

    /** 排行榜：toplist 流。 */
    TOPLIST(3),
    ;

    companion object {
        /** 越界值回落 null（控制器转 400 KIND_INVALID，不静默吞错）。 */
        fun fromValue(value: Int): SubscriptionRuleKind? =
            entries.firstOrNull { it.value == value }
    }
}