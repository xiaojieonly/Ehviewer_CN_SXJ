package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.repository.TagDictionaryRepository
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.jdbc.core.JdbcTemplate
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * [TagDictionaryService] 双线路竞速（应用代理 + 直连）的行为测试。
 *
 * 背景（生产 2026-12-26 三连败 00:36/00:47/00:53）：nas143 上 v2rayA 代理线路
 * 到 jsdelivr 系实测只有 16-19 KB/s，4.3 MB 词库在 45 秒总时限内只能拉到
 * 0.73-0.86 MB 就被掐断；同一时刻直连 cdn.jsdelivr.net 7.5 秒、gcore 4.4 秒
 * 下完完全量（2026-12-26 01:10 实测）。修复让每个源把「应用配置的代理」与
 * 「直连」两条线路并行竞速，谁先下完好算谁的。
 *
 * 行为用例用 **127.0.0.2** 冒充"外网域名"：线路豁免名单只认 127.0.0.1 /
 * localhost 字符串，127.0.0.2 同为回环但不被豁免，于是走完整的双线路逻辑，
 * 测试不依赖真实外网。
 */
class TagDictionaryDualRouteTest {

    private lateinit var directGood: HttpServer
    private lateinit var poisonProxy: HttpServer
    private lateinit var goodProxy: HttpServer
    private lateinit var jdbc: JdbcTemplate
    private lateinit var proxyManager: WebProxyManager
    private lateinit var service: TagDictionaryService

    /** replaceAll 实际要插的行（jdbc 被 mock，只记不写）。 */
    private val inserted = mutableListOf<Array<Any>>()

    @BeforeEach
    fun setUp() {
        directGood = HttpServer.create(InetSocketAddress("127.0.0.2", 0), 0)
        poisonProxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        goodProxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        jdbc = mock(JdbcTemplate::class.java)
        proxyManager = mock(WebProxyManager::class.java)
        // self 用 mock 转调真实对象的 replaceAll：@Transactional 代理在测试里不存在，
        // 但真正要验证的是它发出的 jdbc 语句，所以照原样执行即可。
        val self = mock(TagDictionaryService::class.java)
        service = TagDictionaryService(
            mock(TagDictionaryRepository::class.java),
            jdbc,
            self,
            proxyManager,
        )
        `when`(self.replaceAll(org.mockito.ArgumentMatchers.anyList())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val rows = invocation.getArgument(0) as List<Array<Any>>
            service.replaceAll(rows)
        }
        `when`(
            jdbc.batchUpdate(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyList<Array<Any>>()),
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val rows = invocation.getArgument(1) as List<Array<Any>>
            inserted += rows
            IntArray(rows.size) { 1 }
        }
        service.mirrors = emptyList()
    }

    @AfterEach
    fun tearDown() {
        directGood.stop(0)
        poisonProxy.stop(0)
        goodProxy.stop(0)
    }

    private fun sampleJson(sha: String = "dual-route") = """
        {"head":{"sha":"$sha"},"data":[
          {"namespace":"female","data":{"yuri":{"name":"百合"},"futanari":{"name":"扶她"}}},
          {"namespace":"misc","data":{"netorare":{"name":"NTR"}}}
        ]}
    """.trimIndent()

    /** 模拟"能完整下完词库"的源服务器。 */
    private fun serveJson(server: HttpServer) {
        server.createContext("/db.text.json") { exchange ->
            val bytes = sampleJson().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    private fun stubProxy(port: Int): Proxy {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        `when`(proxyManager.activeProxy()).thenReturn(proxy)
        return proxy
    }

    @Test
    fun `poisoned proxy route cannot block the good direct route`() {
        // 旧行为（只走配置代理）下本例回 0：唯一线路被 502 掐死。
        // 双线路竞速后，直连腿必须照常下完并胜出 —— 这就是生产故障的复现用例。
        serveJson(directGood)
        poisonProxy.createContext("/") { exchange ->
            exchange.sendResponseHeaders(502, -1)
            exchange.close()
        }
        poisonProxy.start()
        stubProxy(poisonProxy.address.port)
        service.sourceUrl = "http://127.0.0.2:${directGood.address.port}/db.text.json"

        assertEquals(3, service.refresh(), "代理腿 502 时直连腿应下完词库")
        assertEquals(3, inserted.size, "应恰好插入 3 行（与 RefreshTest 同一记行口径）")
    }

    @Test
    fun `dead direct route falls back to the proxy route`() {
        // 模拟"直连被墙"：源指向一个已关闭的回环端口，直连腿立即被拒；
        // 代理腿必须照常把词库带回来（竞速不能把代理线路弄丢）。
        val dead = HttpServer.create(InetSocketAddress("127.0.0.2", 0), 0)
        dead.start()
        val deadPort = dead.address.port
        dead.stop(0)
        goodProxy.createContext("/") { exchange ->
            val bytes = sampleJson().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        goodProxy.start()
        stubProxy(goodProxy.address.port)
        service.sourceUrl = "http://127.0.0.2:$deadPort/db.text.json"

        assertEquals(3, service.refresh(), "直连被拒时代理腿应把下载带回来")
    }

    @Test
    fun `routesFor races the configured proxy and direct for external hosts`() {
        val proxy = stubProxy(20171)
        val routes = service.routesFor(
            "https://cdn.jsdelivr.net/gh/EhTagTranslation/DatabaseReleases@master/db.text.json",
        )
        assertEquals(2, routes.size, "配了代理时外网域名应同时竞速代理与直连两条线路")
        assertSame(proxy, routes[0], "第一条线路应是应用配置的那个代理")
        assertNull(routes[1], "第二条线路应是直连")
    }

    @Test
    fun `routesFor keeps loopback hosts direct-only`() {
        stubProxy(20171)
        // 本机回环不走代理，否则测试里的本地 HTTP server 连不上。
        assertEquals(listOf<Proxy?>(null), service.routesFor("http://127.0.0.1:8080/db.text.json"))
        assertEquals(listOf<Proxy?>(null), service.routesFor("http://localhost:8080/db.text.json"))
    }

    @Test
    fun `routesFor is direct-only when no proxy is configured`() {
        `when`(proxyManager.activeProxy()).thenReturn(null)
        assertEquals(listOf<Proxy?>(null), service.routesFor("https://gcore.jsdelivr.net/x/db.text.json"))
    }
}
