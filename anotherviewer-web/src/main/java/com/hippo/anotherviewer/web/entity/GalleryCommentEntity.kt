package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

/**
 * 站点评论落库（`gallery_comment`）。
 *
 * 为什么需要它：评论此前只在「详情页直取」这一条路径上随 `GalleryDetail.comments`
 * 出现在响应里，**从不落库**；一旦改走本地详情（下载/历史/收藏行），评论就整个消失，
 * 且每次刷新都要再打一次上游。`CommentService` 那个内存表也不是站点评论——它是
 * 本地留言板，500 条上限、重启即空。
 *
 * 一行 = 一条站点评论。`(gid, comment_id)` 唯一：上游评论 id 稳定，重复抓取靠
 * upsert 收敛，不会堆重复行。
 */
@Entity
@Table(
    name = "gallery_comment",
    indexes = [
        // 详情打开时按 gid 整组读（listByGid 热路径）。
        Index(name = "idx_gallery_comment_gid", columnList = "gid"),
        // 上游评论 id 去重（同 gid 下唯一）。
        Index(name = "uk_gallery_comment_gid_cid", columnList = "gid, comment_id", unique = true),
    ],
)
class GalleryCommentEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    @Column(nullable = false)
    var gid: Long = 0

    /**
     * 上游评论 id。所有者评论（上传者自评）在上游同样是 0，因此额外用
     * [ownerComment] 区分——两条 0 号评论不能撞唯一键。
     */
    @Column(name = "comment_id", nullable = false, columnDefinition = "bigint default 0")
    var commentId: Long = 0

    /** 所有者（上传者）评论标记：gid 下最多一条，不参与 `(gid, comment_id)` 去重。 */
    @Column(name = "owner_comment", nullable = false, columnDefinition = "boolean default 0")
    var ownerComment: Boolean = false

    @Column(nullable = false, length = 256, columnDefinition = "varchar(256) default ''")
    var user: String = ""

    /** 评论正文（上游给的是 HTML 片段，原样保留）。 */
    @Column(columnDefinition = "TEXT")
    var comment: String? = null

    /** 上游发帖时间（epoch 毫秒）。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var postedAt: Long = 0

    @Column(nullable = false, columnDefinition = "int default 0")
    var score: Int = 0

    /** 最后编辑时间（epoch 毫秒，0 = 没编辑过）。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var lastEdited: Long = 0

    /** 本行最后一次抓取时间（epoch 毫秒），评论整组替换时统一打戳。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var fetchedAt: Long = 0
}
