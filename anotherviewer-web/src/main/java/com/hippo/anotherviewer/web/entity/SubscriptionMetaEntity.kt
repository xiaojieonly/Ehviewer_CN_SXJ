package com.hippo.anotherviewer.web.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table

/**
 * 订阅流里见过的条目元数据（本地缓存）。
 *
 * ## 为什么单独建表
 *
 * 现有两张表都不合适：
 * - `subscription_seen` 只记 gid（判重水位），不带任何元数据；
 * - `triage_decision` 只在**判定之后**写，且带 verdict/rationale 等判定结果。
 *
 * 用户要的是「先把元数据全抓下来，再慢慢筛」：拉取与判定解耦后，可以先把订阅流
 * 翻完（慢、受 EH 请求频率限制），然后离线反复用不同规则评估同一批数据，
 * 不必为每次试规则重新请求 EH。
 *
 * ## 与判定的关系
 *
 * 本表只存事实（标题/标签/分类/评分/页数/上传者/发布时间），不存判断。
 * 判定仍写 `triage_decision`（按 gid 缓存），两者通过 [gid] 关联。
 *
 * ## 数据完整性
 *
 * 列表页只带标签预览子集，所以 [simpleTags] 可能是「部分标签」而非全量。
 * 判定方必须按三值逻辑处理「标签缺席 ≠ 标签不存在」。
 */
@Entity
@Table(
    name = "subscription_meta",
    indexes = [
        Index(name = "idx_submeta_gid", columnList = "gid", unique = true),
        Index(name = "idx_submeta_seen", columnList = "first_seen_at"),
    ],
)
class SubscriptionMetaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    /** EH 画廊 id（唯一：同一作品只缓存一行，后来的拉取只补空字段）。 */
    @Column(nullable = false)
    var gid: Long = 0

    @Column(length = 128)
    var token: String? = null

    @Column(length = 512)
    var title: String? = null

    @Column(length = 512)
    var titleJpn: String? = null

    @Column(length = 512)
    var thumb: String? = null

    /** 逗号分隔的 `namespace:tag`；可能只是列表页的预览子集。 */
    @Column(columnDefinition = "TEXT")
    var simpleTags: String? = null

    @Column
    var category: Int = 0

    @Column
    var rating: Float = 0f

    @Column
    var pages: Int = 0

    @Column(length = 256)
    var uploader: String? = null

    /** 原站发布时间串（`yyyy-MM-dd HH:mm`），追补按它判断截止。 */
    @Column(length = 64)
    var posted: String? = null

    /** 语言推断结果（simpleLanguage）。 */
    @Column(length = 32)
    var simpleLanguage: String? = null

    /** 详情页字段：体积（原样串，如 `123.4 MB`）。 */
    @Column(length = 32)
    var size: String? = null

    /** 详情页字段：收藏数。 */
    @Column
    var favoriteCount: Int? = null

    /** 详情页字段：种子数。 */
    @Column
    var torrentCount: Int? = null

    /**
     * 元数据层级：
     * - `list`：只有列表页元数据（标签可能只是预览子集），待详情补全；
     * - `detail`：已补全详情页字段（体积/收藏数/种子数/完整标签）；
     * - `failed`：连续抓取失败达到上限，不再重试（人工排查后可改回 `list`）。
     *
     * 可空是为了让 SQLite 的 `ALTER TABLE ADD COLUMN`（不可加 NOT NULL 列）
     * 能直接升级旧库；读取端把 NULL 视为 `list`。
     */
    @Column(length = 16)
    var metaLevel: String? = null

    /** 详情页最近一次成功抓取时刻（0 = 从未成功）。 */
    @Column
    var detailFetchedAt: Long? = null

    /** 详情页抓取连续失败次数（成功后清零）。 */
    @Column
    var detailAttempts: Int? = null

    /** 详情页最近一次尝试时刻。 */
    @Column
    var detailLastAttemptAt: Long? = null

    /** 第一次见到该条目的时刻。 */
    @Column(nullable = false)
    var firstSeenAt: Long = 0

    /** 最后一次从上游刷新的时刻（元数据可能被更新）。 */
    @Column(nullable = false)
    var lastSeenAt: Long = 0

    /** 来源规则 id（多个规则可能命中同一作品，保留首个）。 */
    @Column
    var subscriptionId: Long? = null

    @Column(length = 256)
    var username: String? = null
}
