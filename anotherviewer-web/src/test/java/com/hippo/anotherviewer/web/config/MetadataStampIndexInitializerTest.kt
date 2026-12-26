package com.hippo.anotherviewer.web.config

import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/**
 * P2-7：元数据巡检戳列索引的存量库兜底（ddl-auto=update 不给既有表补建索引）。
 * 真内存 SQLite 验证三件事：建索引的 SQL 合法、重复执行幂等（CREATE INDEX IF
 * NOT EXISTS 不炸、不重复建）、戳范围查询真正被索引使用（EXPLAIN QUERY PLAN 命中）。
 */
class MetadataStampIndexInitializerTest {

    private lateinit var jdbcTemplate: JdbcTemplate

    private val expectedIndexes = listOf(
        "idx_download_metadata_checked",
        "idx_download_comments_checked",
        "idx_history_metadata_checked",
        "idx_history_comments_checked",
    )

    @BeforeEach
    fun setUp() {
        // SQLite 的 :memory: 库随连接生灭，必须用单连接数据源（suppressClose）
        // 才能让 setUp 建的表在后续语句里可见。
        jdbcTemplate = JdbcTemplate(
            SingleConnectionDataSource("jdbc:sqlite::memory:", true).apply {
                setDriverClassName("org.sqlite.JDBC")
            }
        )
        // 与 DownloadInfoEntity / HistoryInfoEntity 对齐的最小建表（真实建表由
        // Hibernate ddl-auto 负责，这里只需可建索引、且含初始化 SQL 与验证查询
        // 所用列的表）。
        for (table in listOf("download_info", "history_info")) {
            jdbcTemplate.execute(
                "CREATE TABLE $table (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "metadata_checked_at BIGINT NOT NULL DEFAULT 0, " +
                    "comments_checked_at BIGINT NOT NULL DEFAULT 0)"
            )
        }
    }

    private fun stampIndexNames(): Set<String> =
        jdbcTemplate.queryForList(
            "SELECT name FROM sqlite_master WHERE type='index' AND name LIKE 'idx_%'"
        ).map { it["name"] as String }.toSet()

    @Test
    fun `creating stamp indexes twice is idempotent and leaves exactly the four expected indexes`() {
        val initializer = MetadataStampIndexInitializer(jdbcTemplate, mock(EntityManagerFactory::class.java))

        initializer.createStampIndexes()
        assertEquals(expectedIndexes.toSet(), stampIndexNames())

        initializer.createStampIndexes() // 重复执行不炸、不重复建
        assertEquals(expectedIndexes.toSet(), stampIndexNames())
    }

    @Test
    fun `stamp range lookups actually use the index`() {
        MetadataStampIndexInitializer(jdbcTemplate, mock(EntityManagerFactory::class.java)).createStampIndexes()
        // 1000 行、选择性 ~2% 的范围谓词：查询计划应走戳列索引而非全表扫。
        val values = (1..1000).joinToString(",") { "(${it * 10})" }
        jdbcTemplate.update("INSERT INTO download_info (metadata_checked_at) VALUES $values")

        val plan = jdbcTemplate.queryForList(
            "EXPLAIN QUERY PLAN SELECT id FROM download_info WHERE metadata_checked_at < 20"
        ).joinToString(" ") { row -> row.values.joinToString(" ") { it.toString() } }

        assertTrue(
            plan.contains("idx_download_metadata_checked"),
            "query plan should use the stamp index: $plan",
        )
    }
}
