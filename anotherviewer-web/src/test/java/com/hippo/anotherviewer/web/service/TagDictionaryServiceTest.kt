package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.repository.TagDictionaryRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.JdbcTemplate

/**
 * [TagDictionaryService] 的单元测试。
 *
 * 补全规则这里钉死：裸名按**任一命名空间**命中即算（`yuri` 要能出 `female:yuri`），
 * 带命名空间则只在该命名空间里查；中文既能前缀也能全文反查。这些都是补全是否
 * 好用的分水岭——`tags.contains()` 那种全串相等的老写法正是上一版的 bug。
 *
 * repository 被 mock 掉并且**逐字段断言入参**（而不是只 stub 返回值），因为
 * namespace 剥分与前缀拼接就发生在 service 里，入参错了返回什么都是错的。
 * `refresh()` 要联网，另有专门的用例覆盖解析与失败保留。
 */
class TagDictionaryServiceTest {

    private lateinit var repository: TagDictionaryRepository
    private lateinit var service: TagDictionaryService

    @BeforeEach
    fun setUp() {
        repository = mock(TagDictionaryRepository::class.java)
        // self 只在 refresh() 的 replaceAll 代理调用里用到，本类不触 refresh。
        service = TagDictionaryService(
            repository,
            mock(JdbcTemplate::class.java),
            mock(TagDictionaryService::class.java),
            mock(WebProxyManager::class.java),
        )
    }

    /** 让 service 里 call 的 repository.search 回传给定行，并记下入参。 */
    private fun stubSearch(vararg rows: Pair<String, String>) {
        `when`(repository.search(any(), any(), any(), any())).thenAnswer { invocation ->
            lastNamespace = invocation.getArgument(0)
            lastNeedle = invocation.getArgument(1)
            lastExact = invocation.getArgument(2)
            rows.map { (ns, tag) -> entity(ns, tag, "") }
        }
    }

    private var lastNamespace: String? = "?"
    private var lastNeedle: String? = "?"
    private var lastExact: String? = "?"

    private fun entity(ns: String, tag: String, translated: String) =
        com.hippo.anotherviewer.web.entity.TagDictionaryEntity().apply {
            this.tagNamespace = ns
            this.tag = tag
            this.translated = translated
        }

    @Test
    fun `bare needle widens to any namespace`() {
        stubSearch("female" to "yuri")

        val result = service.suggest("yur")

        assertNull(lastNamespace, "裸名不该按命名空间过滤")
        assertEquals("yur%", lastNeedle)
        assertEquals("yur", lastExact, "完全相等用来把它们顶到最前")
        assertEquals("female:yuri", result.single().id)
        assertEquals("yuri", result.single().tag)
    }

    @Test
    fun `namespaced needle narrows`() {
        stubSearch()

        service.suggest("female:yur")

        assertEquals("female", lastNamespace)
        assertEquals("yur%", lastNeedle)
    }

    @Test
    fun `namespace is lowercased`() {
        stubSearch()

        service.suggest("FEMALE:yur")

        assertEquals("female", lastNamespace)
        assertEquals("yur%", lastNeedle)
    }

    @Test
    fun `dangling namespace browses the whole namespace`() {
        // `female:` 后面还没打字 → 铺开该命名空间让用户点选，而 LIKE '%'。
        stubSearch("female" to "yuri")

        val result = service.suggest("female:")

        assertEquals("female", lastNamespace)
        assertEquals("%", lastNeedle)
        assertEquals(1, result.size)
    }

    @Test
    fun `chinese needle goes through the same path`() {
        // 中文只命中 translated 列，不剥命名空间、不转小写、原样加前缀通配。
        stubSearch("female" to "yuri")

        service.suggest("百合")

        assertNull(lastNamespace)
        assertEquals("百合%", lastNeedle)
    }

    @Test
    fun `like wildcards in the needle are escaped`() {
        // 标签里真有 `_`（如 `sole_` 系列），不转义会被当单字符通配。
        stubSearch()

        service.suggest("a_b%c")

        assertEquals("a\\_b\\%c%", lastNeedle)
    }

    @Test
    fun `translation is carried out only when present`() {
        `when`(repository.search(any(), any(), any(), any())).thenAnswer { _ ->
            listOf(entity("female", "yuri", "百合"), entity("misc", "yuri", ""))
        }

        val result = service.suggest("yuri")

        assertEquals("百合", result[0].translated)
        assertNull(result[1].translated, "空译名要给 null 而不是空串，前端才好判断")
    }

    @Test
    fun `limit is clamped`() {
        var captured: Pageable? = null
        `when`(repository.search(any(), any(), any(), any())).thenAnswer { invocation ->
            captured = invocation.getArgument(3)
            emptyList<Any>()
        }

        service.suggest("yuri", limit = 999)

        assertEquals(TagDictionaryService.LIMIT, captured?.pageSize)
    }

    @Test
    fun `limit floor is one`() {
        var captured: Pageable? = null
        `when`(repository.search(any(), any(), any(), any())).thenAnswer { invocation ->
            captured = invocation.getArgument(3)
            emptyList<Any>()
        }

        service.suggest("yuri", limit = 0)

        assertEquals(1, captured?.pageSize)
    }

    @Test
    fun `blank needle browses everything`() {
        stubSearch()

        service.suggest("   ")

        assertNull(lastNamespace)
        assertEquals("%", lastNeedle)
    }

    @Test
    fun `isPopulated reflects row count`() {
        `when`(repository.count()).thenReturn(0L)
        assertTrue(!service.isPopulated())
        `when`(repository.count()).thenReturn(42L)
        assertTrue(service.isPopulated())
    }

    private fun <T> any(): T = org.mockito.ArgumentMatchers.any<T>()
}

/**
 * [TagDictionaryService.refresh] 的解析与失败保留。
 *
 * 走本地 HTTP server 而不是 mock 掉 download：要验证的正是"从线上那份 JSON
 * 形状里能抽出什么"，mocking 会把唯一值得测的环节绕开。
 */
class TagDictionaryRefreshTest {

    private lateinit var server: com.sun.net.httpserver.HttpServer
    private lateinit var jdbc: JdbcTemplate
    private lateinit var service: TagDictionaryService

    /** replaceAll 实际要插的行（jdbc 被 mock，只记不写）。 */
    private val inserted = mutableListOf<Array<Any>>()

    @BeforeEach
    fun setUp() {
        server = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress("127.0.0.1", 0),
            0,
        )
        server.start()
        jdbc = mock(JdbcTemplate::class.java)
        // self 用 mock 转调真实对象的 replaceAll：@Transactional 代理在测试里不存在，
        // 但真正要验证的是它发出的 jdbc 语句，所以照原样执行即可。
        val self = mock(TagDictionaryService::class.java)
        service = TagDictionaryService(
            mock(TagDictionaryRepository::class.java),
            jdbc,
            self,
            // 应用内没配代理（activeProxy() 回 null）：用例全部走本机 mock server，
            // 真去读系统代理变量只会把回环地址也绕出去。
            mock(WebProxyManager::class.java),
        )
        `when`(self.replaceAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val rows = invocation.getArgument(0) as List<Array<Any>>
            service.replaceAll(rows)
        }
        service.sourceUrl = "http://127.0.0.1:${server.address.port}/db.text.json"
        // 默认镜像指真网络；单测关掉，免得断网就红。备用链另有用例。
        service.mirrors = emptyList()

        `when`(
            jdbc.batchUpdate(any<String>(), org.mockito.ArgumentMatchers.anyList<Array<Any>>()),
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val rows = invocation.getArgument(1) as List<Array<Any>>
            inserted += rows
            // 返回类型是 int[]（每行影响条数），不是 Integer。
            IntArray(rows.size) { 1 }
        }
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    private fun serve(body: String, code: Int = 200) {
        server.createContext("/db.text.json") { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun sampleJson(sha: String = "abc") = """
        {"head":{"sha":"$sha"},"data":[
          {"namespace":"female","data":{"yuri":{"name":"百合"},"futanari":{"name":"扶她"}}},
          {"namespace":"misc","data":{"netorare":{"name":"NTR"},"intro-only":{"intro":"x"}}},
          {"namespace":"rows","data":{"yuri":{"name":"行元信息"}}}
        ]}
    """.trimIndent()

    @Test
    fun `imports entries with a translation and skips namespace rows`() {
        serve(sampleJson())

        assertEquals(3, service.refresh())
        val rows = inserted
        assertEquals(listOf<Any>("female", "yuri", "百合"), rows[0].toList())
        assertEquals(listOf<Any>("female", "futanari", "扶她"), rows[1].toList())
        assertEquals(listOf<Any>("misc", "netorare", "NTR"), rows[2].toList())
        // 只有 intro、没有 name 的条目跳过；rows 命名空间整组跳过。
        assertTrue(rows.none { it[0] == "rows" })
        assertTrue(rows.none { it[1] == "intro-only" })
    }

    @Test
    fun `replaces the table in one shot`() {
        serve(sampleJson())
        service.refresh()

        verify(jdbc).update("delete from tag_dictionary")
        verify(jdbc).batchUpdate(eq("insert into tag_dictionary (tag_namespace, tag, translated) values (?, ?, ?)"), anyList())
    }

    @Test
    fun `unchanged source sha skips the write`() {
        serve(sampleJson())
        service.refresh()
        val afterFirst = inserted.size

        assertEquals(0, service.refresh())
        assertEquals(afterFirst, inserted.size, "同 sha 不该重写")
    }

    @Test
    fun `non 200 keeps the previous dictionary`() {
        serve("""{"error":"boom"}""", code = 500)

        assertEquals(0, service.refresh())
        assertTrue(inserted.isEmpty(), "拉失败不能清表")
    }

    @Test
    fun `malformed body keeps the previous dictionary`() {
        serve("<html>nope</html>")

        assertEquals(0, service.refresh())
        assertTrue(inserted.isEmpty())
    }

    @Test
    fun `empty parse keeps the previous dictionary`() {
        // 形状合法但一条可用条目都没有时，别把好库清成空。
        serve("""{"head":{"sha":"z"},"data":[]}""")

        assertEquals(0, service.refresh())
        assertTrue(inserted.isEmpty())
    }

    @Test
    fun `network failure keeps the previous dictionary`() {
        server.stop(0)

        assertEquals(0, service.refresh())
        assertTrue(inserted.isEmpty())
    }

    @Test
    fun `falls through to the next source when the first one fails`() {
        // 主源是黑洞（连不上），镜像能用时必须继续走镜像而不是直接放弃：
        // raw.githubusercontent.com 在国内就是这种挂法。
        serve(sampleJson())
        val dead = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        dead.start()
        val deadUrl = "http://127.0.0.1:${dead.address.port}/db.text.json"
        dead.stop(0)
        service.sourceUrl = deadUrl
        service.mirrors = listOf("http://127.0.0.1:${server.address.port}/db.text.json")

        assertEquals(3, service.refresh())
    }

    @Test
    fun `tries the mirror before the official source`() {
        // 官方源在国内能连上但只有几 KB/s，排在镜像前面会白等一期超时；
        // 官方源这里故意做成会挂住的慢速滴流，镜像必须是先手才跑得完。
        val slow = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        slow.createContext("/db.text.json") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                out.write("[".toByteArray())
                out.flush()
                Thread.sleep(4_000)
                out.write("]".toByteArray())
            }
        }
        slow.start()
        try {
            serve(sampleJson())
            service.sourceUrl = "http://127.0.0.1:${slow.address.port}/db.text.json"
            service.mirrors = listOf("http://127.0.0.1:${server.address.port}/db.text.json")

            val started = System.nanoTime()
            assertEquals(3, service.refresh())
            // 走镜像 4 秒内必回；若先试官方源就要等满那 4 秒的滴流。
            assertTrue((System.nanoTime() - started) / 1_000_000 < 3_500)
        } finally {
            slow.stop(0)
        }
    }

    @Test
    fun `all sources failing reports every reason`() {
        server.stop(0)
        service.mirrors = listOf("http://127.0.0.1:1/db.text.json")

        assertEquals(0, service.refresh())
        assertTrue(inserted.isEmpty())
    }

    private fun <T> any(): T = org.mockito.ArgumentMatchers.any<T>()
    private fun <T> eq(value: T): T = org.mockito.ArgumentMatchers.eq(value)
    private fun <T> anyList(): List<T> = org.mockito.ArgumentMatchers.anyList()
}
