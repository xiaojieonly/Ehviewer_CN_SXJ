package com.hippo.anotherviewer.web.config

import jakarta.annotation.PostConstruct
import jakarta.persistence.EntityManagerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/**
 * 元数据巡检戳列索引兜底（P2-7）：download_info / history_info 的
 * findMetadataGapsAfter / countCommentGaps 按 metadata_checked_at /
 * comments_checked_at 过滤，无索引时全表扫（order by id 只能吃 PK）。
 * 与 [GalleryTagsIndexInitializer] 同理：ddl-auto=update 不会给已存在的表
 * 补建索引，存量库靠启动时 `CREATE INDEX IF NOT EXISTS`（SQLite 支持，幂等）
 * 补齐；新装库的索引由实体 @Table(indexes=...) 建表时带上，此处的
 * IF NOT EXISTS 与之互不冲突。
 *
 * 同一份 SQL 另存档于 resources/db/migration/20261226_metadata_stamp_indexes.sql，
 * 供不重启服务时用 sqlite3 手动对生产库应用；两处必须保持同步。
 */
@Component
class MetadataStampIndexInitializer(
    private val jdbcTemplate: JdbcTemplate,
    // 构造注入 EMF 仅为止排序：强制 Hibernate schema 初始化（建表）先于
    // 本 @PostConstruct，否则全新库上建索引会撞 no such table。
    entityManagerFactory: EntityManagerFactory,
) {

    @PostConstruct
    fun createStampIndexes() {
        CREATE_INDEX_SQL.forEach(jdbcTemplate::execute)
    }

    companion object {
        val CREATE_INDEX_SQL = listOf(
            "CREATE INDEX IF NOT EXISTS idx_download_metadata_checked ON download_info(metadata_checked_at)",
            "CREATE INDEX IF NOT EXISTS idx_download_comments_checked ON download_info(comments_checked_at)",
            "CREATE INDEX IF NOT EXISTS idx_history_metadata_checked ON history_info(metadata_checked_at)",
            "CREATE INDEX IF NOT EXISTS idx_history_comments_checked ON history_info(comments_checked_at)",
        )
    }
}
