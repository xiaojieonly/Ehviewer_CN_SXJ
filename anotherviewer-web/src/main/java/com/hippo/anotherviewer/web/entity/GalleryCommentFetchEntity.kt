package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

/**
 * 评论抓取水位（`gallery_comment_fetch`）：一行 = 一个 gid 的评论最后一次成功抓取时间。
 *
 * 为什么单独一张表：`gallery_comment` 是评论正文本身，零评论的画廊在那边一行都没有，
 * 没有地方记「这个 gid 已经抓过了」。缺了这条记录，零评论的画廊每轮都会被重抓一遍。
 */
@Entity
@Table(name = "gallery_comment_fetch")
class GalleryCommentFetchEntity {
    @Id
    var gid: Long = 0

    /** 最后一次成功抓取时间（epoch 毫秒）。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var fetchedAt: Long = 0

    /** 最后失败时间（epoch 毫秒，0 = 没失败过），与 fetchedAt 一起做退避。 */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var failedAt: Long = 0
}
