package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.data.GalleryComment
import com.hippo.anotherviewer.web.config.PrivacyMaskFilter
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.HistoryInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.GalleryTagsRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.entity.GalleryTagsEntity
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
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger

/**
 * [MetadataRepairService] 的行为锁（plan-2026-12-06-metadata-repair.md §4）。
 *
 * 上游 gdata / 详情页用 MockWebServer 忠实回放真实形状，覆盖五件最容易写错的事：
 * 1. **只补缺**：本地日文原文 title 不被罗马字覆盖；打码标题（#gid）才替换；
 *    已有值一律不动。
 * 2. **续写**：补到的字段同时落 `gallery_tags`（namespace 原样保留）。
 * 3. **单条错误不毒化整批**：`Gallery not found` / token 错误分别计数，其余条照常。
 * 4. **dry-run 与熔断**：dry-run 只统计不落库；熔断时零请求、返回 blocked。
 * 5. **评论是元数据**：评论水位到期的行走详情页（`?hc=1`）一趟把字段和评论都拿全，
 *    详情页 500 时不清已存评论。
 */
class MetadataRepairServiceTest {

    /** 真实站点 UUID 形状的 token（36 字符）。 */
    private val TOKEN = "0123456789abcdef0123456789abcdef0123"

    private lateinit var server: MockWebServer
    private lateinit var downloads: DownloadInfoRepository
    private lateinit var history: HistoryInfoRepository
    private lateinit var tags: GalleryTagsRepository
    private lateinit var comments: GalleryCommentService
    private lateinit var availability: EhAvailabilityService
    private lateinit var sessionManager: SiteSessionManager
    private lateinit var service: MetadataRepairService

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        downloads = mock(DownloadInfoRepository::class.java)
        history = mock(HistoryInfoRepository::class.java)
        tags = mock(GalleryTagsRepository::class.java)
        comments = mock(GalleryCommentService::class.java)
        `when`(comments.replace(anyLong(), anyList())).thenAnswer { it.getArgument<List<GalleryComment>>(1).size }
        availability = mock(EhAvailabilityService::class.java)
        sessionManager = mock(SiteSessionManager::class.java)
        `when`(availability.isBlocked()).thenReturn(false)

        // Host 重写：gdata / 详情页的 URL 都由 SiteUrl 拼死为 exhentar…，测试里落到本地。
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

        service = MetadataRepairService(downloads, history, GalleryTagService(tags), comments, sessionManager, availability)
        service.batchDelayMs = 0
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    /**
     * 评论水位默认设成「刚查过」：绝大多数用例验的是 gdata 字段通道，评论一到期整批
     * 就会改走详情页、把 gdata 的来回打断。要验评论通道的用例显式传
     * `commentsCheckedAt = 0`。
     */
    private fun downloadRow(
        id: Long = 1,
        gid: Long = 1001,
        title: String? = "本地原文标题",
        titleJpn: String? = "",
        uploader: String? = "",
        category: Int = 0,
        pages: Int = 0,
        simpleTags: String? = "",
        token: String = TOKEN,
        commentsCheckedAt: Long = NOW,
    ): DownloadInfoEntity = DownloadInfoEntity().apply {
        this.id = id
        this.gid = gid
        this.token = token
        this.title = title
        this.titleJpn = titleJpn
        this.uploader = uploader
        this.category = category
        this.pages = pages
        this.simpleTags = simpleTags
        this.deleted = false
        this.lastModified = 1L
        this.commentsCheckedAt = commentsCheckedAt
    }

    private fun historyRow(
        id: Long = 2,
        gid: Long = 2002,
        title: String? = "历史原文标题",
        titleJpn: String? = "",
        token: String = TOKEN,
        commentsCheckedAt: Long = NOW,
    ): HistoryInfoEntity = HistoryInfoEntity().apply {
        this.id = id
        this.gid = gid
        this.token = token
        this.title = title
        this.titleJpn = titleJpn
        this.uploader = ""
        this.category = 0
        this.pages = 0
        this.deleted = false
        this.lastModified = 1L
        this.commentsCheckedAt = commentsCheckedAt
    }

    /** 一条完整 gdata 条目（字段形状与真实响应一致）。 */
    private fun entry(
        gid: Long,
        title: String = "Romanized Title",
        titleJpn: String = "日本語のタイトル",
        uploader: String = "uploader1",
        category: String = "Doujinshi",
        pages: Int = 42,
        rating: String = "4.5",
        tags: String = """["language:chinese","female:big breasts","parody:original"]""",
    ): String = """
        {"gid":$gid,"token":"$TOKEN","archiver_key":"k","title":"$title","title_jpn":"$titleJpn",
         "category":"$category","thumb":"https://ehgt.org/t/$gid.jpg","uploader":"$uploader",
         "posted":"1695264000","filecount":$pages,"rating":$rating,"tags":$tags,"expunged":false}
    """.trimIndent()

    /**
     * 详情页夹具：`var gid/token`、`#taglist`、`.gm`、`.ptt`、`Length:` 行与
     * `PATTERN_PREVIEW_PAGES` 那一行缺一个 `GalleryDetailParser.parse` 就抛
     * ParseException，整次抓取会被记成失败。
     */
    private fun detailPage(gid: Long = 1001, commentsHtml: String = ""): String = """
        <html><body>
          <script>var gid = $gid; var token = "$TOKEN"; var apiuid = -1; var apikey = "abcdef";</script>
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

    /** 忠实于上游形状：`<a name="cN">` 是评论节点的前一个兄弟，id 由它给出。 */
    private fun commentHtml(id: Long, user: String, text: String): String = """
        <a name="c$id"></a>
        <div class="c1">
          <div class="c3">Posted on 01 December 2026, 12:00 by: &nbsp; <a href="u">$user</a></div>
          <div class="c5"><span>3</span></div>
          <div class="c6">$text</div>
        </div>
    """.trimIndent()

    private fun enqueue(vararg entries: String) {
        server.enqueue(MockResponse().setBody("""{"gmetadata":[${entries.joinToString(",")}]}"""))
    }

    private fun stubDownloads(vararg pages: List<DownloadInfoEntity>) {
        val iterator = pages.iterator()
        `when`(downloads.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenAnswer { PageImpl(iterator.next()) }
    }

    // ── 1. 只补缺 ───────────────────────────────────────────────────────────

    @Test
    fun `fills blank fields but keeps the local original title over the romanized one`() {
        val row = downloadRow(title = "本地原文标题", titleJpn = "", uploader = "")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001, title = "Romanized Title", titleJpn = "日本語のタイトル"))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals("本地原文标题", row.title)
        assertEquals("日本語のタイトル", row.titleJpn)
        assertEquals("uploader1", row.uploader)
        assertEquals(2, row.category)
        assertEquals(42, row.pages)
        assertEquals("1695264000".toLong(), 1695264000L)
        assertEquals(
            com.hippo.anotherviewer.client.parser.ParserUtils.formatDate(1695264000L * 1000),
            row.posted,
        )
        assertEquals(4.5f, row.rating)
        assertEquals("chinese", row.simpleLanguage)
        // 抓到的原文 tags 落 gallery_tags（namespace 原样）。
        verify(tags).deleteByGid(1001)
        verify(tags).saveAll(any<Collection<GalleryTagsEntity>>())
        assertEquals(1, stats.rowsChanged)
        // titleJpn/uploader/category/pages/posted/rating/simpleTags/simpleLanguage
        assertEquals(8, stats.fieldsChanged.size)
    }

    @Test
    fun `replaces a masked title but keeps a real one`() {
        val masked = downloadRow(id = 1, gid = 1001, title = "#1001")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(masked))
        stubDownloads(listOf(masked), emptyList())
        enqueue(entry(1001, title = "Romanized Title"))

        service.repair(scope = MetadataRepairService.Scope.DOWNLOADS, dryRun = false)

        assertEquals("Romanized Title", masked.title)
    }

    @Test
    fun `deduplicates titleJpn equal to title`() {
        val row = downloadRow(titleJpn = "本地原文标题")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals("日本語のタイトル", row.titleJpn)
        assertTrue(stats.fieldsChanged.containsKey("titleJpnDedup"))
    }

    @Test
    fun `clears a duplicated titleJpn when upstream has none either`() {
        val row = downloadRow(titleJpn = "本地原文标题")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001, titleJpn = ""))

        service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertNull(row.titleJpn)
    }

    @Test
    fun `leaves a complete row untouched and never rewrites its tags`() {
        val row = downloadRow(
            title = "原文", titleJpn = "日本語", uploader = "u", category = 2,
            pages = 10, simpleTags = "female:x",
        ).apply {
            posted = "2023-09-21 13:22"
            simpleLanguage = "chinese"
            rating = 4.5f
        }
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001, title = "Romanized", category = "Artist CG", pages = 1))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals("原文", row.title)
        assertEquals("日本語", row.titleJpn)
        assertEquals(2, row.category)
        assertEquals(10, row.pages)
        assertEquals(0, stats.rowsChanged)
        verify(tags, never()).deleteByGid(anyLong())
    }

    // ── 2. dry-run 与熔断 ───────────────────────────────────────────────────

    @Test
    fun `a row upstream has nothing for is stamped so it leaves the candidate set`() {
        // 上游本来就没有 title_jpn：这一轮补不到任何字段，但必须记下"查过了"，
        // 否则它下一轮还满足缺字段条件、每轮都白打同一个必然落空的请求。
        val row = downloadRow(titleJpn = "", uploader = "u", category = 2, pages = 10)
            .apply { posted = "2023-09-21 13:22"; simpleTags = "female:x"; rating = 4f }
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001, titleJpn = "", tags = """["female:x"]"""))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals(0, stats.rowsChanged)
        assertTrue(row.metadataCheckedAt > 0)
        verify(downloads).save(row)
    }

    @Test
    fun `a rejected token is stamped instead of being retried every round`() {
        val row = downloadRow(token = "deadbeef00")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue("""{"gid":1001,"error":"Key missing, or incorrect key provided."}""")

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals(1, stats.keyRejected)
        assertEquals(0, stats.rowsChanged)
        assertTrue(row.metadataCheckedAt > 0)
    }

    @Test
    fun `dry-run reports the diff without saving or touching tags`() {
        val row = downloadRow(titleJpn = "")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS, dryRun = true)

        assertTrue(stats.dryRun)
        assertEquals(1, stats.rowsChanged)
        assertTrue(stats.fieldsChanged.containsKey("titleJpn"))
        assertEquals("", row.titleJpn) // 受管实体已清回原值，dry-run 不会随事务刷库
        verify(downloads, never()).save(any<DownloadInfoEntity>())
        verify(tags, never()).deleteByGid(anyLong())
    }

    @Test
    fun `blocked upstream makes zero requests and flags the run`() {
        `when`(availability.isBlocked()).thenReturn(true)

        val stats = service.repair()

        assertTrue(stats.blocked)
        assertEquals(0, stats.requests)
        assertEquals(0, server.requestCount)
        verifyNoInteractions(downloads)
    }

    // ── 3. 单条错误隔离 / 缺 token ──────────────────────────────────────────

    @Test
    fun `one bad entry does not poison the rest of the batch`() {
        val good = downloadRow(id = 1, gid = 1001, titleJpn = "")
        val notFound = downloadRow(id = 2, gid = 1002, titleJpn = "")
        val keyRejected = downloadRow(id = 3, gid = 1003, titleJpn = "")
        val clean = downloadRow(id = 4, gid = 1004, titleJpn = "")
        listOf(good, notFound, keyRejected, clean).forEach {
            `when`(downloads.findById(it.id)).thenReturn(Optional.of(it))
        }
        stubDownloads(listOf(good, notFound, keyRejected, clean), emptyList())
        enqueue(
            entry(1001),
            """{"gid":1002,"error":"Gallery not found. Please check your URL and try again."}""",
            """{"gid":1003,"error":"Key missing, or incorrect key provided."}""",
            entry(1004),
        )

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals("日本語のタイトル", good.titleJpn)
        assertEquals("日本語のタイトル", clean.titleJpn)
        assertEquals("", notFound.titleJpn)
        assertEquals("", keyRejected.titleJpn)
        assertEquals(1, stats.notFound)
        assertEquals(1, stats.keyRejected)
        assertEquals(2, stats.rowsChanged)
    }

    @Test
    fun `rows without a token are skipped without an API call`() {
        val row = downloadRow(token = "")
        stubDownloads(listOf(row), emptyList())

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals(1, stats.missingToken)
        assertEquals(0, stats.requests)
        assertEquals(0, server.requestCount)
        assertEquals(1, stats.rowsExamined)
    }

    // ── 4. 分批 / 范围 / 取消 / 计数 ────────────────────────────────────────

    @Test
    fun `splits candidates into 25-item batches`() {
        val rows = (1L..30L).map { downloadRow(id = it, gid = 1000 + it, titleJpn = "") }
        rows.forEach { `when`(downloads.findById(it.id)).thenReturn(Optional.of(it)) }
        stubDownloads(rows, emptyList())
        enqueue(*rows.take(25).map { entry(it.gid) }.toTypedArray())
        enqueue(*rows.drop(25).map { entry(it.gid) }.toTypedArray())

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertEquals(2, server.requestCount)
        assertEquals(2, stats.requests)
        assertEquals(30, stats.rowsChanged)
    }

    @Test
    fun `history scope leaves downloads alone`() {
        val row = historyRow()
        `when`(history.findById(2L)).thenReturn(Optional.of(row))
        `when`(history.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenReturn(PageImpl(listOf(row)))
            .thenReturn(PageImpl(emptyList()))
        enqueue(entry(2002))

        service.repair(scope = MetadataRepairService.Scope.HISTORY)

        verifyNoInteractions(downloads)
        verify(history).save(row)
    }

    @Test
    fun `cancellation stops before the next batch`() {
        val rows = (1L..30L).map { downloadRow(id = it, gid = 1000 + it, titleJpn = "") }
        rows.forEach { `when`(downloads.findById(it.id)).thenReturn(Optional.of(it)) }
        stubDownloads(rows, emptyList())
        enqueue(*rows.take(25).map { entry(it.gid) }.toTypedArray())
        val seen = AtomicInteger(0)

        val stats = service.repair(
            scope = MetadataRepairService.Scope.DOWNLOADS,
            isCancelled = { seen.incrementAndGet() > 1 },
        )

        assertEquals(1, server.requestCount)
        assertEquals(25, stats.rowsExamined)
    }

    @Test
    fun `countCandidates sums only the requested scopes`() {
        `when`(downloads.countMetadataGaps(eq(7L), anyLong(), anyLong())).thenReturn(5L)
        `when`(history.countMetadataGaps(eq(7L), anyLong(), anyLong())).thenReturn(3L)

        assertEquals(8L, service.countCandidates(MetadataRepairService.Scope.ALL, 7L))
        assertEquals(5L, service.countCandidates(MetadataRepairService.Scope.DOWNLOADS, 7L))
        assertEquals(3L, service.countCandidates(MetadataRepairService.Scope.HISTORY, 7L))
    }

    @Test
    fun `countCommentCandidates sums only the requested scopes`() {
        `when`(downloads.countCommentGaps(anyLong())).thenReturn(4L)
        `when`(history.countCommentGaps(anyLong())).thenReturn(1L)

        assertEquals(5L, service.countCommentCandidates(MetadataRepairService.Scope.ALL, 0L))
        assertEquals(4L, service.countCommentCandidates(MetadataRepairService.Scope.DOWNLOADS, 0L))
        assertEquals(1L, service.countCommentCandidates(MetadataRepairService.Scope.HISTORY, 0L))
    }

    @Test
    fun `masked title detection used by the service matches the filter`() {
        assertTrue(PrivacyMaskFilter.isMaskedTitle("#123456"))
        assertFalse(PrivacyMaskFilter.isMaskedTitle("Real Title"))
    }

    @Test
    fun `a gid present in both stores is requested once but applied to both rows`() {
        // 同一作品先被下载又留下历史记录：只发一次请求，两行都要补上，
        // 否则被 map 覆盖的那行永远补不上、每轮巡检都会重新变成候选。
        val dl = downloadRow(id = 1, gid = 1001, titleJpn = "", uploader = "")
        val hist = historyRow(id = 2, gid = 1001, titleJpn = "")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(dl))
        `when`(history.findById(2L)).thenReturn(Optional.of(hist))
        `when`(downloads.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenAnswer { PageImpl(listOf(dl)) }
            .thenAnswer { PageImpl(emptyList<DownloadInfoEntity>()) }
        `when`(history.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenAnswer { PageImpl(listOf(hist)) }
            .thenAnswer { PageImpl(emptyList<HistoryInfoEntity>()) }
        `when`(history.countMetadataGaps(anyLong(), anyLong(), anyLong())).thenReturn(1L)
        enqueue(entry(1001, titleJpn = "日本語", uploader = "uploaderX"))

        val stats = service.repair(scope = MetadataRepairService.Scope.ALL)

        assertEquals(1, stats.requests)
        assertEquals(2, stats.rowsChanged)
        assertEquals("日本語", dl.titleJpn)
        assertEquals("日本語", hist.titleJpn)
        assertEquals("uploaderX", dl.uploader)
        assertEquals("uploaderX", hist.uploader)
    }

    // ── 5. 评论是元数据 ─────────────────────────────────────────────────────

    @Test
    fun `a stale comment watermark routes the row through the detail page`() {
        // 字段全都齐、只有评论到期：改走详情页，一趟把评论拿回来。
        val row = downloadRow(title = "原文", titleJpn = "日本語", uploader = "u", category = 2, pages = 10, simpleTags = "x:y")
            .apply { posted = "2023-09-21 13:22"; simpleLanguage = "chinese"; rating = 4.5f; commentsCheckedAt = 0L }
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        server.enqueue(MockResponse().setBody(detailPage(commentsHtml = commentHtml(11, "alice", "hello"))))
        captureReplacedComments()

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        val request = server.takeRequest()
        assertTrue(request.path!!.contains("hc=1"), "详情页必须带 hc=1：${request.path}")
        assertTrue(row.commentsCheckedAt > 0, "抓过评论就要打评论戳")
        assertEquals("hello", lastComments.single().comment)
        assertEquals(1, stats.fieldsChanged["comments"])
    }

    @Test
    fun `a failing detail page keeps the stored comments and stamps the watermark`() {
        // 一次 500 不该把已存的评论清干净。
        val row = downloadRow(commentsCheckedAt = 0L)
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        server.enqueue(MockResponse().setResponseCode(500))

        val stats = service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        verify(comments, never()).replace(anyLong(), anyList())
        assertEquals(0, stats.rowsChanged)
        assertTrue(row.commentsCheckedAt > 0, "失败也要打戳，否则每轮重打")
    }

    @Test
    fun `a fresh comment watermark keeps the cheap gdata channel`() {
        val row = downloadRow(titleJpn = "")
        `when`(downloads.findById(1L)).thenReturn(Optional.of(row))
        stubDownloads(listOf(row), emptyList())
        enqueue(entry(1001))

        service.repair(scope = MetadataRepairService.Scope.DOWNLOADS)

        assertFalse(server.takeRequest().path!!.contains("hc=1"), "只缺字段时不该打详情页")
        assertEquals("日本語のタイトル", row.titleJpn)
    }

    @Test
    fun `comments are replaced once per gid even when two rows share it`() {
        val dl = downloadRow(id = 1, gid = 1001, commentsCheckedAt = 0L)
        val hist = historyRow(id = 2, gid = 1001, commentsCheckedAt = 0L)
        `when`(downloads.findById(1L)).thenReturn(Optional.of(dl))
        `when`(history.findById(2L)).thenReturn(Optional.of(hist))
        `when`(downloads.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenAnswer { PageImpl(listOf(dl)) }
            .thenAnswer { PageImpl(emptyList<DownloadInfoEntity>()) }
        `when`(history.findMetadataGapsAfter(anyLong(), anyLong(), anyLong(), anyLong(), any<Pageable>()))
            .thenAnswer { PageImpl(listOf(hist)) }
            .thenAnswer { PageImpl(emptyList<HistoryInfoEntity>()) }
        server.enqueue(MockResponse().setBody(detailPage(commentsHtml = commentHtml(11, "alice", "hi"))))

        service.repair(scope = MetadataRepairService.Scope.ALL)

        // 评论是 gid 维度的：只写一次，两行只各打自己的戳。
        verify(comments).replace(eq(1001L), anyList())
        assertEquals(1, server.requestCount)
        assertTrue(dl.commentsCheckedAt > 0)
        assertTrue(hist.commentsCheckedAt > 0)
    }

    /**
     * 每次 `replace` 把评论实参留档，供用例断言。
     *
     * 不用 `ArgumentCaptor<List<GalleryComment>>`：`forClass(List::class.java)` 拿到
     * 的是 `List<*>`，Kotlin 侧强转能过编译但 `capture()` 抛
     * `must not be null`；`argThat<List<GalleryComment>>` 一样踩类型擦除。
     * `thenAnswer` 留档最稳。
     */
    private fun captureReplacedComments() {
        `when`(comments.replace(anyLong(), anyList())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            lastComments = invocation.getArgument(1) as List<GalleryComment>
            lastComments.size
        }
    }

    private var lastComments: List<GalleryComment> = emptyList()

    private companion object {
        /** 夹具里的「刚查过」：比任何重试窗口都新。 */
        val NOW = System.currentTimeMillis()
    }
}
