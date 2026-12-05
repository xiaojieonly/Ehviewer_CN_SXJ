package com.hippo.anotherviewer.web.entity

import jakarta.persistence.Column
import jakarta.persistence.MappedSuperclass

@MappedSuperclass
abstract class GalleryInfoBase {
    @Column(nullable = false)
    var gid: Long = 0

    @Column(nullable = false, length = 128)
    var token: String = ""

    @Column(length = 512)
    var title: String? = null

    @Column(length = 512)
    var titleJpn: String? = null

    @Column(length = 2048)
    var thumb: String? = null

    @Column(nullable = false)
    var category: Int = 0

    @Column(length = 64)
    var posted: String? = null

    @Column(length = 256)
    var uploader: String? = null

    @Column(nullable = false)
    var rating: Float = 0f

    @Column(nullable = false)
    var rated: Boolean = false

    @Column(length = 512)
    var simpleLanguage: String? = null

    @Column(columnDefinition = "TEXT")
    var simpleTags: String? = null

    @Column(nullable = false)
    var thumbWidth: Int = 0

    @Column(nullable = false)
    var thumbHeight: Int = 0

    @Column(nullable = false)
    var spanSize: Int = 0

    @Column(nullable = false)
    var spanIndex: Int = 0

    @Column(nullable = false)
    var spanGroupIndex: Int = 0

    @Column(nullable = false)
    var favoriteSlot: Int = -2

    @Column(length = 256)
    var favoriteName: String? = null

    @Column(nullable = false)
    var pages: Int = 0

    /**
     * 元数据巡检最后检查时间（毫秒）。0 = 从未检查。
     *
     * 与 [pages] 等业务列无关，只被 MetadataRepairService 用作节流水位：候选查询
     * 取「从没查过（0）／已过重试期／本次窗口内又变动过」的行。上游本来就没有
     * title_jpn、或 token 已失效的行补不上任何字段，若不做这个水位就会每轮都重新
     * 变候选、反复打必然失败的请求。
     *
     * `columnDefinition` 里的 `default 0` 是给 SQLite 的：`ddl-auto=update` 下
     * `alter table ... add column ... not null` 必须带默认值，否则建不出来（也就
     * 没这个列），且已有行会被留成 NULL 而永远进不了候选。
     */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var metadataCheckedAt: Long = 0

    /**
     * 评论最后抓取时间（毫秒）。0 = 从未抓过。
     *
     * 评论是元数据的一部分（同一趟详情页就能一起拿全），但刷新节奏比字段快
     * （字段几乎不变，评论会来新的），所以单独一个水位而不是复用
     * [metadataCheckedAt]：两者都在、互不节流对方。
     */
    @Column(nullable = false, columnDefinition = "bigint default 0")
    var commentsCheckedAt: Long = 0
}
