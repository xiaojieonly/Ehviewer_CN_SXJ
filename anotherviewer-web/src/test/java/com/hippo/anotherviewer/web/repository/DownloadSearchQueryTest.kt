package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.data.domain.Pageable
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files

/**
 * 下载列表搜索的 SQL 行为（真实 SQLite）：
 *
 * - `simpleTags` 必须参与 LIKE（下载页搜索框要能按 Tag 筛，用户口径
 *   `female:futanari` 应筛出全部扶她本）。
 * - 只有 `deleted = false` 的存活行可搜（A7-2 既有约定）。
 * - `escapeLike` 的转义串（调用方预转义）在 ESCAPE '\' 下按字面匹配，
 *   `%`/`_` 不当通配符。
 *
 * 走临时 SQLite 文件，因为要验的正是 JPQL 条件本身；`@DataJpaTest` 加
 * `Replace.NONE` 与 [MetadataGapQueryTest] 同形。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class DownloadSearchQueryTest {

    companion object {
        private val dbDir = Files.createTempDirectory("av-download-search")

        @JvmStatic
        @DynamicPropertySource
        fun sqliteProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { "jdbc:sqlite:${dbDir.resolve("download-search.db")}" }
            registry.add("spring.datasource.driver-class-name") { "org.sqlite.JDBC" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.community.dialect.SQLiteDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "create" }
        }
    }

    @Autowired
    lateinit var repo: DownloadInfoRepository

    private fun row(gid: Long, title: String?, tags: String?, deleted: Boolean = false): DownloadInfoEntity =
        DownloadInfoEntity().apply {
            this.gid = gid
            this.token = "t$gid"
            this.title = title
            this.titleJpn = null
            this.simpleTags = tags
            this.category = 2
            this.pages = 10
            this.deleted = deleted
            this.lastModified = 1L
        }

    /** 与 DownloadService.escapeLike 同形（`\`/`%`/`_` 逐字加反斜杠）。 */
    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun gidsFound(q: String): List<Long> =
        repo.searchDownloads(null, escapeLike(q), Pageable.ofSize(100)).content.map { it.gid }

    @Test
    fun `tag string matches as a plain substring`() {
        repo.saveAll(
            listOf(
                row(1, "plain title", "female:futanari, language:chinese"),
                row(2, "another", "female:stockings"),
            )
        )

        assertEquals(listOf(1L), gidsFound("futanari"))
        assertEquals(listOf(1L), gidsFound("female:futanari"))
    }

    @Test
    fun `count agrees with the content query`() {
        repo.saveAll(listOf(row(1, null, "female:futanari"), row(2, null, "male:futanari")))

        assertEquals(1L, repo.countSearchDownloads(null, escapeLike("female:futanari")))
    }

    @Test
    fun `deleted rows stay out of the tag search`() {
        repo.saveAll(listOf(row(1, "kept", "female:futanari"), row(2, "gone", "female:futanari", deleted = true)))

        assertEquals(listOf(1L), gidsFound("female:futanari"))
    }

    @Test
    fun `title and jpn title remain searchable`() {
        repo.saveAll(listOf(row(1, "Futanari Story", null), row(2, null, null).apply { titleJpn = "フタナリ" }))

        assertEquals(listOf(1L), gidsFound("futa"))
        assertEquals(listOf(2L), gidsFound("フタナリ"))
    }

    @Test
    fun `like wildcards are escaped`() {
        repo.saveAll(listOf(row(1, "100% pure", "female:a_b"), row(2, "plain", "female:axb")))

        // 未转义的 `_` 会匹配任意单字符（命中 1 与 2），转义后只命中 1。
        assertEquals(listOf(1L), gidsFound("a_b"))
        assertEquals(listOf(1L), gidsFound("100%"))
    }

    @Test
    fun `label filter still applies together with the tag search`() {
        repo.saveAll(
            listOf(
                row(1, null, "female:futanari").apply { label = 7 },
                row(2, null, "female:futanari"),
            )
        )

        assertEquals(listOf(1L), repo.searchDownloads(7, escapeLike("futanari"), Pageable.ofSize(100)).content.map { it.gid })
    }
}
