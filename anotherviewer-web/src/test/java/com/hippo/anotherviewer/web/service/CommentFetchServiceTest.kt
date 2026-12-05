package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryComment
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.GalleryCommentEntity
import com.hippo.anotherviewer.web.entity.GalleryCommentFetchEntity
import com.hippo.anotherviewer.web.entity.HistoryInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.GalleryCommentFetchRepository
import com.hippo.anotherviewer.web.repository.GalleryCommentRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageRequest
import java.util.Optional

/**
 * [CommentFetchService] 的行为锁（plan-2026-12-06-comment-capture.md §4）。
 *
 * 存储用**内存数组 + Mockito Answer** 兜底而不是 H2：这里要锁的是「整组替换怎么
 * 对齐」「本地留言怎么活过替换」「水位怎么进退避」，全是纯逻辑，不起 Spring 上下文
 * 跑得快得多；接口契约仍是真的（mock 的是仓储接口本身，方法名写错就编译不过）。
 *
 * 覆盖四件最容易写错的事：
 * 1. **整组替换 = upsert**：上游仍有的更新正文与分数、消失的删、新增的插；
 * 2. **本地留言（commentId < 0）不被替换删掉**；
 * 3. **所有者评论（commentId 0）与普通 0 号评论不撞键**；
 * 4. **水位**：成功清失败戳、失败只写失败戳，零评论的作品也靠成功戳退出候选。
 */
class CommentFetchServiceTest {

    private val TOKEN = "0123456789abcdef0123456789abcdef0123"
    private val GID = 1001L
    private val RETRY_BEFORE = 1_000L
    private val PAGING = PageRequest.of(0, CommentFetchService.MAX_BATCH)

    /** 行存储（`gallery_comment`）。 */
    private val storeRows = mutableListOf<GalleryCommentEntity>()

    /** 水位存储（`gallery_comment_fetch`）。 */
    private val fetchRows = mutableListOf<GalleryCommentFetchEntity>()

    /** 到期候选（测试直接摆，省得复刻 not exists 查询）。 */
    private var dueDownloads = mutableListOf<Long>()
    private var dueHistory = mutableListOf<Long>()

    private lateinit var store: GalleryCommentRepository
    private lateinit var fetchStore: GalleryCommentFetchRepository
    private lateinit var downloads: DownloadInfoRepository
    private lateinit var history: HistoryInfoRepository
    private lateinit var availability: EhAvailabilityService
    private lateinit var server: MockWebServer
    private lateinit var service: CommentFetchService
    private var seq = 0L

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        storeRows.clear()
        fetchRows.clear()
        dueDownloads = mutableListOf()
        dueHistory = mutableListOf()

        store = mock(GalleryCommentRepository::class.java)
        `when`(store.findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(anyLong())).thenAnswer { inv ->
            val gid = inv.getArgument<Long>(0)
            storeRows.filter { it.gid == gid }
                .sortedWith(
                    compareByDescending<GalleryCommentEntity> { it.ownerComment }
                        .thenByDescending { it.score }
                        .thenByDescending { it.postedAt }
                )
        }
        `when`(store.save(any(GalleryCommentEntity::class.java))).thenAnswer { inv ->
            val entity = inv.getArgument<GalleryCommentEntity>(0)
            if (entity.id == 0L) entity.id = ++seq
            val index = storeRows.indexOfFirst { it.id == entity.id }
            if (index >= 0) storeRows[index] = entity else storeRows += entity
            entity
        }
        `when`(store.saveAll(any<MutableList<GalleryCommentEntity>>())).thenAnswer { inv ->
            @Suppress("UNCHECKED_CAST")
            val entities = inv.getArgument<Iterable<GalleryCommentEntity>>(0).toList()
            entities.map { entity ->
                if (entity.id == 0L) entity.id = ++seq
                val index = storeRows.indexOfFirst { it.id == entity.id }
                if (index >= 0) storeRows[index] = entity else storeRows += entity
                entity
            }
        }
        `when`(store.findById(anyLong())).thenAnswer { inv ->
            val id = inv.getArgument<Long>(0)
            Optional.ofNullable(storeRows.firstOrNull { it.id == id })
        }
        `when`(store.countByGid(anyLong())).thenAnswer { inv ->
            val gid = inv.getArgument<Long>(0)
            storeRows.count { it.gid == gid }
        }
        doAnswer { inv ->
            storeRows.removeAll(inv.getArgument<MutableIterable<GalleryCommentEntity>>(0).toList())
        }.`when`(store).deleteAll(any())

        fetchStore = mock(GalleryCommentFetchRepository::class.java)
        `when`(fetchStore.findById(anyLong())).thenAnswer { inv ->
            val gid = inv.getArgument<Long>(0)
            Optional.ofNullable(fetchRows.firstOrNull { it.gid == gid })
        }
        `when`(fetchStore.save(any(GalleryCommentFetchEntity::class.java))).thenAnswer { inv ->
            val entity = inv.getArgument<GalleryCommentFetchEntity>(0)
            val index = fetchRows.indexOfFirst { it.gid == entity.gid }
            if (index >= 0) fetchRows[index] = entity else fetchRows += entity
            entity
        }
        // 仓储接口是 Kotlin 非空签名，Mockito 的 `any()` 会塞 null 进去、撞 Kotlin 的
        // 空检查（NPE "any(...) must not be null"），所以参数用真值，只让 gid 之外的
        // 匹配项按值给出；服务端固定传 `PageRequest.of(0, MAX_BATCH)`，这里照抄。
        doAnswer { dueDownloads }
            .`when`(fetchStore).findDueDownloadGids(RETRY_BEFORE, PAGING)
        doAnswer { dueHistory }
            .`when`(fetchStore).findDueHistoryGids(RETRY_BEFORE, PAGING)

        downloads = mock(DownloadInfoRepository::class.java)
        history = mock(HistoryInfoRepository::class.java)
        availability = mock(EhAvailabilityService::class.java)
        `when`(availability.isBlocked()).thenReturn(false)

        val sessionManager = mock(SiteSessionManager::class.java)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val rewritten = server.url("/").newBuilder()
                    .encodedPath(original.url.encodedPath)
                    .encodedQuery(original.url.encodedQuery)
                    .build()
                chain.proceed(original.newBuilder().url(rewritten).build())
            }
            .build()
        `when`(sessionManager.okHttpClient).thenReturn(client)

        service = CommentFetchService(store, fetchStore, downloads, history, sessionManager, availability)
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    private fun siteComment(id: Long, user: String, text: String, score: Int = 0): GalleryComment =
        GalleryComment().apply {
            this.id = id
            this.user = user
            this.comment = text
            this.score = score
            this.time = 1_700_000_000_000L
        }

    private fun downloadRow(gid: Long = GID, token: String = TOKEN): DownloadInfoEntity =
        DownloadInfoEntity().apply {
            this.gid = gid
            this.token = token
            this.deleted = false
        }

    // ── replace：对齐语义 ───────────────────────────────────────────────────

    @Test
    fun `replace inserts new comments`() {
        val stored = service.replace(GID, listOf(siteComment(11, "bob", "first")))

        assertEquals(1, stored)
        assertEquals(1, storeRows.size)
        assertEquals("first", storeRows.single().comment)
        assertFalse(storeRows.single().ownerComment)
    }

    @Test
    fun `replace updates an existing comment in place`() {
        service.replace(GID, listOf(siteComment(11, "bob", "before", score = 1)))
        val rowId = storeRows.single().id

        service.replace(GID, listOf(siteComment(11, "bob", "after", score = 5)))

        assertEquals(1, storeRows.size, "同一条评论不该长出新行")
        val row = storeRows.single()
        assertEquals(rowId, row.id, "行 id 必须稳定，否则前端投票句柄会漂移")
        assertEquals("after", row.comment)
        assertEquals(5, row.score)
    }

    @Test
    fun `replace deletes comments that upstream dropped`() {
        service.replace(GID, listOf(siteComment(11, "bob", "kept"), siteComment(12, "eve", "gone")))

        service.replace(GID, listOf(siteComment(11, "bob", "kept")))

        assertEquals(listOf(11L), storeRows.map { it.commentId })
    }

    @Test
    fun `replace keeps a duplicate upstream id only once`() {
        val stored = service.replace(GID, listOf(siteComment(11, "bob", "a"), siteComment(11, "bob", "b")))

        assertEquals(1, stored)
        assertEquals(1, storeRows.size)
    }

    @Test
    fun `replace tolerates an empty upstream response`() {
        service.replace(GID, listOf(siteComment(11, "bob", "x")))

        assertEquals(0, service.replace(GID, emptyList()))
        assertTrue(storeRows.isEmpty())
    }

    @Test
    fun `replace collapses id-less comments onto the uploader slot`() {
        // 上游所有者评论的 id 就是 0，解析失败的普通评论也是 0；唯一索引 (gid, comment_id)
        // 只能留一行，且留的那行必须是所有者槽位，否则第二次抓取会撞索引。
        service.replace(GID, listOf(siteComment(0, "uploader", "owner"), siteComment(0, "bob", "another zero")))

        assertEquals(1, storeRows.size)
        assertTrue(storeRows.single().ownerComment)
        assertEquals("uploader", storeRows.single().user)
    }

    @Test
    fun `replace drops comments with a blank uploader`() {
        service.replace(GID, listOf(siteComment(11, "bob", "ok"), siteComment(13, "   ", "hidden")))

        assertEquals(listOf("bob"), storeRows.map { it.user })
    }

    // ── 本地留言 ────────────────────────────────────────────────────────────

    @Test
    fun `appendLocal stores a negative id so it never collides with upstream`() {
        assertTrue(service.appendLocal(GID, "alice", "mine"))

        val row = storeRows.single()
        assertEquals(-1L, row.commentId)
        assertEquals("mine", row.comment)
    }

    @Test
    fun `appendLocal decreases the sequence per author`() {
        service.appendLocal(GID, "alice", "one")
        service.appendLocal(GID, "alice", "two")

        assertEquals(listOf(-2L, -1L), storeRows.map { it.commentId }.sorted())
    }

    @Test
    fun `local comments survive a full upstream replace`() {
        service.appendLocal(GID, "alice", "mine")
        service.replace(GID, listOf(siteComment(11, "bob", "site")))

        service.replace(GID, emptyList())

        assertEquals(listOf("alice"), storeRows.map { it.user })
    }
    // ── 投票 ────────────────────────────────────────────────────────────────

    @Test
    fun `vote adjusts the stored score`() {
        service.replace(GID, listOf(siteComment(11, "bob", "x", score = 3)))
        val rowId = storeRows.single().id

        assertTrue(service.vote(GID, rowId, 1))
        assertEquals(4, storeRows.single().score)

        assertTrue(service.vote(GID, rowId, -1))
        assertEquals(3, storeRows.single().score)
    }

    @Test
    fun `vote rejects a row belonging to another gallery`() {
        service.replace(GID, listOf(siteComment(11, "bob", "x")))
        val rowId = storeRows.single().id

        assertFalse(service.vote(2002L, rowId, 1))
    }

    // ── 水位 ────────────────────────────────────────────────────────────────

    @Test
    fun `watermark starts due`() {
        assertTrue(service.isDue(GID, RETRY_BEFORE))
    }

    @Test
    fun `success watermark clears the failure stamp`() {
        service.touchFailure(GID)
        service.touchSuccess(GID)

        val row = fetchRows.single()
        assertEquals(0L, row.failedAt)
        assertTrue(row.fetchedAt > 0)
        assertFalse(service.isDue(GID, row.fetchedAt - 1))
    }

    @Test
    fun `failure watermark lets the gallery retry after the window`() {
        service.touchFailure(GID)
        val row = fetchRows.single()

        assertFalse(service.isDue(GID, row.failedAt - 1))
        assertTrue(service.isDue(GID, row.failedAt))
    }

    @Test
    fun `a zero comment gallery still leaves the candidate set`() {
        // 抓成功但一条评论都没有：只有成功戳能让它退出候选。
        service.touchSuccess(GID)

        assertEquals(0, storeRows.size)
        assertFalse(service.isDue(GID, fetchRows.single().fetchedAt - 1))
    }

    // ── 抓取 ────────────────────────────────────────────────────────────────

    /**
     * 详情页夹具：`var gid/token`、`#taglist`、`.gm`、`.ptt`、`Length:` 行与
     * `PATTERN_PREVIEW_PAGES` 那一行缺一个 `GalleryDetailParser.parse` 就抛
     * ParseException，整次抓取会被记成失败。
     */
    private fun detailPage(commentsHtml: String): String = """
        <html><body>
          <script>var gid = 1001; var token = "$TOKEN"; var apiuid = -1; var apikey = "abcdef";</script>
          <div id="taglist"><table><tbody><tr>
            <td class="tc">artist:</td>
            <td><div id="td_artist"><a href="#">bob</a></div></td>
          </tr></tbody></table></div>
          <div id="gnd"></div>
          <div class="gm" id="gm"><div id="gd5">
            <table><tbody><tr><td>Length:</td><td>39 pages</td></tr></tbody></table>
          </div></div>
          <div class="ptt"><div><span><a href="#">1</a><a href="#">2</a><a href="#">3</a></span></div></div>
          <table><tbody><tr><td class="x"><a href="#">1</a></td><td class="y">&gt;</td></tr></tbody></table>
          <div id="cdiv">
            $commentsHtml
            <div id="chd"></div>
          </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `fetchAndStore parses the hc page and stores it`() {
        // 忠实于上游形状：<a name="cN"> 是评论节点的**前一个兄弟**，id 从它取；
        // c3 的 ownText 必须是 "Posted on <dd MMMM yyyy, HH:mm>" 前缀。
        server.enqueue(
            MockResponse().setBody(
                detailPage(
                    """
                    <a name="c11"></a>
                    <div class="c1">
                      <div class="c3">Posted on 01 December 2026, 12:00 by: &nbsp; <a href="u">alice</a></div>
                      <div class="c5"><span>3</span></div>
                      <div class="c6">hello there</div>
                    </div>
                    """.trimIndent()
                )
            )
        )

        assertEquals(1, service.fetchAndStore(GID, TOKEN))

        val request = server.takeRequest()
        assertTrue(request.path!!.contains("hc=1"), "全量抓取必须带 hc=1：${request.path}")
        val row = storeRows.single()
        assertEquals(11L, row.commentId)
        assertEquals("alice", row.user)
        assertEquals("hello there", row.comment)
        assertTrue(fetchRows.single().fetchedAt > 0)
    }

    @Test
    fun `fetchAndStore marks a failure and leaves the store untouched`() {
        service.replace(GID, listOf(siteComment(11, "bob", "kept")))
        server.enqueue(MockResponse().setResponseCode(500))

        assertNull(service.fetchAndStore(GID, TOKEN))

        assertEquals(listOf("kept"), storeRows.map { it.comment })
        assertTrue(fetchRows.single().failedAt > 0)
    }

    @Test
    fun `fetchAndStore skips the network when EH is blocked`() {
        `when`(availability.isBlocked()).thenReturn(true)

        assertNull(service.fetchAndStore(GID, TOKEN))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetchAndStore skips the network for a blank token`() {
        assertNull(service.fetchAndStore(GID, "  "))
        assertEquals(0, server.requestCount)
    }

    // ── 批量 ────────────────────────────────────────────────────────────────

    @Test
    fun `refreshBatch counts candidates without a token as skipped`() {
        dueDownloads = mutableListOf(1001L, 1002L)
        `when`(downloads.findAllByGid(1001L)).thenReturn(listOf(downloadRow(1001L)))
        `when`(downloads.findAllByGid(1002L)).thenReturn(listOf(downloadRow(1002L, token = "")))
        server.enqueue(MockResponse().setBody(detailPage("")))

        val stats = service.refreshBatch(CommentFetchService.Scope.DOWNLOADS, limit = 0, retryBefore = RETRY_BEFORE)

        assertEquals(2, stats.candidates)
        assertEquals(1, stats.fetched)
        assertEquals(1, stats.skippedNoToken)
        assertFalse(stats.cancelled)
    }

    @Test
    fun `refreshBatch stops when the caller cancels`() {
        dueDownloads = mutableListOf(1001L, 1002L)
        `when`(downloads.findAllByGid(anyLong())).thenReturn(listOf(downloadRow(GID)))

        val stats = service.refreshBatch(
            CommentFetchService.Scope.DOWNLOADS, limit = 0, retryBefore = RETRY_BEFORE,
            isCancelled = { true },
        )

        assertEquals(0, stats.fetched)
        assertTrue(stats.cancelled)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `refreshBatch stops early once EH goes unavailable`() {
        dueDownloads = mutableListOf(1001L, 1002L)
        `when`(downloads.findAllByGid(anyLong())).thenReturn(listOf(downloadRow()))
        // 第一次 isBlocked 是 fetchAndStore 的入口守卫（false，允许抓），失败后
        // refreshBatch 再问一次时上游已判成不可用（true）——此时必须整批停下。
        var probes = 0
        `when`(availability.isBlocked()).thenAnswer { ++probes > 1 }
        server.enqueue(MockResponse().setResponseCode(500))

        val stats = service.refreshBatch(
            CommentFetchService.Scope.DOWNLOADS, limit = 0, retryBefore = RETRY_BEFORE,
        )

        assertEquals(1, stats.failed)
        assertTrue(stats.cancelled, "熔断后应停止继续打上游")
        assertEquals(1, server.requestCount, "熔断后不该再打第二个候选")
    }

    @Test
    fun `tokenOf prefers a live download row over history`() {
        `when`(downloads.findAllByGid(GID)).thenReturn(listOf(downloadRow()))
        `when`(history.findAllByGid(GID)).thenReturn(
            listOf(HistoryInfoEntity().apply { gid = GID; token = "history-token"; deleted = false })
        )

        assertEquals(TOKEN, service.tokenOf(GID))
    }

    @Test
    fun `tokenOf falls back to history and skips a deleted download`() {
        `when`(downloads.findAllByGid(GID)).thenReturn(
            listOf(DownloadInfoEntity().apply { gid = GID; token = TOKEN; deleted = true })
        )
        `when`(history.findAllByGid(GID)).thenReturn(
            listOf(HistoryInfoEntity().apply { gid = GID; token = "history-token"; deleted = false })
        )

        assertEquals("history-token", service.tokenOf(GID))
    }

    @Test
    fun `tokenOf is null when nothing live points at the gallery`() {
        `when`(downloads.findAllByGid(GID)).thenReturn(emptyList())
        `when`(history.findAllByGid(GID)).thenReturn(emptyList())

        assertNull(service.tokenOf(GID))
    }
}
