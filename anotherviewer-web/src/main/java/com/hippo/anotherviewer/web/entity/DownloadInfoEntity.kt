package com.hippo.anotherviewer.web.entity

import jakarta.persistence.*

@Entity
@Table(
    name = "download_info",
    indexes = [
        // H-3/W4: 同步 pull 派生查询的 (username, last_modified) 复合索引；ddl-auto: update 自动建索引
        Index(name = "idx_download_username_lm", columnList = "username, last_modified"),
        // findByGid / deleteByGid
        Index(name = "idx_download_gid", columnList = "gid"),
        // findByLabel（按标签过滤下载列表）
        Index(name = "idx_download_label", columnList = "label"),
        // findByState（下载状态机轮询热路径）
        Index(name = "idx_download_state", columnList = "state"),
    ],
)
class DownloadInfoEntity : GalleryInfoBase() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    @Column(nullable = false)
    var state: Int = 0

    /** Human-readable failure/cancel reason; null while the task is healthy. */
    @Column(length = 1024)
    var error: String? = null

    @Column(nullable = false)
    var legacy: Int = 0

    @Column(nullable = false)
    var total: Int = 0

    @Column(nullable = false)
    var done: Int = 0

    @Column(nullable = false)
    var time: Long = 0

    @Column(nullable = false)
    var lastModified: Long = 0

    @Column(nullable = false)
    var deleted: Boolean = false

    @Column(length = 256)
    var username: String? = null

    @Column(nullable = false)
    var label: Int = 0

    @Column(length = 1024)
    var downloadDir: String? = null

    /**
     * 入队来源：true=订阅/服务端规则自动下载；false=用户手动、App/设备推送、导入或历史行。
     * 仅由服务端按调用路径写入（HTTP 交互添加/订阅自动入队/同步合并）；旧端与历史数据
     * 缺省 false（手动）。列名 is_auto，SQLite NOT NULL 带默认值以兼容 ddl-auto=update 加列。
     */
    @Column(name = "is_auto", nullable = false, columnDefinition = "integer default 0")
    var auto: Boolean = false
}
