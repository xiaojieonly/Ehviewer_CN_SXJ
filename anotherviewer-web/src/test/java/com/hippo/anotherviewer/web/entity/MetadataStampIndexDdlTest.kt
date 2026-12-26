package com.hippo.anotherviewer.web.entity

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files

/**
 * P2-7：元数据巡检戳列索引（DownloadInfoEntity / HistoryInfoEntity 的
 * @Table(indexes = ...)）必须在真实 JPA/Hibernate + SQLite 建库路径
 * （ddl-auto = create，新装库路径）上真正生成——注解存在不等于 Hibernate
 * 为 SQLite dialect 发出了 CREATE INDEX。用 PRAGMA index_list 断言。
 * 存量库（ddl-auto = update 不补索引）的兜底见 MetadataStampIndexInitializerTest。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class MetadataStampIndexDdlTest {

    companion object {
        private val dbDir = Files.createTempDirectory("av-stamp-index-ddl")

        @JvmStatic
        @DynamicPropertySource
        fun sqliteProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { "jdbc:sqlite:${dbDir.resolve("stamp-index-ddl.db")}" }
            registry.add("spring.datasource.driver-class-name") { "org.sqlite.JDBC" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.community.dialect.SQLiteDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "create" }
        }
    }

    @Autowired
    lateinit var jdbc: JdbcTemplate

    /** PRAGMA index_list names; sqlite_autoindex_* entries filtered out. */
    private fun indexNames(table: String): List<String> =
        jdbc.queryForList("PRAGMA index_list($table)")
            .map { it["name"] as String }
            .filter { it.startsWith("idx_") }

    @Test
    fun `stamp column indexes are materialized on sqlite`() {
        val downloadIndexes = indexNames("download_info")
        assertTrue(
            downloadIndexes.containsAll(
                listOf("idx_download_metadata_checked", "idx_download_comments_checked"),
            ),
            "stamp indexes missing on download_info, got: $downloadIndexes",
        )

        val historyIndexes = indexNames("history_info")
        assertTrue(
            historyIndexes.containsAll(
                listOf("idx_history_metadata_checked", "idx_history_comments_checked"),
            ),
            "stamp indexes missing on history_info, got: $historyIndexes",
        )
    }
}
