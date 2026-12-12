package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * [TorrentService.listTorrents] 的回归测试：下载 URL 必须来自解析结果
 * [com.hippo.anotherviewer.client.data.TorrentInfo.url]，而不是把页面上另抽的
 * `.torrent` href 按序号与解析结果配对。
 *
 * 旧实现用 `mapIndexed` 把 `TorrentParser.parse()` 的结果与页面正则抽出的 href 按位置
 * 配对；解析器跳过一个 `<form>` 块时，后面的条目就会拿到前一个种子的 URL（静默下载
 * 错种子）。下面用一个「有 .torrent href 但结构不匹配、会被解析器跳过」的 form 把该
 * 行为钉死。
 */
class TorrentServiceTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var galleryLookup: GalleryLookupService
    private lateinit var sessionManager: SiteSessionManager

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val rewritten: HttpUrl = server.url("/").newBuilder()
                    .encodedPath(original.url.encodedPath)
                    .encodedQuery(original.url.encodedQuery)
                    .build()
                chain.proceed(original.newBuilder().url(rewritten).build())
            }
            .build()
        galleryLookup = mock(GalleryLookupService::class.java)
        `when`(galleryLookup.findToken(GID)).thenReturn(TOKEN)
        sessionManager = mock(SiteSessionManager::class.java)
        `when`(sessionManager.okHttpClient).thenReturn(client)
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun service(): TorrentService =
        TorrentService(galleryLookup, sessionManager, SiteCoreConfigProperties())

    private fun respond(body: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=UTF-8")
                .setBody(body),
        )
    }

    private fun form(cells: String): String =
        "<form method=\"post\" action=\"https://e-hentai.org/gallerytorrents.php?gid=$GID&amp;t=$TOKEN\">" +
            cells + "</form>"

    private fun torrentRow(href: String, name: String, colspan: Int = 5): String =
        "<td colspan=\"$colspan\"> &nbsp; <a href=\"$href\">$name</a></td>"

    /** 每个条目使用自己所在 form 块的 href。 */
    @Test
    fun `maps each torrent row to the url of its own form block`() {
        respond(
            form(torrentRow(URL_A, "First")) +
                form(torrentRow(URL_B, "Second")),
        )

        val items = service().listTorrents(GID)

        assertEquals(2, items.size)
        assertEquals(URL_A, items[0].token)
        assertEquals(URL_B, items[1].token)
        assertEquals("First", items[0].name)
        assertEquals("Second", items[1].name)
    }

    /**
     * 回归：首个 form 有合法 .torrent href，但 `<td>` 结构不满足解析器（colspan 不是 5），
     * 整块被跳过。旧实现下 `downloadUrls=[URL_A, URL_B]`、`torrents=[Second]`，
     * mapIndexed 会让 Second 配到 URL_A（下载的是 First 的种子）；现在 Second 拿 URL_B。
     */
    @Test
    fun `a skipped form block never shifts urls onto later rows`() {
        respond(
            form(torrentRow(URL_A, "First", colspan = 4)) +
                form(torrentRow(URL_B, "Second")),
        )

        val items = service().listTorrents(GID)

        assertEquals(1, items.size)
        assertEquals("Second", items.single().name)
        assertEquals(URL_B, items.single().token)
    }

    /** 没有可解析的 form 块时返回空列表，而不是回退去抽页面里的 href。 */
    @Test
    fun `no parsed rows means no urls`() {
        respond("<html><body><a href=\"$URL_A\">orphan</a></body></html>")

        assertTrue(service().listTorrents(GID).isEmpty())
    }

    private companion object {
        const val GID = 3906770L
        const val TOKEN = "4d49b5c7bf"
        const val URL_A = "https://ehtracker.org/get/3905209/96d5199ddac01181000340a59bb84c218faf0b16.torrent"
        const val URL_B = "https://ehtracker.org/get/3905209/713846c3ddf05826d4443790a5b6619eae734d71.torrent"
    }
}
