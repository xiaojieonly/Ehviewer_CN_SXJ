package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.client.data.ListUrlBuilder
import com.hippo.anotherviewer.client.data.SiteTopListDetail
import com.hippo.anotherviewer.client.data.topList.TopListInfo
import com.hippo.anotherviewer.client.data.topList.TopListItem
import com.hippo.anotherviewer.client.data.topList.TopListItemArray
import com.hippo.anotherviewer.client.parser.GalleryListParser
import com.hippo.anotherviewer.web.any
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.springframework.data.domain.PageImpl
import java.io.IOException

/**
 * Pins the WebUI feed endpoints (contracts/openapi.yaml GET
 * /api/v1/gallery/feed): subscription/popular reuse the search-shaped
 * GalleryListResponse via the core ListUrlBuilder + SiteEngine.getGalleryList,
 * toplist flattens the first non-empty time slot of the gallery top list.
 *
 * E2E-6 failure semantics preserved: an unreachable site surfaces
 * success=false with empty data and total 0 (same as /search).
 */
class GalleryFeedServiceTest {

    private data class Harness(val service: GalleryService, val client: OkHttpClient, val availability: EhAvailabilityService, val serverConfig: ServerConfigService)

    private fun harness(
        serverConfig: ServerConfigService = mock(ServerConfigService::class.java),
        historyRepository: com.hippo.anotherviewer.web.repository.HistoryInfoRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java),
    ): Harness {
        val sessionManager = mock(SiteSessionManager::class.java)
        val client = OkHttpClient()
        `when`(sessionManager.okHttpClient).thenReturn(client)
        val availability = EhAvailabilityService(mock(com.hippo.anotherviewer.web.service.WebProxyManager::class.java), "https://e-hentai.org", 5000)
        return Harness(
            GalleryService(
                historyRepository,
                mock(com.hippo.anotherviewer.web.repository.QuickSearchRepository::class.java),
                mock(com.hippo.anotherviewer.web.repository.GalleryTagsRepository::class.java),
                mock(com.hippo.anotherviewer.web.repository.LocalFavoriteInfoRepository::class.java),
                sessionManager,
                mock(com.hippo.anotherviewer.web.repository.DownloadInfoRepository::class.java),
                com.hippo.anotherviewer.web.config.SiteCoreConfigProperties(),
                mock(GalleryLookupService::class.java),
                availability,
                mock(DownloadDirIndex::class.java),
                serverConfig,
            mock(com.hippo.anotherviewer.web.config.CurrentUsernameProvider::class.java),
            mock(HistoryService::class.java),
            GalleryTagService(mock(com.hippo.anotherviewer.web.repository.GalleryTagsRepository::class.java)),
            mock(GalleryCommentService::class.java),
            ),
            client,
            availability,
            serverConfig
        )
    }

    // ------------------------------------------------------------------
    // buildFeedUrl (URL assembly through the shared core ListUrlBuilder)
    // ------------------------------------------------------------------

    @Test
    fun `subscription feed url is the watched url with page param`() {
        assertEquals(SiteUrl.getWatchedUrl(), harness().service.buildFeedUrl("subscription", 0))
        assertEquals(SiteUrl.getWatchedUrl() + "?page=2", harness().service.buildFeedUrl("subscription", 2))
    }

    @Test
    fun `popular feed url is the what's hot url and ignores page`() {
        assertEquals(SiteUrl.getPopularUrl(), harness().service.buildFeedUrl("popular", 0))
        assertEquals(SiteUrl.getPopularUrl(), harness().service.buildFeedUrl("popular", 7))
    }

    // ------------------------------------------------------------------
    // subscription / popular (SiteEngine.getGalleryList)
    // ------------------------------------------------------------------

    @Test
    fun `feed subscription maps gallery list and totals pages times 25`() {
        val result = GalleryListParser.Result().apply {
            pages = 3
            galleryInfoList = listOf(
                GalleryInfo().apply {
                    gid = 11L
                    token = "tok1"
                    title = "First"
                    thumb = "https://thumbs.example/11.jpg"
                    simpleTags = arrayOf("female:fox", "artist:unknown")
                },
                GalleryInfo().apply { gid = 22L; token = "tok2"; title = "Second" }
            )
        }
        val (service, client) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), anyString(), anyInt())
            }.thenReturn(result)

            val response = service.feedGallery("subscription", 2, 20)

            assertTrue(response.success)
            assertEquals(2, response.data.size)
            assertEquals(75, response.total)
            assertEquals(11L, response.data[0].gid)
            assertEquals("tok1", response.data[0].token)
            assertEquals("First", response.data[0].title)
            assertEquals("https://thumbs.example/11.jpg", response.data[0].thumb)
            assertEquals(listOf("female:fox", "artist:unknown"), response.data[0].simpleTags)
            assertEquals(22L, response.data[1].gid)

            engine.verify {
                SiteEngine.getGalleryList(
                    null, client, SiteUrl.getWatchedUrl() + "?page=2", ListUrlBuilder.MODE_SUBSCRIPTION
                )
            }
        }
    }

    @Test
    fun `feed popular uses the what's hot mode`() {
        val result = GalleryListParser.Result().apply {
            galleryInfoList = listOf(GalleryInfo().apply { gid = 5L; token = "t" })
        }
        val (service, client) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), anyString(), anyInt())
            }.thenReturn(result)

            val response = service.feedGallery("popular", 0, 20)

            assertTrue(response.success)
            assertEquals(1, response.data.size)
            assertEquals(1, response.total)
            engine.verify {
                SiteEngine.getGalleryList(null, client, SiteUrl.getPopularUrl(), ListUrlBuilder.MODE_WHATS_HOT)
            }
        }
    }

    @Test
    fun `unreachable feed site yields success=false and empty data`() {
        // 上游不可达必须确定性模拟：CI runner 上 Gallery Site 可能是通的，
        // 依赖真实网络会让这条失败语义测试随网络时好时坏。桩掉 SiteEngine
        // 的列表请求抛 IOException，驱动 feedGallery 自己的失败分支
        // （E2E-6，same as /search）。
        val (service, client) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), anyString(), anyInt())
            }.thenThrow(IOException("unreachable"))

            val response = service.feedGallery("subscription", 0, 20)

            assertFalse(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals(0, response.total)
            engine.verify {
                SiteEngine.getGalleryList(
                    any(), any(), anyString(), anyInt()
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // toplist (SiteEngine.getTopList)
    // ------------------------------------------------------------------

    private fun slot(items: Array<TopListItem?>): TopListItemArray =
        TopListItemArray().apply { itemArray = items }

    private fun item(gid: String, token: String? = null, tag: String? = null, value: String, href: String? = null) =
        TopListItem().apply {
            this.gid = gid
            this.token = token
            this.tag = tag
            this.value = value
            this.href = href
        }

    private fun detailWith(slots: List<Array<TopListItem?>>): SiteTopListDetail {
        val info = TopListInfo().apply {
            yesterdayTopList = slot(slots[0])
            pastMonthTopList = slot(slots[1])
            pastYearTopList = slot(slots[2])
            allTimeTopList = slot(slots[3])
        }
        return SiteTopListDetail().apply { galleryTopListInfo = info }
    }

    @Test
    fun `toplist flattens the yesterday slot when non-empty`() {
        val detail = detailWith(
            listOf(
                arrayOf(item("1", token = "t1", value = "Alpha", href = "/g/1/t1")),
                arrayOf(item("2", value = "Beta")),
                arrayOfNulls(0),
                arrayOfNulls(0)
            )
        )
        val (service, client) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertEquals(1, response.total)
            assertEquals(1, response.data.size)
            assertEquals("1", response.data[0].gid)
            assertEquals("t1", response.data[0].token)
            assertEquals("Alpha", response.data[0].value)
            assertEquals("/g/1/t1", response.data[0].href)

            engine.verify {
                SiteEngine.getTopList(null, client, SiteUrl.getTopListUrl())
            }
        }
    }

    @Test
    fun `toplist falls back to past month when yesterday is empty`() {
        val detail = detailWith(
            listOf(
                arrayOfNulls(0),
                arrayOf(item("9", value = "PastMonthTop")),
                arrayOf(item("8", value = "PastYearTop")),
                arrayOf(item("7", value = "AllTimeTop"))
            )
        )
        val (service, _) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertEquals(1, response.data.size)
            assertEquals("9", response.data[0].gid)
            assertEquals("PastMonthTop", response.data[0].value)
        }
    }

    @Test
    fun `toplist maps all five fields and drops null parser slots`() {
        val detail = detailWith(
            listOf(
                arrayOf(item("1", token = "t1", tag = "pt1", value = "A", href = "h1"), null, item("2", value = "B")),
                arrayOfNulls(0),
                arrayOfNulls(0),
                arrayOfNulls(0)
            )
        )
        val (service, _) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertEquals(2, response.total)
            assertEquals("t1", response.data[0].token)
            assertEquals("pt1", response.data[0].tag)
            assertEquals("A", response.data[0].value)
            assertEquals("h1", response.data[0].href)
            assertEquals("B", response.data[1].value)
        }
    }

    @Test
    fun `toplist with no top list info yields empty data`() {
        val detail = SiteTopListDetail()
        val (service, _) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals(0, response.total)
        }
    }

    @Test
    fun `unreachable top list site yields success=false and empty data`() {
        // The network is reachable in this environment (curl executor + proxy),
        // so pin the failure path with a mock instead of relying on external
        // connectivity: an upstream failure must degrade to success=false.
        val (service, _) = harness()
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenThrow(IOException("unreachable"))

            val response = service.topListFeed()

            assertFalse(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals(0, response.total)
        }
    }

    // ------------------------------------------------------------------
    // EH DOWN 熔断：list 端点秒回 success=false + cause，不触网（§3.2）
    // ------------------------------------------------------------------

    @Test
    fun `search with keyword returns success=false and cause EH_UNAVAILABLE while blocked`() {
        val (service, _, availability) = harness()
        availability.recordFailure("connect timed out")

        mockStatic(SiteEngine::class.java).use { engine ->
            val response = service.searchGallery("alpha", null, 0, 20)

            assertFalse(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals(0, response.total)
            assertEquals("EH_UNAVAILABLE", response.cause)
            engine.verifyNoInteractions()
        }
    }

    @Test
    fun `blank keyword with local history is served locally while blocked`() {
        val historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java)
        `when`(historyRepository.findHistoryPaged(any())).thenReturn(
            PageImpl(
                listOf(com.hippo.anotherviewer.web.entity.HistoryInfoEntity().apply {
                    gid = 1L
                    token = "t1"
                    title = "Local"
                }),
                org.springframework.data.domain.PageRequest.of(0, 20),
                1,
            )
        )
        val (service, _, availability) = harness(historyRepository = historyRepository)
        availability.recordFailure("connect timed out")

        mockStatic(SiteEngine::class.java).use { engine ->
            val response = service.searchGallery(null, null, 0, 20)

            assertTrue(response.success)
            assertEquals(1, response.data.size)
            assertEquals("Local", response.data[0].title)
            // A1: DOWN 时空关键词回退本地历史（E2E-6 本地可用），且零上游请求。
            engine.verifyNoInteractions()
        }
    }

    @Test
    fun `blank keyword serves the site latest list when EH is up even with local history`() {
        // A1 首页语义翻转：EH 可达时空关键词 = 站点最新列表优先（Android 首页语义），
        // 本地历史不再抢占首页；DOWN / 上游异常才回退本地历史。
        val historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java)
        `when`(historyRepository.findHistoryPaged(any())).thenReturn(
            PageImpl(
                listOf(com.hippo.anotherviewer.web.entity.HistoryInfoEntity().apply {
                    gid = 1L
                    token = "t1"
                    title = "Local"
                }),
                org.springframework.data.domain.PageRequest.of(0, 20),
                1,
            )
        )
        val (service, client) = harness(historyRepository = historyRepository)
        val siteResult = GalleryListParser.Result().apply {
            pages = 2
            galleryInfoList = listOf(
                GalleryInfo().apply { gid = 9L; token = "tok9"; title = "Site Latest" }
            )
        }
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), anyString(), anyInt())
            }.thenReturn(siteResult)

            val response = service.searchGallery(null, null, 0, 20)

            assertTrue(response.success)
            assertEquals(1, response.data.size)
            assertEquals(9L, response.data[0].gid)
            assertEquals("Site Latest", response.data[0].title)
            assertEquals(50, response.total)
            // 空 keyword 的站点 URL = host 根路径（Android 首页同款），无需登录。
            engine.verify {
                SiteEngine.getGalleryList(null, client, SiteUrl.getHost(), ListUrlBuilder.MODE_NORMAL)
            }
            // 站点可达时本地历史完全不参与。
            org.mockito.Mockito.verify(historyRepository, org.mockito.Mockito.never()).findHistoryPaged(any())
        }
    }

    @Test
    fun `blank keyword with advanced filters reaches the site search url`() {
        // 顺带修复的回归钉：空关键词 + 高级筛选参数（f_*）必须原样进入站点 URL，
        // 不得被本地历史分支吞掉。
        val (service, client) = harness()
        val siteResult = GalleryListParser.Result().apply {
            galleryInfoList = listOf(GalleryInfo().apply { gid = 3L; token = "tok3"; title = "Filtered" })
        }
        // 与 searchGallery 同参构建的预期站点 URL：f_* 在位，空 keyword 不发 f_search。
        val expectedUrl = service.buildSearchUrl("", null, 0, 0, 2, null, 3, false, true, false, false)
        assertTrue(expectedUrl.contains("advsearch=1"))
        assertTrue(expectedUrl.contains("f_stags=on"))
        assertTrue(expectedUrl.contains("f_sr=on"))
        assertTrue(expectedUrl.contains("f_srdd=3"))
        assertTrue(expectedUrl.contains("f_sp=on"))
        assertTrue(expectedUrl.contains("f_spf=2"))
        assertFalse(expectedUrl.contains("f_search"))

        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), anyString(), anyInt())
            }.thenReturn(siteResult)

            val response = service.searchGallery(
                null, null, 0, 20,
                minRating = 3, searchTags = true, pageMin = 2
            )

            assertTrue(response.success)
            assertEquals("Filtered", response.data[0].title)
            engine.verify {
                SiteEngine.getGalleryList(null, client, expectedUrl, ListUrlBuilder.MODE_NORMAL)
            }
        }
    }

    @Test
    fun `feed returns success=false and cause EH_UNAVAILABLE while blocked`() {
        val (service, _, availability) = harness()
        availability.recordFailure("connect timed out")

        mockStatic(SiteEngine::class.java).use { engine ->
            val response = service.feedGallery("subscription", 0, 20)

            assertFalse(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals("EH_UNAVAILABLE", response.cause)
            engine.verifyNoInteractions()
        }
    }

    @Test
    fun `toplist is redacted to gid ids when mask flag on (no parsed titles out)`() {
        val serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_PRIVACY_MASK)).thenReturn(true)
        val (service, _, _, _) = harness(serverConfig)
        // 生产解析器形态：gid/token/tag 均为 null，value = 锚文本（完整标题），
        // href = 站点地址（含 token）。
        val raw = TopListItem().apply {
            this.gid = null
            this.value = "Real Explicit Title"
            this.href = "https://e-hentai.org/g/1382450/tok/"
        }
        val detail = detailWith(listOf(arrayOf(raw), arrayOfNulls(0), arrayOfNulls(0), arrayOfNulls(0)))
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertEquals("#1382450", response.data[0].value)
            assertEquals("1382450", response.data[0].gid)
            assertEquals("", response.data[0].href)
        }
    }

    @Test
    fun `toplist keeps raw values when mask flag off`() {
        val serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getBoolean(ServerConfigService.KEY_PRIVACY_MASK)).thenReturn(false)
        val (service, _, _, _) = harness(serverConfig)
        val raw = TopListItem().apply {
            this.gid = null
            this.value = "Real Explicit Title"
            this.href = "https://e-hentai.org/g/1382450/tok/"
        }
        val detail = detailWith(listOf(arrayOf(raw), arrayOfNulls(0), arrayOfNulls(0), arrayOfNulls(0)))
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertEquals("Real Explicit Title", response.data[0].value)
            assertEquals("https://e-hentai.org/g/1382450/tok/", response.data[0].href)
        }
    }

    @Test
    fun `topListFeed returns success=false and cause EH_UNAVAILABLE while blocked`() {
        val (service, _, availability) = harness()
        availability.recordFailure("connect timed out")

        mockStatic(SiteEngine::class.java).use { engine ->
            val response = service.topListFeed()

            assertFalse(response.success)
            assertTrue(response.data.isEmpty())
            assertEquals("EH_UNAVAILABLE", response.cause)
            engine.verifyNoInteractions()
        }
    }

    // ── 榜单的拉黑过滤（toplist 不走 getGalleryList，绕过 core 过滤器）──

    /**
     * 榜单行只有 `value`/`href`（解析器不填 gid/token/tag），所以这里只能按
     * **标题类**拉黑判——上传者/标签拉黑对榜单天然无能为力。
     */
    @Test
    fun `toplist drops rows whose title matches a blocked title`() {
        val service = serviceWithBlockFilter(blockedTitles = listOf("ugly"))
        val detail = detailWith(
            listOf(
                arrayOf(
                    item("1", value = "Some Ugly Compilation"),
                    item("2", value = "Perfectly Fine Album"),
                ),
                arrayOfNulls(0),
                arrayOfNulls(0),
                arrayOfNulls(0),
            ),
        )
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            val response = service.topListFeed()

            assertTrue(response.success)
            assertEquals(1, response.data.size, "被拉黑的标题从榜单剔除")
            assertEquals("Perfectly Fine Album", response.data[0].value)
            assertEquals(1, response.total, "total 跟着实际条数走")
        }
    }

    /**
     * 过滤在出口做、缓存存原始结果：新拉黑之后，即使榜单还在缓存 TTL 内，
     * 下一次请求也必须立刻生效（不用等 5 分钟）。
     */
    @Test
    fun `toplist applies a new block to an already-cached response`() {
        val sessionManager = mock(SiteSessionManager::class.java)
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        val blockFilter = mock(BlockFilterService::class.java)
        // 第一次返回空拉黑，第二次（缓存命中后）返回新拉黑——模拟手机端刚写入。
        `when`(blockFilter.snapshot()).thenReturn(
            com.hippo.anotherviewer.web.service.BlockedFilters.NONE,
            com.hippo.anotherviewer.web.service.BlockedFilters(titles = listOf("ugly")),
        )
        val service = serviceWithBlockFilterMock(sessionManager, blockFilter)
        val detail = detailWith(
            listOf(arrayOf(item("1", value = "Ugly One")), arrayOfNulls(0), arrayOfNulls(0), arrayOfNulls(0)),
        )
        mockStatic(SiteEngine::class.java).use { engine ->
            engine.`when`<SiteTopListDetail> {
                SiteEngine.getTopList(any(), any(), any())
            }.thenReturn(detail)

            assertEquals(1, service.topListFeed().data.size, "未拉黑时正常返回")
            assertTrue(service.topListFeed().data.isEmpty(), "缓存命中也要按新拉黑过滤")
        }
    }

    /** 注入一个固定拉黑标题集的替身。 */
    private fun serviceWithBlockFilter(blockedTitles: List<String>): GalleryService {
        val sessionManager = mock(SiteSessionManager::class.java)
        `when`(sessionManager.okHttpClient).thenReturn(OkHttpClient())
        val blockFilter = mock(BlockFilterService::class.java)
        `when`(blockFilter.snapshot()).thenReturn(
            com.hippo.anotherviewer.web.service.BlockedFilters(titles = blockedTitles),
        )
        return serviceWithBlockFilterMock(sessionManager, blockFilter)
    }

    /** 直接注入替身 blockFilter 的实例（需要控制 snapshot 的时序）。 */
    private fun serviceWithBlockFilterMock(
        sessionManager: SiteSessionManager,
        blockFilter: BlockFilterService,
    ): GalleryService = GalleryService(
        historyRepository = mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java),
        quickSearchRepository = mock(com.hippo.anotherviewer.web.repository.QuickSearchRepository::class.java),
        galleryTagsRepository = mock(com.hippo.anotherviewer.web.repository.GalleryTagsRepository::class.java),
        localFavoriteInfoRepository = mock(com.hippo.anotherviewer.web.repository.LocalFavoriteInfoRepository::class.java),
        sessionManager = sessionManager,
        downloadRepository = mock(com.hippo.anotherviewer.web.repository.DownloadInfoRepository::class.java),
        config = com.hippo.anotherviewer.web.config.SiteCoreConfigProperties(),
        galleryLookupService = mock(GalleryLookupService::class.java),
        availability = EhAvailabilityService(
            mock(com.hippo.anotherviewer.web.service.WebProxyManager::class.java),
            "https://e-hentai.org",
            5000,
        ),
        downloadDirIndex = mock(DownloadDirIndex::class.java),
        serverConfig = mock(ServerConfigService::class.java),
        usernameProvider = mock(com.hippo.anotherviewer.web.config.CurrentUsernameProvider::class.java),
        historyService = mock(HistoryService::class.java),
        galleryTagService = GalleryTagService(
            mock(com.hippo.anotherviewer.web.repository.GalleryTagsRepository::class.java),
        ),
        galleryCommentService = mock(GalleryCommentService::class.java),
        blockFilterService = blockFilter,
    )
}
