package com.hippo.anotherviewer.web.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table

/**
 * 本地标签词库：`namespace:tag` → 中文译名。
 *
 * 为什么要一张表而不是每次打站点 `tagsuggest`：补全框每敲一个字都要候选，
 * 打站点既慢又要会话、站点抽风就整框没提示；而标签集合本身变化极慢（站点
 * 一天改不了几条），本地化后补全可离线、可瞬回、还能按中文反查（打"百合"
 * 出 `female:yuri`）——这是站点 tagsuggest 给不了的能力。
 *
 * 数据来自 EhTagTranslation 的 `db.text.json`（CC BY-NC-SA 3.0 CN），由
 * [com.hippo.anotherviewer.web.service.TagDictionaryService] 拉取并落地。
 * [tag] 存**去命名空间**的裸名、[tagNamespace] 单独存，与 `gallery_tags`
 * 的拆法一致，方便按 (namespace, tag) 建唯一约束做幂等 upsert。
 */
@Entity
@Table(
    name = "tag_dictionary",
    // 前缀补全按 tag 查；中文反查按 translated 查；两者都走 LIKE 'x%'，
    // 正常索引即柯用作前缀范围扫。
    indexes = [
        Index(name = "idx_tag_dictionary_tag", columnList = "tag"),
        Index(name = "idx_tag_dictionary_translated", columnList = "translated"),
        Index(name = "idx_tag_dictionary_ns_tag", columnList = "tag_namespace,tag", unique = true),
    ],
)
class TagDictionaryEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long = 0

    @Column(nullable = false, length = 64)
    var tagNamespace: String = ""

    @Column(nullable = false, length = 128)
    var tag: String = ""

    /** 中文译名；同一标签可能有多个译法，取数据库里的主名。 */
    @Column(nullable = false, length = 256)
    var translated: String = ""
}
