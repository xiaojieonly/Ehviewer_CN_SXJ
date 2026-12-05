package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.entity.GalleryTagsEntity
import com.hippo.anotherviewer.web.repository.GalleryTagsRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 画廊标签落库（`gallery_tags` 表）——全库唯一写入口。
 *
 * 为什么需要它：`gallery_tags` 此前只有 import 路径会写（[EhImportService]），
 * 运行时零写入，于是详情页标签永远空白；而站点 API 的 `tags` 数组本来就带
 * `namespace:tag` 形态的完整数据。列表/详情/回填三条路径统一走本服务：
 * 解析 namespace、整组替换（先删后插，避免同一 gid 重复堆积）。
 *
 * 只做标签表，不碰 `*_info.simpleTags` 汇总列——那列的语义是「未分词的简单标签
 * 串」，由调用方按自己的空值策略决定是否写。
 */
@Service
class GalleryTagService(
    private val galleryTagsRepository: GalleryTagsRepository,
) {
    /**
     * 用 [rawTags]（形如 `language:chinese`，无冒号则视为无 namespace）整体替换
     * [gid] 的标签行。空/null 输入视为「无标签」，会清空既有行。
     */
    @Transactional
    fun replaceTags(gid: Long, rawTags: Collection<String>?) {
        galleryTagsRepository.deleteByGid(gid)
        if (rawTags.isNullOrEmpty()) return
        val rows = rawTags.mapNotNull { raw ->
            val tag = raw.trim()
            if (tag.isEmpty()) return@mapNotNull null
            val sep = tag.indexOf(':')
            if (sep > 0 && sep < tag.length - 1) {
                GalleryTagsEntity().apply {
                    this.gid = gid
                    this.tag = tag.substring(sep + 1).trim()
                    this.tagNamespace = tag.substring(0, sep).trim()
                }
            } else {
                GalleryTagsEntity().apply {
                    this.gid = gid
                    this.tag = tag
                    this.tagNamespace = null
                }
            }
        }.filter { it.tag.isNotEmpty() }
        if (rows.isNotEmpty()) galleryTagsRepository.saveAll(rows)
    }

    /** 现有标签行数（回填统计用）。 */
    fun countByGid(gid: Long): Int = galleryTagsRepository.findByGid(gid).size
}
