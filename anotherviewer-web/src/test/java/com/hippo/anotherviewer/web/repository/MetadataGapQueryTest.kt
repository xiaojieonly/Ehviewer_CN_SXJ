package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files

/**
 * 元数据巡检候选查询的行为测试（docs/plan-2026-12-06-metadata-repair.md §4、
 * 真机口径)：
 *
 * - `metadataCheckedAt = 0` 的存量行**无视 since 窗口**必须入选。这条是被真实数据
 *   打出来的：巡检戳是后加列、存量行一律 0，而它们的 lastModified 可能是一年前，
 *   只按窗口筛等于把「修存量」这个主要目的整个筛掉（真机上 8161 条下载行只剩
 *   400 条在 7 天窗口内）。
 * - 查过之后由戳接管：窗口内的行仍入选，窗口外的行要靠 `retryBefore` 到期才回。
 *
 * 走真实 SQLite（临时文件），因为要验的是 JPQL 条件本身，假仓库测不出来。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class MetadataGapQueryTest {

    companion object {
        private val dbDir = Files.createTempDirectory("av-metadata-gap")

        @JvmStatic
        @DynamicPropertySource
        fun sqliteProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { "jdbc:sqlite:${dbDir.resolve("metadata-gap.db")}" }
            registry.add("spring.datasource.driver-class-name") { "org.sqlite.JDBC" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.community.dialect.SQLiteDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "create" }
        }
    }

    @Autowired
    lateinit var repo: DownloadInfoRepository

    @PersistenceContext
    lateinit var em: EntityManager

    private fun row(
        gid: Long,
        titleJpn: String? = "",
        lastModified: Long = 1L,
        metadataCheckedAt: Long = 0L,
    ): DownloadInfoEntity = DownloadInfoEntity().apply {
        this.gid = gid
        this.token = "t$gid"
        this.title = "标题 $gid"
        this.titleJpn = titleJpn
        this.uploader = "uploader"
        this.category = 2
        this.pages = 10
        this.simpleTags = "female:x"
        this.deleted = false
        this.lastModified = lastModified
        this.metadataCheckedAt = metadataCheckedAt
    }

    private fun gids(since: Long, retryBefore: Long): List<Long> =
        repo.findMetadataGapsAfter(since, retryBefore, 0L, PageRequest.of(0, 50)).content.map { it.gid }

    private fun countGap(since: Long, retryBefore: Long): Long = repo.countMetadataGaps(since, retryBefore)

    @Test
    fun `an old unchecked row is still a candidate outside the window`() {
        // 一年多以前入库、从未被巡检过（戳为 0），且 lastModified 远早于 7 天窗口。
        repo.saveAndFlush(row(gid = 1, lastModified = 1_000L, metadataCheckedAt = 0L))
        val since = 100_000L
        val retryBefore = 1_000_000L

        assertEquals(listOf(1L), gids(since, retryBefore), "存量行必须无视窗口入选")
        assertEquals(1L, countGap(since, retryBefore))
    }

    @Test
    fun `a freshly checked row outside the window drops out until retry is due`() {
        // 刚查过（戳比 retryBefore 新）、此后没再变动、也不在窗口内：不入选。
        repo.saveAndFlush(row(gid = 2, lastModified = 1_000L, metadataCheckedAt = 50_000L))

        assertTrue(gids(100_000L, 40_000L).isEmpty())
        // 戳到期（早于 retryBefore）：即使窗口外的旧行也回到候选。
        assertEquals(listOf(2L), gids(100_000L, 60_000L))
    }

    @Test
    fun `a checked row inside the window is still a candidate`() {
        repo.saveAndFlush(row(gid = 3, lastModified = 200_000L, metadataCheckedAt = 50_000L))

        assertEquals(listOf(3L), gids(100_000L, 1_000_000L), "窗口内的行照常巡检")
    }

    @Test
    fun `since zero disables the window so the stamp alone throttles`() {
        // 手动全量（since=0）：刚查过、戳未到期的行必须掉出候选。只按
        // lastModified > 0 放行的话（恒真）戳的节流整个失效，每轮都会重打一遍。
        repo.saveAndFlush(row(gid = 6, lastModified = 5_000L, metadataCheckedAt = 4_000L))

        assertTrue(gids(0L, 3_500L).isEmpty(), "since=0 时刚查过的行不该再进候选")
        // 窗口模式（since>0）下同一行因 lastModified 在窗口内仍入选。
        assertEquals(listOf(6L), gids(1_000L, 3_500L))
    }

    @Test
    fun `a complete row is not a candidate even when unchecked`() {        repo.saveAndFlush(
            row(gid = 4).apply {
                titleJpn = "日本語"
                posted = "2023-09-21 13:22"
                rating = 4.5f
                simpleLanguage = "chinese"
            },
        )

        assertTrue(gids(0L, 1_000_000L).isEmpty())
    }

    @Test
    fun `key-set paging walks past old rows without skipping them`() {
        // 键集游标走的是自增主键而不是 gid，所以这里必须用落库后的 id。
        val saved = listOf(10L, 11L, 12L).map { repo.saveAndFlush(row(gid = it, lastModified = 1_000L)) }

        val first = repo.findMetadataGapsAfter(100_000L, 1_000_000L, 0L, PageRequest.of(0, 2))
        assertEquals(listOf(10L, 11L), first.content.map { it.gid })

        val second = repo.findMetadataGapsAfter(100_000L, 1_000_000L, saved[1].id, PageRequest.of(0, 2))
        assertEquals(listOf(12L), second.content.map { it.gid })
    }}
