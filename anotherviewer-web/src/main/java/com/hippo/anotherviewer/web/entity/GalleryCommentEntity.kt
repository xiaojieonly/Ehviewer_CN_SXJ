package com.hippo.anotherviewer.web.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table

/**
 * 一条站点评论（docs/plan-2026-12-06-comment-capture.md）。
 *
 * 评论是**元数据的一部分**：与 title/uploader/tags 一样从详情页解析、跟 gid 走、
 * 由巡检补齐。所以这里没有独立的排程表——候选直接来自 `download_info` /
 * `history_info` 的 `comments_checked_at` 水位，与元数据巡检同一套查询。
 *
 * `(gid, comment_id)` 唯一：上游评论 id 稳定，抓重复了就地更新而不是堆行。
 * 所有者评论在上游的 id 也是 0，与「解析不出 id」的评论撞键，用 [ownerComment]
 * 参与区分（`keyOf` 把所有者映成 `"owner"`）。
 *
 * 本地留言（`POST /comment/post`）也落这张表，`commentId` 取负数递减，不与上游撞。
 */
@Entity
@Table(
    name = "gallery_comment",
    indexes = [
        // 按 gid 读取（详情页渲染）与 `(gid, comment_id)` upsert 对齐。
        Index(name = "uk_gallery_comment_gid_cid", columnList = "gid, comment_id", unique = true),
    ],
)
class GalleryCommentEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    @Column(nullable = false, columnDefinition = "bigint default 0")
    var gid: Long = 0

    /** 上游评论 id；本地留言为负。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var commentId: Long = 0

    /** 是否上传者评论（上游 id 也是 0，靠它区分）。 */
    @Column(nullable = false, columnDefinition = "boolean default 0")
    var ownerComment: Boolean = false

    @Column(nullable = false, length = 256)
    var user: String = ""

    @Column(columnDefinition = "TEXT")
    var comment: String? = null

    /** 上游发布时间（毫秒）。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var postedAt: Long = 0

    @Column(nullable = false, columnDefinition = "bigint default 0")
    var score: Int = 0

    @Column(nullable = false, columnDefinition = "bigint default 0")
    var lastEdited: Long = 0

    @Column(nullable = false, columnDefinition = "bigint default 0")
    var fetchedAt: Long = 0
}
