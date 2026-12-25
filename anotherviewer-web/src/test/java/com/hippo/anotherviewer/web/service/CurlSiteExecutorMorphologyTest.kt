package com.hippo.anotherviewer.web.service

import okhttp3.Call
import okhttp3.Connection
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * P1-2：熔断喂入 / 形态分类 / junkPage 判定的测试钉死。
 *
 * 前三节直测 [CurlSiteExecutor] companion 的 internal 纯函数（零网络、零进程）；
 * 末节走集成接线：请求主机必须是 gallery 站点域名（intercept 的宿主校验），curl
 * 无法直接指向 127.0.0.1，故用一个本地「罐头响应」代理承接 curl 的 -x 绝对形式
 * 请求，直接回固定状态行/头/body（不转发任何真实站点），驱动真实 curl 进程走完
 * [CurlSiteExecutor.intercept] 全链路，钉住 形态 → onSiteRequestFailure /
 * onSiteRequestSuccess 回调的接线。
 */
class CurlSiteExecutorMorphologyTest {

    // ── morphologyFor ─────────────────────────────────────────────

    @Test
    fun `morphologyFor maps 2xx empty body to emptyBody2xx`() {
        assertEquals("emptyBody2xx", CurlSiteExecutor.morphologyFor(200, true))
        assertEquals("emptyBody2xx", CurlSiteExecutor.morphologyFor(204, true))
    }

    @Test
    fun `morphologyFor 2xx with body is not emptyBody2xx`() {
        // 生产不可达（intercept 仅在「非 2xx 或空 body」分支调用）；若被调用，
        // 落入 else 分支。
        assertEquals("http200", CurlSiteExecutor.morphologyFor(200, false))
    }

    @Test
    fun `morphologyFor keeps 403 429 and 5xx codes verbatim`() {
        assertEquals("http403", CurlSiteExecutor.morphologyFor(403, false))
        assertEquals("http429", CurlSiteExecutor.morphologyFor(429, false))
        assertEquals("http500", CurlSiteExecutor.morphologyFor(500, false))
        assertEquals("http503", CurlSiteExecutor.morphologyFor(503, false))
        // 403/429/5xx 空 body 不改变形态（emptyBody2xx 分支仅限 2xx）。
        assertEquals("http403", CurlSiteExecutor.morphologyFor(403, true))
    }

    @Test
    fun `morphologyFor aggregates other 4xx under http4xx`() {
        assertEquals("http4xx", CurlSiteExecutor.morphologyFor(404, false))
        assertEquals("http4xx", CurlSiteExecutor.morphologyFor(410, true))
    }

    @Test
    fun `morphologyFor falls back to http code for non 2xx-5xx`() {
        assertEquals("http0", CurlSiteExecutor.morphologyFor(0, false))
        assertEquals("http302", CurlSiteExecutor.morphologyFor(302, false))
    }

    // ── feedsCircuit ───────────────────────────────────────────────

    @Test
    fun `feedsCircuit accepts emptyBody2xx 403 and 5xx`() {
        assertTrue(CurlSiteExecutor.feedsCircuit("emptyBody2xx", 200))
        assertTrue(CurlSiteExecutor.feedsCircuit("http403", 403))
        assertTrue(CurlSiteExecutor.feedsCircuit("http500", 500))
        assertTrue(CurlSiteExecutor.feedsCircuit("http503", 503))
    }

    @Test
    fun `feedsCircuit rejects 404 429 3xx and code 0`() {
        assertFalse(CurlSiteExecutor.feedsCircuit("http4xx", 404))
        assertFalse(CurlSiteExecutor.feedsCircuit("http429", 429))
        assertFalse(CurlSiteExecutor.feedsCircuit("http302", 302))
        assertFalse(CurlSiteExecutor.feedsCircuit("http0", 0))
    }

    // ── isJunkPage2xx ──────────────────────────────────────────────

    private val junkBytes = "totally not html".toByteArray()

    @Test
    fun `isJunkPage2xx flags gallery page hosts without any angle bracket`() {
        assertTrue(CurlSiteExecutor.isJunkPage2xx("exhentai.org", "https://exhentai.org/g/1/t1/", junkBytes))
        assertTrue(CurlSiteExecutor.isJunkPage2xx("e-hentai.org", "https://e-hentai.org/g/1/t1/", junkBytes))
    }

    @Test
    fun `isJunkPage2xx spares image hosts`() {
        assertFalse(CurlSiteExecutor.isJunkPage2xx("lofi.e-hentai.org", "https://lofi.e-hentai.org/s/1/2.jpg", junkBytes))
        assertFalse(CurlSiteExecutor.isJunkPage2xx("ehgt.org", "https://ehgt.org/g/1/2.jpg", junkBytes))
    }

    @Test
    fun `isJunkPage2xx spares api endpoints`() {
        assertFalse(CurlSiteExecutor.isJunkPage2xx("e-hentai.org", "https://e-hentai.org/api.php", junkBytes))
        assertFalse(
            CurlSiteExecutor.isJunkPage2xx(
                "e-hentai.org", "https://forums.e-hentai.org/remoteapi.php?ex=1", junkBytes,
            )
        )
    }

    @Test
    fun `isJunkPage2xx spares bodies containing angle brackets`() {
        assertFalse(
            CurlSiteExecutor.isJunkPage2xx(
                "exhentai.org", "https://exhentai.org/g/1/t1/",
                "<html><body>gallery</body></html>".toByteArray(),
            )
        )
    }

    // ── 集成接线：本地罐头代理 → 真实 curl → intercept → 回调 ──────

    private class Recording {
        val failures = CopyOnWriteArrayList<String>()
        val successes = AtomicInteger()
    }

    private data class InterceptOutcome(
        val response: Response,
        val failures: List<String>,
        val successes: Int,
    )

    /**
     * 本地「罐头响应」代理：curl 经 -x 指到这里（请求主机必须是 gallery 站点
     * 域名，不能直连 127.0.0.1），收到绝对形式 GET 后直接把固定的状态行/头/
     * body 回给 curl，不转发到任何真实站点。
     */
    private class CannedProxy(
        private val statusLine: String,
        private val contentType: String?,
        private val body: ByteArray,
    ) : AutoCloseable {
        val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val running = AtomicBoolean(true)

        init {
            thread(isDaemon = true) {
                while (running.get()) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    thread(isDaemon = true) { serve(socket) }
                }
            }
        }

        private fun serve(socket: java.net.Socket) {
            try {
                socket.soTimeout = 5_000
                // 读掉请求头（\r\n\r\n 终止）再回响应，避免 curl 发送侧阻塞。
                val head = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    head.write(buf, 0, n)
                    val soFar = head.toByteArray()
                    if (soFar.size >= 4 &&
                        soFar[soFar.size - 4] == '\r'.code.toByte() &&
                        soFar[soFar.size - 3] == '\n'.code.toByte() &&
                        soFar[soFar.size - 2] == '\r'.code.toByte() &&
                        soFar[soFar.size - 1] == '\n'.code.toByte()
                    ) {
                        break
                    }
                }
                val response = buildString {
                    append(statusLine).append("\r\n")
                    if (contentType != null) {
                        append("Content-Type: ").append(contentType).append("\r\n")
                    }
                    append("Content-Length: ").append(body.size).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray() + body
                socket.getOutputStream().write(response)
                socket.getOutputStream().flush()
            } catch (_: Exception) {
                // 测试代理：任何 IO 异常只意味着放弃该连接。
            } finally {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }

        override fun close() {
            running.set(false)
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
        }
    }

    /** gallery 主机路径上 intercept 不会调 chain 的其它方法，FakeChain 仅需 request()。 */
    private class FakeChain(private val request: Request) : Interceptor.Chain {
        override fun request(): Request = request
        override fun proceed(request: Request): Response =
            throw UnsupportedOperationException("gallery site host must short-circuit into curl")
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun runIntercept(proxy: CannedProxy, url: String = "http://e-hentai.org/g/1/t1/"): InterceptOutcome {
        val rec = Recording()
        val executor = CurlSiteExecutor(
            cookieJar = CookieJar.NO_COOKIES,
            proxy = { Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)) },
            maxTimeoutSec = 10,
            onSiteRequestFailure = { rec.failures += it },
            onSiteRequestSuccess = { rec.successes.incrementAndGet() },
        )
        val response = executor.intercept(FakeChain(Request.Builder().url(url).build()))
        return InterceptOutcome(response, rec.failures.toList(), rec.successes.get())
    }

    @Test
    fun `intercept feeds emptyBody2xx to the failure callback on 2xx empty body`() {
        CannedProxy("HTTP/1.1 200 OK", "text/html", ByteArray(0)).use { proxy ->
            val outcome = runIntercept(proxy)
            assertEquals(200, outcome.response.code)
            assertEquals(listOf("emptyBody2xx"), outcome.failures)
            assertEquals(0, outcome.successes)
        }
    }

    @Test
    fun `intercept reports success for 2xx html body`() {
        CannedProxy(
            "HTTP/1.1 200 OK", "text/html; charset=UTF-8",
            "<html><body><a href='#'>gallery</a></body></html>".toByteArray(),
        ).use { proxy ->
            val outcome = runIntercept(proxy)
            assertEquals(200, outcome.response.code)
            assertTrue(outcome.failures.isEmpty(), "真实 HTML 不应喂熔断: ${outcome.failures}")
            assertEquals(1, outcome.successes)
        }
    }

    @Test
    fun `intercept feeds nonHtmlBody2xx for gallery page junk body`() {
        CannedProxy("HTTP/1.1 200 OK", "text/html", "soft blocked page, no markup".toByteArray()).use { proxy ->
            val outcome = runIntercept(proxy)
            assertEquals(200, outcome.response.code)
            assertEquals(listOf("nonHtmlBody2xx"), outcome.failures)
            assertEquals(0, outcome.successes)
        }
    }

    @Test
    fun `intercept feeds http403 to the failure callback`() {
        CannedProxy("HTTP/1.1 403 Forbidden", "text/html", ByteArray(0)).use { proxy ->
            val outcome = runIntercept(proxy)
            assertEquals(403, outcome.response.code)
            assertEquals(listOf("http403"), outcome.failures)
            assertEquals(0, outcome.successes)
        }
    }

    @Test
    fun `intercept does not feed the circuit nor report success for 404`() {
        CannedProxy("HTTP/1.1 404 Not Found", "text/html", ByteArray(0)).use { proxy ->
            val outcome = runIntercept(proxy)
            assertEquals(404, outcome.response.code)
            assertTrue(outcome.failures.isEmpty(), "404 属单页缺失，不应喂熔断: ${outcome.failures}")
            assertEquals(0, outcome.successes)
        }
    }
}