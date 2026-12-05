package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.Settings
import com.hippo.anotherviewer.client.data.userTag.UserTag
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.AddWatchedTagRequest
import com.hippo.anotherviewer.web.dto.WatchedTagDto
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.TimeUnit

/**
 * [WatchedTagService] 的纯单元测试。
 *
 * 覆盖两层：
 * 1. 表单体构造（[WatchedTagService.buildAddParam] / [WatchedTagService.buildDeleteBody]）
 *    ——这是与 EH 唯一的耦合面，字段名写错会静默失败（EH 回整页但什么都没改），
 *    所以逐字段断言，含冒号/空格的 URL 编码。
 * 2. 走 MockWebServer 的请求路径（含真实的 [com.hippo.anotherviewer.client.SiteEngine]
 *    与 [com.hippo.anotherviewer.client.parser.MyTagLitParser]）：POST 形状、读后删的
 *    两步流、名字缺失时的幂等短路，以及「熔断/过期必须先拦下、一个包都不发」。
 *
 * 站点地址由核心 [com.hippo.anotherviewer.client.SiteUrl] 拼死为 ehwiki 域名，
 * 因此测试客户端装了一个把 Host 重写到 MockWebServer 的拦截器——不依赖外网。
 */
class WatchedTagServiceTest {

    private lateinit var server: MockWebServer
    private lateinit var availability: EhAvailabilityService
    private lateinit var sessionManager: SiteSessionManager
    private lateinit var client: OkHttpClient

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        availability = mock(EhAvailabilityService::class.java)
        sessionManager = mock(SiteSessionManager::class.java)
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
        `when`(sessionManager.okHttpClient).thenReturn(client)
        // 默认会话可用、熔断未触发。
        `when`(availability.isBlocked()).thenReturn(false)
        Settings.setLoginState(true)
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
        Settings.setLoginState(false)
    }

    private fun service(): WatchedTagService = WatchedTagService(
        sessionManager,
        availability,
        SiteCoreConfigProperties().apply { dataDir = "./data" },
    )

    // ── 表单体构造 ──

    @Test
    fun `add param encodes name and carries watch flag`() {
        assertEquals(
            "usertag_action=add&tagname_new=language%3Achinese&tagwatch_new=on" +
                "&tagcolor_new=&tagweight_new=10&usertag_target=0",
            WatchedTagService.buildAddParam("language:chinese"),
        )
    }

    @Test
    fun `add param encodes spaces`() {
        assertTrue(WatchedTagService.buildAddParam("full color").contains("tagname_new=full+color"))
    }

    @Test
    fun `add param omits hidden unless requested`() {
        assertFalse(WatchedTagService.buildAddParam("x").contains("taghide_new"))
        assertFalse(WatchedTagService.buildAddParam("x", watch = true, hidden = false).contains("taghide_new"))
        assertTrue(WatchedTagService.buildAddParam("x", hidden = true).contains("&taghide_new=on"))
        assertTrue(WatchedTagService.buildAddParam("x", watch = false, hidden = true).contains("&taghide_new=on"))
    }

    @Test
    fun `add param omits watch when false`() {
        assertFalse(WatchedTagService.buildAddParam("x", watch = false).contains("tagwatch_new"))
    }

    @Test
    fun `add param trims surrounding whitespace in the name`() {
        assertTrue(WatchedTagService.buildAddParam("  x  ").contains("tagname_new=x&"))
    }

    @Test
    fun `delete body targets the row id and weight`() {
        assertEquals(
            "usertag_action=mass&tagname_new=&tagcolor_new=&tagweight_new=42" +
                "&modify_usertags%5B%5D=12345&usertag_target=0",
            WatchedTagService.buildDeleteBody("x", listOf(tag("usertag_12345", "x", weight = 42))),
        )
    }

    @Test
    fun `delete body flattens weight to the default when unset`() {
        assertTrue(WatchedTagService.buildDeleteBody("x", listOf(tag("usertag_7", "x", weight = 0)))!!.contains("tagweight_new=10"))
    }

    @Test
    fun `delete body matches the name after trimming`() {
        assertTrue(
            WatchedTagService.buildDeleteBody("  language:chinese  ", listOf(tag("usertag_9", "language:chinese")))!!
                .contains("modify_usertags%5B%5D=9"),
        )
    }

    @Test
    fun `delete body is null for an unknown name`() {
        assertNull(WatchedTagService.buildDeleteBody("nope", listOf(tag("usertag_1", "x"))))
        assertNull(WatchedTagService.buildDeleteBody("x", emptyList()))
    }

    @Test
    fun `delete body picks the exact row among similar names`() {
        val tags = listOf(tag("usertag_1", "language:japanese"), tag("usertag_2", "language:chinese"))
        assertTrue(WatchedTagService.buildDeleteBody("language:chinese", tags)!!.contains("=2&"))
    }

    // ── 请求路径 ──

    @Test
    fun `add posts a urlencoded body and returns the parsed list`() {
        server.enqueue(MockResponse().setBody(TAGS_PAGE).setHeader("Content-Type", "text/html"))

        val tags = service().addTag("language:chinese")

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("/mytags", recorded.path)
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/x-www-form-urlencoded"))
        assertTrue(recorded.body.readUtf8().contains("tagname_new=language%3Achinese"))

        assertEquals(3, tags.size)
        assertEquals("language:chinese", tags[0].name)
        assertEquals("language:chinese", tags[0].tagName)
        assertTrue(tags[0].watched)
        assertFalse(tags[0].hidden)
        assertEquals("#000000", tags[0].color)
        assertEquals(10, tags[0].tagWeight)
        // 空字符串的颜色 / 0 权重回退成 null，前端不必区分 "" 与缺省。
        assertNull(tags[1].color)
        assertNull(tags[1].tagWeight)
    }

    @Test
    fun `list gets mytags and parses it`() {
        server.enqueue(MockResponse().setBody(TAGS_PAGE))

        val tags = service().listTags()

        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        assertEquals(3, tags.size)
        assertEquals("doujinshi", tags[1].name)
        assertFalse(tags[1].watched)
    }

    @Test
    fun `delete reads first then posts the resolved row id`() {
        server.enqueue(MockResponse().setBody(TAGS_PAGE))
        server.enqueue(MockResponse().setBody(SINGLE_TAG_PAGE))

        val tags = service().deleteTag("doujinshi")

        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", second.method)
        val body = second.body.readUtf8()
        assertTrue(body.contains("usertag_action=mass"), body)
        assertTrue(body.contains("modify_usertags%5B%5D=67890"), body)

        assertEquals(1, tags.size)
        assertEquals("language:chinese", tags[0].name)
    }

    @Test
    fun `delete short-circuits without a POST for an unknown name`() {
        server.enqueue(MockResponse().setBody(TAGS_PAGE))

        val tags = service().deleteTag("nope")

        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        assertEquals(1, server.requestCount)
        assertEquals(3, tags.size)
    }

    @Test
    fun `expired session is rejected before any request`() {
        org.mockito.Mockito.doThrow(SiteSessionExpiredException())
            .`when`(sessionManager).requireValidSession()

        assertThrows(SiteSessionExpiredException::class.java) { service().listTags() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `open breaker is rejected before any request`() {
        `when`(availability.isBlocked()).thenReturn(true)

        assertThrows(EhUnavailableException::class.java) { service().listTags() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `transport failure records a breaker failure`() {
        runCatching { server.shutdown() } // 指向已关闭端口 → IOException

        assertThrows(EhUnavailableException::class.java) { service().listTags() }
        verify(availability).recordFailure(anyString())
    }

    @Test
    fun `non-2xx add response opens the breaker`() {
        server.enqueue(MockResponse().setResponseCode(500))

        assertThrows(EhUnavailableException::class.java) { service().addTag("x") }
        verify(availability).recordFailure(anyString())
    }

    @Test
    fun `logged-out core flag surfaces as a session problem`() {
        Settings.setLoginState(false)

        assertThrows(SiteSessionExpiredException::class.java) { service().listTags() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `preferWatchedSource requires login, closed breaker and live session`() {
        val service = service()
        assertTrue(service.preferWatchedSource())

        Settings.setLoginState(false)
        assertFalse(service.preferWatchedSource())

        Settings.setLoginState(true)
        `when`(availability.isBlocked()).thenReturn(true)
        assertFalse(service.preferWatchedSource())

        `when`(availability.isBlocked()).thenReturn(false)
        // isExpired(now) 带默认参数，按值打桩会锚死在打桩那一刻的时钟上。
        `when`(sessionManager.isExpired(anyLong())).thenReturn(true)
        assertFalse(service.preferWatchedSource())
    }

    @Test
    fun `preferWatchedSource never touches the network`() {
        service().preferWatchedSource()
        verify(availability, never()).recordFailure(anyString())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `request DTO defaults enable watching`() {
        val request = AddWatchedTagRequest(name = "x")
        assertTrue(request.watch)
        assertFalse(request.hidden)
    }

    @Test
    fun `dto carries both name aliases`() {
        val dto = WatchedTagDto(name = "a", tagName = "a", watched = true, hidden = false)
        assertEquals("a", dto.name)
        assertEquals("a", dto.tagName)
    }

    // ── fixtures ──

    private fun tag(id: String, name: String, weight: Int = 10) = UserTag().apply {
        userTagId = id
        tagName = name
        tagWeight = weight
    }

    private companion object {
        /**
         * 真实 EH 页面骨架：`#usertags_outer` 下第 0 个子元素是表头（解析器按下标
         * 跳过），每行 `id="usertag_<n>"` 且 `tagpreview/tagwatch/taghide/tagcolor/
         * tagweight` 都以同一后缀做元素 id（解析器按 `substring(7)` 取后缀）。
         * 第三行故意不带 tagwatch/tagcolor/tagweight，验证缺省分支。
         */
        const val TAGS_PAGE = """
            <div id="usertags_outer">
              <div>header child, skipped by the parser</div>
              <div class="gt" id="usertag_12345">
                <input id="tagpreview_12345" title="language:chinese">
                <input type="checkbox" id="tagwatch_12345" checked="checked">
                <input type="checkbox" id="taghide_12345">
                <input id="tagcolor_12345" placeholder="#000000">
                <input id="tagweight_12345" value="10">
              </div>
              <div class="gt" id="usertag_67890">
                <input id="tagpreview_67890" title="doujinshi">
                <input type="checkbox" id="tagwatch_67890">
                <input id="tagcolor_67890" placeholder="">
                <input id="tagweight_67890" value="0">
              </div>
              <div class="gt" id="usertag_11111">
                <input id="tagpreview_11111" title="male:sole">
                <input id="tagcolor_11111" placeholder="">
                <input id="tagweight_11111" value="0">
              </div>
            </div>
        """

        const val SINGLE_TAG_PAGE = """
            <div id="usertags_outer">
              <div>header child, skipped by the parser</div>
              <div class="gt" id="usertag_12345">
                <input id="tagpreview_12345" title="language:chinese">
                <input type="checkbox" id="tagwatch_12345" checked="checked">
                <input id="tagcolor_12345" placeholder="">
                <input id="tagweight_12345" value="10">
              </div>
            </div>
        """
    }
}




