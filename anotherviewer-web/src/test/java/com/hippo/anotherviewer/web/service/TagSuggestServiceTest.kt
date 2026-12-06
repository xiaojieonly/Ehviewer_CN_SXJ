package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hippo.anotherviewer.web.dto.TagSuggestionDto
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * [TagSuggestService] 的单元测试。
 *
 * 补全请求体是本站与 EH 唯一的耦合面（方法名 `tagsuggest`、参数名 `text`），
 * 写错站点就回空 `{"tags":[]}` 而且**不报错**——所以逐字段断言请求形状，
 * 并把站点回来的 `ns`/`tn` 解析也钉住。
 *
 * 本地词库是主路径，默认在下面被 mock 成空（于是这些用例都走站点分支）；
 * `local dictionary hit` 那组反过来验证命中本地时**不再打站点**。
 *
 * 站点地址由核心 [com.hippo.anotherviewer.client.SiteUrl] 拼死，测试客户端因此
 * 装了个重写 Host 的拦截器（照 [WatchedTagServiceTest] 的做法），不依赖外网。
 */
class TagSuggestServiceTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val json: ObjectMapper = jacksonObjectMapper()
    private lateinit var dictionary: TagDictionaryService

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
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun service(): TagSuggestService {
        val sessionManager = mock(SiteSessionManager::class.java)
        `when`(sessionManager.okHttpClient).thenReturn(client)
        dictionary = mock(TagDictionaryService::class.java)
        return TagSuggestService(sessionManager, dictionary)
    }

    private fun respond(body: String, code: Int = 200) {
        server.enqueue(
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
    }

    private fun takeRequest(): RecordedRequest = server.takeRequest()

    /** 取出请求体里的 `text` 字段（其余断言直接读整棵树）。 */
    private fun sentText(): String = json.readTree(takeRequest().body.readUtf8()).path("text").asText()

    @Test
    fun `sends tagsuggest method and text on the api host`() {
        respond("""{"tags":{"1067":{"ns":"female","tn":"futanari"}}}""")
        service().suggest("futa")

        val recorded = takeRequest()
        assertEquals("/api.php", recorded.requestUrl?.encodedPath)
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        val sent = json.readTree(recorded.body.readUtf8())
        assertEquals("tagsuggest", sent.path("method").asText())
        assertEquals("futa", sent.path("text").asText())
    }

    @Test
    fun `parses namespace and tag`() {
        respond(
            """{"tags":{"1067":{"ns":"female","tn":"futanari"},"2":{"ns":"misc","tn":"futanari only"}}}""",
        )
        val result = service().suggest("futa")

        assertEquals(2, result.size)
        assertEquals("female", result[0].namespace)
        assertEquals("futanari", result[0].tag)
        assertEquals("misc", result[1].namespace)
        assertEquals("futanari only", result[1].tag)
        // 站点 id 留着做 :key——同名标签在不同命名空间下会撞名。
        assertEquals("1067", result[0].id)
    }

    @Test
    fun `keeps a namespaced query as typed`() {
        // 带冒号时站点按命名空间过滤，必须原样送出。
        respond("""{"tags":{"1067":{"ns":"female","tn":"futanari"}}}""")
        service().suggest("female:futa")

        assertEquals("female:futa", sentText())
    }

    @Test
    fun `trims the needle`() {
        respond("""{"tags":{}}""")
        service().suggest("  futanari  ")

        assertEquals("futanari", sentText())
    }

    @Test
    fun `blank input skips the site`() {
        assertTrue(service().suggest("   ").isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `empty tags object yields empty list`() {
        respond("""{"tags":{}}""")
        assertTrue(service().suggest("zzzz").isEmpty())
    }

    @Test
    fun `non 200 degrades to empty list`() {
        respond("""{"error":"boom"}""", code = 500)
        assertTrue(service().suggest("futa").isEmpty())
    }

    @Test
    fun `malformed json degrades to empty list`() {
        respond("<html>not json</html>")
        assertTrue(service().suggest("futa").isEmpty())
    }

    @Test
    fun `entry without a tag name is skipped`() {
        // 站点偶尔给空 tn；没有标签名的候选对用户没意义。
        respond("""{"tags":{"1":{"ns":"female","tn":""},"2":{"ns":"misc","tn":"ok"}}}""")
        val result = service().suggest("futa")

        assertEquals(1, result.size)
        assertEquals("ok", result.single().tag)
    }

    @Test
    fun `network failure degrades to empty list`() {
        server.shutdown()
        assertTrue(service().suggest("futa").isEmpty())
    }

    // ---- 本地词库优先 ----

    @Test
    fun `local hit is returned without touching the site`() {
        val result = service().also {
            `when`(dictionary.suggest("百合")).thenReturn(
                listOf(TagSuggestionDto("female", "yuri", "female:yuri", "百合")),
            )
        }.suggest("百合")

        assertEquals("yuri", result.single().tag)
        assertEquals("百合", result.single().translated)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `local miss falls back to the site`() {
        respond("""{"tags":{"1067":{"ns":"female","tn":"futanari"}}}""")
        val result = service().suggest("futa")

        assertEquals("futanari", result.single().tag)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `site results carry no translation`() {
        // 站点 tagsuggest 只有英文；translated 留空，前端才知道不显示译名。
        respond("""{"tags":{"1067":{"ns":"female","tn":"futanari"}}}""")
        assertNull(service().suggest("futa").single().translated)
    }
}
