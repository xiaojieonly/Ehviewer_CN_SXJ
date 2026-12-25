package com.hippo.anotherviewer.web.service

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.ProxySelector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins [EhAvailabilityService] state machine semantics
 * (docs/plan-2026-08-30-eh-circuit-breaker.md §3.1): UNKNOWN initial state,
 * recordFailure → DOWN + downAt/lastReason, recordSuccess → UP, probeNow
 * outcomes, and the single-flight guard.
 */
class EhAvailabilityServiceTest {

    /** 无代理管理器（直连本机 HttpServer 的探针测试用）。 */
    private fun noProxyManager(): WebProxyManager {
        val m = mock(WebProxyManager::class.java)
        `when`(m.selector()).thenReturn(object : ProxySelector() {
            override fun select(uri: java.net.URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, ioe: IOException) {}
        })
        `when`(m.authenticator()).thenReturn(okhttp3.Authenticator { route, response -> null })
        return m
    }

    private fun service(probe: () -> Boolean = { true }): EhAvailabilityService =
        EhAvailabilityService(noProxyManager(), "https://e-hentai.org", 5000, probe = probe)

    // ── state machine ──────────────────────────────────────────

    @Test
    fun `initial state is UNKNOWN and not blocked`() {
        val s = service()
        assertFalse(s.isBlocked())
        val status = s.status()
        assertEquals("UNKNOWN", status.state)
        assertNull(status.downAt)
        assertNull(status.lastReason)
        assertNull(status.lastProbeAt)
    }

    @Test
    fun `recordFailure sets DOWN with downAt and reason until recordSuccess`() {
        val s = service()
        s.recordFailure("connect timed out")

        assertTrue(s.isBlocked())
        val status = s.status()
        assertEquals("DOWN", status.state)
        assertNotNull(status.downAt)
        assertEquals("connect timed out", status.lastReason)

        s.recordSuccess()
        assertFalse(s.isBlocked())
        assertEquals("UP", s.status().state)
        assertNull(s.status().downAt)
        assertNull(s.status().lastReason)
    }

    @Test
    fun `probeNow success transitions to UP and records the probe time`() {
        val s = service { true }
        assertTrue(s.probeNow())
        assertEquals("UP", s.status().state)
        assertNotNull(s.status().lastProbeAt)
        assertFalse(s.isBlocked())
    }

    @Test
    fun `probeNow failure transitions to DOWN and returns false`() {
        val s = service { false }
        assertFalse(s.probeNow())
        assertTrue(s.isBlocked())
        val status = s.status()
        assertEquals("DOWN", status.state)
        assertNotNull(status.downAt)
        assertNotNull(status.lastProbeAt)
    }

    @Test
    fun `probeNow exception transitions to DOWN and records the message`() {
        val s = service { throw IOException("connection reset") }
        assertFalse(s.probeNow())
        assertTrue(s.isBlocked())
        assertEquals("connection reset", s.status().lastReason)
    }

    // ── single flight ──────────────────────────────────────────

    @Test
    fun `concurrent probeNow callers share one probe and return the current result`() {
        val invocations = AtomicInteger(0)
        val probeStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val s = service {
            invocations.incrementAndGet()
            probeStarted.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS), "probe release timed out")
            true
        }

        val first = Thread { s.probeNow() }
        first.start()
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS), "first probe never started")

        // Second concurrent caller must not issue a second HEAD: it reports the
        // current result (not blocked → true) without touching the probe.
        assertTrue(s.probeNow())
        assertEquals(1, invocations.get(), "only one real probe may run")

        release.countDown()
        first.join(5000)
        assertEquals(1, invocations.get())
        assertEquals("UP", s.status().state)
    }

    // ── probeHttp (real HTTP path via JDK HttpServer) ─────────

    private fun echoServer(status: Int): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}/"
    }

    private fun echoServerWithBody(status: Int, body: String): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}/"
    }

    @AfterEach
    fun stopServers() {
        servers.forEach { it.stop(0) }
        servers.clear()
    }

    private val servers = mutableListOf<HttpServer>()

    @Test
    fun `probeHttp treats 2xx and 3xx as reachable`() {
        // probeHttp 是原始 HTTP 探测（仅更新 lastReason）；状态转换由 probeNow 完成。
        // P0-1 规则变更：2xx 且空 body 现按软质失败计（isSoftDownBody），200 用例必须带真实 body；
        // 3xx 空 body 仍是合法重定向。
        val (s2xx, u2) = echoServerWithBody(200, "<html>ok</html>")
        servers.add(s2xx)
        val ok = EhAvailabilityService(noProxyManager(), u2, 5000)
        assertTrue(ok.probeHttp())

        val (s3xx, u3) = echoServer(302)
        servers.add(s3xx)
        val redirect = EhAvailabilityService(noProxyManager(), u3, 5000)
        assertTrue(redirect.probeHttp())
    }

    @Test
    fun `probeHttp treats 2xx empty body as soft-down failure (P0-1)`() {
        // echoServer(200) 以 -1 长度发响应头＝无 body：正是 2026-12-26 事故的软阻断签名。
        val (server, url) = echoServer(200)
        servers.add(server)
        val h = EhAvailabilityService(noProxyManager(), url, 5000)
        assertFalse(h.probeHttp())
        assertEquals("probe 2xx empty body", h.status().lastReason)
    }

    @Test
    fun `probeHttp treats 404 as a DOWN failure with the status reason`() {
        val (server, url) = echoServer(404)
        servers.add(server)
        val h = EhAvailabilityService(noProxyManager(), url, 5000)
        assertFalse(h.probeHttp())
        assertEquals("probe HTTP 404", h.status().lastReason)
        // 经 probeNow 落库为 DOWN（模拟一个失败探测完整链路）。
        assertFalse(h.probeNow())
        assertEquals("DOWN", h.status().state)
    }

    @Test
    fun `probeHttp failure reason comes from the exception message`() {
        // 不可解析的 host（DNS 失败）→ 异常路径 → lastReason 来自 exception。
        val s = EhAvailabilityService(noProxyManager(), "https://eh-unreachable-zzz.invalid", 2000)
        assertFalse(s.probeHttp())
        assertTrue(s.status().lastReason!!.isNotBlank())
    }

    // ── IP bans (2026-12-11 incident: ban page masked as healthy result) ──

    private val banText =
        "Your IP address has been temporarily banned due to an excessive request rate. " +
            "The ban expires in 8 hours and 41 minutes"

    @Test
    fun `recordBan blocks until parsed expiry and exposes bannedUntil`() {
        val s = service()
        val before = System.currentTimeMillis()
        s.recordBan(banText)
        val expected = before + (8L * 60 + 41) * 60_000
        assertTrue(
            kotlin.math.abs(s.bannedUntilMs() - expected) < 5_000,
            "bannedUntil ${s.bannedUntilMs()} vs $expected"
        )
        assertTrue(s.isBlocked())
        assertEquals("DOWN", s.status().state)
        assertEquals(s.bannedUntilMs(), s.status().bannedUntil)
    }

    @Test
    fun `recordBan without parsable ttl falls back to twelve hours`() {
        val s = service()
        val before = System.currentTimeMillis()
        s.recordBan("Your IP address has been temporarily banned")
        val expected = before + 12L * 60 * 60 * 1000
        assertTrue(kotlin.math.abs(s.bannedUntilMs() - expected) < 5_000)
    }

    @Test
    fun `onUpstreamError classifies ban pages and recordSuccess clears the ban`() {
        val s = service()
        assertTrue(s.onUpstreamError(banText))
        assertFalse(s.onUpstreamError("Read timed out"))
        assertTrue(s.isBlocked())
        s.recordSuccess()
        assertFalse(s.isBlocked())
        assertEquals(0L, s.bannedUntilMs())
        assertNull(s.status().bannedUntil)
    }

    @Test
    fun `ban expiry restores UP instead of staying blocked forever`() {
        val s = service()
        s.recordBan("Your IP address has been temporarily banned. The ban expires in 1 second")
        assertTrue(s.isBlocked())
        Thread.sleep(1_200)
        assertFalse(s.isBlocked(), "expired ban must not keep the site blocked")
        assertEquals(0L, s.bannedUntilMs())
        val status = s.status()
        assertEquals("UP", status.state)
        assertNull(status.bannedUntil)
        assertNull(status.downAt)
        assertNull(status.lastReason)
    }

    // ── download-phase bans: short fallback, parsed TTL wins ──────────

    @Test
    fun `onDownloadBan ignores non-ban text and leaves the service unblocked`() {
        val s = service()
        assertFalse(s.onDownloadBan("Read timed out"))
        assertFalse(s.onDownloadBan(""))
        assertFalse(s.onDownloadBan(null))
        assertFalse(s.isBlocked())
        assertEquals(0L, s.bannedUntilMs())
        val status = s.status()
        assertEquals("UNKNOWN", status.state)
        assertNull(status.bannedUntil)
        assertNull(status.lastReason)
    }

    @Test
    fun `onDownloadBan without parsable ttl uses the ten minute fallback not twelve hours`() {
        val s = service()
        val before = System.currentTimeMillis()
        assertTrue(s.onDownloadBan("Your IP address has been temporarily banned"))
        val delta = s.bannedUntilMs() - before
        assertTrue(
            delta in EhAvailabilityService.DOWNLOAD_BAN_FALLBACK_MS..(EhAvailabilityService.DOWNLOAD_BAN_FALLBACK_MS + 5_000),
            "expected ~10min fallback, got delta=$delta"
        )
        assertTrue(delta < 12L * 60 * 60 * 1000, "download ban must not fall back to 12h")
        assertTrue(s.isBlocked())
        val status = s.status()
        assertEquals("DOWN", status.state)
        assertEquals("Your IP address has been temporarily banned", status.lastReason)
        assertEquals(s.bannedUntilMs(), status.bannedUntil)
    }

    @Test
    fun `onDownloadBan prefers parsed eight hour forty one minute ttl over the short fallback`() {
        val s = service()
        val before = System.currentTimeMillis()
        assertTrue(s.onDownloadBan(banText))
        val expected = before + (8L * 60 + 41) * 60_000
        val actual = s.bannedUntilMs()
        assertTrue(
            kotlin.math.abs(actual - expected) < 5_000,
            "bannedUntil $actual vs $expected"
        )
        assertTrue(actual > System.currentTimeMillis() + EhAvailabilityService.DOWNLOAD_BAN_FALLBACK_MS)
        assertTrue(s.isBlocked())
        assertEquals("DOWN", s.status().state)
    }

    @Test
    fun `onDownloadBan short fallback never shortens an existing longer ban`() {
        val s = service()
        s.recordBan(banText) // 8h41m ban already recorded
        val longUntil = s.bannedUntilMs()
        assertTrue(s.onDownloadBan("Your IP address has been temporarily banned"))
        assertEquals(longUntil, s.bannedUntilMs())
        assertTrue(s.isBlocked())
        assertEquals(longUntil, s.status().bannedUntil)
    }

    // ── ban marker parity with SiteEngine.throwIfBanned ───────────────

    @Test
    fun `isBanMessage covers every SiteEngine ban marker`() {
        listOf(
            "Your IP address has been temporarily banned",
            "Blocked for excessive pageloads",
            "Blocked due to excessive request rate",
            "The ban expires in 1 day",
        ).forEach { text ->
            assertTrue(EhAvailabilityService.isBanMessage(text), "expected ban marker: $text")
        }
        assertFalse(EhAvailabilityService.isBanMessage("Read timed out"))
        assertFalse(EhAvailabilityService.isBanMessage("   "))
        assertFalse(EhAvailabilityService.isBanMessage(null))
    }

    @Test
    fun `onDownloadBan recognizes excessive request rate and uses the short fallback`() {
        val s = service()
        val before = System.currentTimeMillis()
        assertTrue(s.onDownloadBan("Blocked due to excessive request rate"))
        val delta = s.bannedUntilMs() - before
        assertTrue(
            delta in EhAvailabilityService.DOWNLOAD_BAN_FALLBACK_MS..(EhAvailabilityService.DOWNLOAD_BAN_FALLBACK_MS + 5_000),
            "expected ~10min fallback, got delta=$delta"
        )
        assertTrue(s.isBlocked())
        assertEquals("DOWN", s.status().state)
        assertEquals("Blocked due to excessive request rate", s.status().lastReason)
    }

    // ── TTL fragment parsing (SiteEngine "ban expires in ..." snippet) ──

    @Test
    fun `parseBanRemainingMs parses days hours minutes and seconds`() {
        val text = "Your IP address has been temporarily banned. " +
            "The ban expires in 2 days 3 hours 4 minutes 5 seconds"
        val expected = 2 * 86_400_000L + 3 * 3_600_000L + 4 * 60_000L + 5_000L
        assertEquals(expected, EhAvailabilityService.parseBanRemainingMs(text))
    }

    @Test
    fun `parseBanRemainingMs handles mixed case and SiteEngine snippet punctuation`() {
        val text = "Your IP address has been temporarily banned for excessive request rate. " +
            "The BAN EXPIRES IN 8 hours and 41 minutes."
        assertEquals((8L * 60 + 41) * 60_000, EhAvailabilityService.parseBanRemainingMs(text))
    }

    @Test
    fun `parseBanRemainingMs returns the caller fallback when nothing parses`() {
        assertEquals(1234L, EhAvailabilityService.parseBanRemainingMs(null, 1234L))
        assertEquals(1234L, EhAvailabilityService.parseBanRemainingMs("   ", 1234L))
        assertEquals(1234L, EhAvailabilityService.parseBanRemainingMs("Read timed out", 1234L))
        assertEquals(1234L, EhAvailabilityService.parseBanRemainingMs("ban expires in soon", 1234L))
        assertEquals(1234L, EhAvailabilityService.parseBanRemainingMs("ban expires in 0 seconds", 1234L))
    }

    @Test
    fun `parseBanRemainingMs locates the phrase in lowercase text even after casing expansion`() {
        // "İ" lowercase 成 2 个 code point：小写串与原文索引会错位，必须统一在小写串上截取。
        val text = "İnternet: temporarily banned. The ban expires in 5 minutes and 12 seconds."
        assertEquals((5L * 60 + 12) * 1_000L, EhAvailabilityService.parseBanRemainingMs(text))
    }

    @Test
    fun `parseBanRemainingMs ignores duration tokens far beyond the snippet window`() {
        val text = "temporarily banned. ban expires in 8 hours" + " ".repeat(150) + "5 minutes"
        assertEquals(8L * 60 * 60 * 1_000L, EhAvailabilityService.parseBanRemainingMs(text))
    }

    @Test
    fun `parseBanRemainingMs ignores overflowing duration tokens`() {
        val text = "ban expires in 1 hour and 999999999999999999999999 days"
        assertEquals(3_600_000L, EhAvailabilityService.parseBanRemainingMs(text, 12 * 3_600_000L))
    }

    // ── concurrency ────────────────────────────────────────────────────

    @Test
    fun `concurrent recordBan calls keep the longest ban`() {
        val s = service()
        val threads = (1..4).map { worker ->
            Thread {
                repeat(10) { i ->
                    val fallback = if ((worker + i) % 2 == 0) 60L * 60 * 1000 else 2L * 60 * 60 * 1000
                    s.recordBan(null, fallback)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }

        // 若较短（1h）的并发写入覆盖较长（2h）的封禁，剩余封禁会缩到 ~1h；
        // 锁内取 max 保证最终剩余仍接近 2h（用剩余时长断言，避免墙钟跳变干扰）。
        val remaining = s.bannedUntilMs() - System.currentTimeMillis()
        assertTrue(
            remaining > 90L * 60 * 1000,
            "longest ban was lost: remaining=${remaining}ms",
        )
        assertTrue(s.isBlocked())
        assertTrue(s.status().state == "DOWN")
    }
}
