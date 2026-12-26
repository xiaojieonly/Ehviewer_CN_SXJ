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
 * - 评论是元数据的一种，走**独立重试节流**（`commentsRetryBefore`）：字段都齐的行
 *   只要评论到期，照样是候选。
 * - P2-4：`posted` / `rating` / `simpleLanguage` 缺失也计入缺口（与回填管线的字段级
 *   条件精确镜像），且 countMetadataGaps 必须与 findMetadataGapsAfter 保持一致。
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

    private val retryBefore = 1_000_000L
    private val commentsRetryBefore = 1_000_000L

    private fun row(
        gid: Long,
        titleJpn: String? = "",
        lastModified: Long = 1L,
        metadataCheckedAt: Long = 0L,
        commentsCheckedAt: Long = 0L,
        token: String = "t$gid",
    ): DownloadInfoEntity = DownloadInfoEntity().apply {
        this.gid = gid
        this.token = token
        this.title = "标题 $gid"
        this.titleJpn = titleJpn
        this.uploader = "uploader"
        this.category = 2
        this.pages = 10
        this.simpleTags = "female:x"
        this.deleted = false
        this.lastModified = lastModified
        this.metadataCheckedAt = metadataCheckedAt
        this.commentsCheckedAt = commentsCheckedAt
    }

    /** 字段齐、戳都在期内的“没有缺口”的行，评论水位由参数给。 */
    private fun completeRow(
        gid: Long,
        lastModified: Long = 1L,
        metadataCheckedAt: Long = 0L,
        commentsCheckedAt: Long = 0L,
        token: String = "t$gid",
    ): DownloadInfoEntity = row(
        gid = gid,
        titleJpn = "日本語",
        lastModified = lastModified,
        metadataCheckedAt = metadataCheckedAt,
        commentsCheckedAt = commentsCheckedAt,
        token = token,
    ).apply {
        posted = "2023-09-21 13:22"
        rating = 4.5f
        simpleLanguage = "chinese"
    }

    private fun gids(
        since: Long,
        retryBefore: Long = this.retryBefore,
        commentsRetryBefore: Long = this.commentsRetryBefore,
    ): List<Long> = repo.findMetadataGapsAfter(since, retryBefore, commentsRetryBefore, 0L, PageRequest.of(0, 50))
        .content.map { it.gid }

    private fun countGap(
        since: Long,
        retryBefore: Long = this.retryBefore,
        commentsRetryBefore: Long = this.commentsRetryBefore,
    ): Long = repo.countMetadataGaps(since, retryBefore, commentsRetryBefore)

    @Test
    fun `an old unchecked row is still a candidate outside the window`() {
        // 一年多以前入库、从未被巡检过（戳为 0），且 lastModified 远早于 7 天窗口。
        repo.saveAndFlush(row(gid = 1, lastModified = 1_000L, metadataCheckedAt = 0L))
        val since = 100_000L

        assertEquals(listOf(1L), gids(since), "存量行必须无视窗口入选")
        assertEquals(1L, countGap(since))
    }

    @Test
    fun `a freshly checked row outside the window drops out until retry is due`() {
        // 刚查过（两个戳都比水位新）、此后没再变动、也不在窗口内：不入选。
        repo.saveAndFlush(
            completeRow(gid = 2, lastModified = 1_000L, metadataCheckedAt = 50_000L, commentsCheckedAt = 50_000L),
        )

        assertTrue(gids(100_000L, retryBefore = 40_000L, commentsRetryBefore = 40_000L).isEmpty())
        // 戳到期（早于 retryBefore）：即使窗口外的旧行也回到候选。
        assertEquals(listOf(2L), gids(100_000L, retryBefore = 60_000L, commentsRetryBefore = 60_000L))
    }

    @Test
    fun `a checked row inside the window is still a candidate`() {
        repo.saveAndFlush(row(gid = 3, lastModified = 200_000L, metadataCheckedAt = 50_000L))

        assertEquals(listOf(3L), gids(100_000L), "窗口内的行照常巡检")
    }

    @Test
    fun `since zero disables the window so the stamp alone throttles`() {
        // 手动全量（since=0）：刚查过、戳未到期的行必须掉出候选。只按
        // lastModified > 0 放行的话（恒真）戳的节流整个失效，每轮都会重打一遍。
        // 两个水位都给 3_500（比行内两个戳都早），否则评论通道会把它带回来。
        repo.saveAndFlush(row(gid = 6, lastModified = 5_000L, metadataCheckedAt = 4_000L, commentsCheckedAt = 4_000L))

        assertTrue(
            gids(0L, retryBefore = 3_500L, commentsRetryBefore = 3_500L).isEmpty(),
            "since=0 时刚查过的行不该再进候选",
        )
        // 窗口模式（since>0）下同一行因 lastModified 在窗口内仍入选。
        assertEquals(listOf(6L), gids(1_000L, retryBefore = 3_500L, commentsRetryBefore = 3_500L))
    }

    @Test
    fun `a complete row with fresh comments is not a candidate`() {
        repo.saveAndFlush(completeRow(gid = 4, metadataCheckedAt = retryBefore, commentsCheckedAt = commentsRetryBefore))

        assertTrue(gids(0L).isEmpty())
    }

    @Test
    fun `a complete row still becomes a candidate when comments are stale`() {
        // 字段全都齐、字段戳也没到期，但评论戳早于 commentsRetryBefore：评论带它入选。
        repo.saveAndFlush(
            completeRow(
                gid = 5,
                metadataCheckedAt = retryBefore,
                commentsCheckedAt = 100L,
            ),
        )

        assertEquals(listOf(5L), gids(0L, retryBefore = 500L, commentsRetryBefore = 1_000L))
        assertEquals(1L, repo.countCommentGaps(1_000L))
    }

    @Test
    fun `rows without a token never count as a comment gap`() {
        // token 为空的行走不了详情页，评论补不了，不该进评论候选数。
        repo.saveAndFlush(
            completeRow(
                gid = 7,
                metadataCheckedAt = retryBefore,
                commentsCheckedAt = 0L,
                token = "",
            ),
        )

        assertEquals(0L, repo.countCommentGaps(commentsRetryBefore))
    }

    @Test
    fun `key-set paging walks past old rows without skipping them`() {
        // 键集游标走的是自增主键而不是 gid，所以这里必须用落库后的 id。
        val saved = listOf(10L, 11L, 12L).map { repo.saveAndFlush(row(gid = it, lastModified = 1_000L)) }

        val first = repo.findMetadataGapsAfter(100_000L, retryBefore, commentsRetryBefore, 0L, PageRequest.of(0, 2))
        assertEquals(listOf(10L, 11L), first.content.map { it.gid })

        val second =
            repo.findMetadataGapsAfter(100_000L, retryBefore, commentsRetryBefore, saved[1].id, PageRequest.of(0, 2))
        assertEquals(listOf(12L), second.content.map { it.gid })
    }

    @Test
    fun `a row missing only rating is selected`() {
        // P2-4：除 rating 外字段全齐、评论戳未到期（隔离评论支）——旧口径不含
        // rating，这种行以前永远不被巡检选中。
        val row = completeRow(gid = 20, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore)
        row.rating = 0f
        repo.saveAndFlush(row)

        assertEquals(listOf(20L), gids(100_000L), "只缺 rating 的行必须经字段支入选")
        assertEquals(1L, countGap(100_000L), "countMetadataGaps 必须与 find 同口径")
    }

    @Test
    fun `a row missing only posted is selected`() {
        val row = completeRow(gid = 21, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore)
        row.posted = null
        repo.saveAndFlush(row)

        assertEquals(listOf(21L), gids(100_000L))
        assertEquals(1L, countGap(100_000L))
    }

    @Test
    fun `a row missing only simpleLanguage is selected`() {
        val row = completeRow(gid = 22, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore)
        row.simpleLanguage = ""
        repo.saveAndFlush(row)

        assertEquals(listOf(22L), gids(100_000L))
        assertEquals(1L, countGap(100_000L))
    }

    @Test
    fun `selected rows and the count agree on mixed gaps`() {
        // 口径镜像：选中集必须等于 count。完整行（戳在期内）不入，三个各缺一行的都入。
        repo.saveAndFlush(completeRow(gid = 23, metadataCheckedAt = retryBefore, commentsCheckedAt = commentsRetryBefore))
        val ratingOnly = completeRow(gid = 24, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore).apply { rating = 0f }
        val postedOnly = completeRow(gid = 25, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore).apply { posted = "" }
        val langOnly = completeRow(gid = 26, metadataCheckedAt = 0L, commentsCheckedAt = commentsRetryBefore).apply { simpleLanguage = null }
        repo.saveAndFlush(ratingOnly)
        repo.saveAndFlush(postedOnly)
        repo.saveAndFlush(langOnly)

        assertEquals(listOf(24L, 25L, 26L), gids(100_000L))
        assertEquals(3L, countGap(100_000L))
    }

    @Test
    fun `new gap fields do not bypass the stamp throttle`() {
        // rating=0 但戳未到期、又在窗口外：不得入选；戳到期后才回到候选（节流语义不变）。
        val row = completeRow(gid = 27, lastModified = 1_000L, metadataCheckedAt = 50_000L, commentsCheckedAt = 50_000L)
        row.rating = 0f
        repo.saveAndFlush(row)

        assertTrue(
            gids(100_000L, retryBefore = 40_000L, commentsRetryBefore = 40_000L).isEmpty(),
            "戳未到期且窗口外：新缺口字段不得绕过节流",
        )
        assertEquals(
            listOf(27L),
            gids(100_000L, retryBefore = 60_000L, commentsRetryBefore = 40_000L),
            "戳到期（50_000 < 60_000）：经字段支入选，评论支仍关着",
        )
    }
}
