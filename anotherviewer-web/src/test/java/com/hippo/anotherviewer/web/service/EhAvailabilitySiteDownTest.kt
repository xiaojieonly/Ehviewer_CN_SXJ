package com.hippo.anotherviewer.web.service

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * P0-1 站点熔断（EhAvailabilityService.reportSiteRequestFailure/Success + 惰性半开探测）
 * 行为测试：全部用注入 probe lambda 确定性驱动，绝不触网；阈值/冷却用注入值缩小。
 */
class EhAvailabilitySiteDownTest {

    private fun newService(
        threshold: Int = 3,
        cooldownMs: Long = 60_000L,
        probeResult: Boolean = true,
    ) = EhAvailabilityService(
        mock(WebProxyManager::class.java), "https://e-hentai.org", 5000,
        probe = { probeResult },
        siteFailureThreshold = threshold,
        siteDownCooldownMs = cooldownMs,
    )

    /**
     * 仿 EhAvailabilityServiceTest.noProxyManager()：探针必须打到本地 HttpServer，
     * 而 probeClient() 用 webProxyManager.selector()/authenticator() 构建 OkHttp——
     * 裸 mock 二者返回 null，客户端会落到不可控的默认代理选择；此处显式钉直连。
     */
    private fun directProxyManager(): WebProxyManager {
        val m = mock(WebProxyManager::class.java)
        `when`(m.selector()).thenReturn(object : ProxySelector() {
            override fun select(uri: java.net.URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, ioe: IOException) {}
        })
        `when`(m.authenticator()).thenReturn(okhttp3.Authenticator { _, _ -> null })
        return m
    }

    @Test
    fun `trips circuit at threshold and blocks`() {
        val a = newService(threshold = 3)
        a.reportSiteRequestFailure("emptyBody2xx")
        a.reportSiteRequestFailure("emptyBody2xx")
        assertFalse(a.isBlocked(), "未达阈值不应阻断")
        a.reportSiteRequestFailure("emptyBody2xx")
        assertTrue(a.isBlocked(), "达阈值应阻断")
        assertEquals(0L, a.bannedUntilMs(), "站点熔断不得触碰 ban 字段")
    }

    @Test
    fun `success resets consecutive counter`() {
        val a = newService(threshold = 3)
        a.reportSiteRequestFailure("emptyBody2xx")
        a.reportSiteRequestFailure("emptyBody2xx")
        a.reportSiteRequestSuccess()
        a.reportSiteRequestFailure("emptyBody2xx")
        a.reportSiteRequestFailure("emptyBody2xx")
        assertFalse(a.isBlocked(), "中间有成功投递应清零计数")
    }

    @Test
    fun `success does not clear an active cooldown`() {
        val a = newService(threshold = 1)
        a.reportSiteRequestFailure("emptyBody2xx")
        assertTrue(a.isBlocked())
        a.reportSiteRequestSuccess()
        assertTrue(a.isBlocked(), "成功只清零计数；活跃熔断仍需半开探测解除")
    }

    @Test
    fun `failures during cooldown do not re-trip or throw`() {
        val a = newService(threshold = 2, cooldownMs = 60_000)
        a.reportSiteRequestFailure("emptyBody2xx")
        a.reportSiteRequestFailure("emptyBody2xx")
        repeat(5) { a.reportSiteRequestFailure("http503") }
        assertTrue(a.isBlocked())
    }

    @Test
    fun `half-open probe success unblocks after cooldown`() {
        // P2-1：冷却 ≥50ms，保证首个 isBlocked 断言确定性落在冷却内（cooldownMs=1 时
        // 断言前冷却可能已过期，该调用自身会 spawn 异步探测，CI 高负载下抖动）。
        val a = newService(threshold = 1, cooldownMs = 50, probeResult = true)
        a.reportSiteRequestFailure("emptyBody2xx")
        assertTrue(a.isBlocked())
        Thread.sleep(10)
        assertTrue(awaitUnblocked(a), "冷却到期后半开探测成功应恢复流量")
    }

    @Test
    fun `half-open probe failure recools and stays blocked`() {
        val a = newService(threshold = 1, cooldownMs = 150, probeResult = false)
        a.reportSiteRequestFailure("emptyBody2xx")
        Thread.sleep(200)
        assertTrue(a.isBlocked(), "冷却到期后探测完成前仍阻塞")
        Thread.sleep(300)
        assertTrue(a.isBlocked(), "半开探测失败应再冷却一个周期")
    }

    @Test
    fun `ban fields survive half-open failure cycle`() {
        val a = newService(threshold = 1, cooldownMs = 100, probeResult = false)
        a.reportSiteRequestFailure("emptyBody2xx")
        a.recordBan("EH temporarily banned; ban expires in 10 minutes")
        assertTrue(a.isBlocked())
        Thread.sleep(150) // 冷却到期
        assertTrue(a.isBlocked(), "冷却到期但探测未完成仍阻塞") // 触发半开探测（lambda false → 再冷却）
        Thread.sleep(300) // 等探测守护线程收尾
        assertTrue(a.bannedUntilMs() > System.currentTimeMillis(), "半开探测不得解除 ban")
        assertTrue(
            a.status().lastReason?.contains("banned") == true,
            "探测失败不得覆盖 ban lastReason（expireBanIfDue 判据）",
        )
    }

    @Test
    fun `half-open probe hitting a real ban page preserves the ban reason (P1-1 regression)`() {
        // 注入 lambda 的测试盖不到 P1-1（lambda 永不写 lastReason，恢复分支平凡通过）。
        // 用真实 probeUrl 打本地 echo server（200+封禁页文本）驱动 probeHttp 的封禁分支：
        // recordBan 写入的真实封禁原因不得被「探测形态恢复」覆盖。
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = "EH temporarily banned: your IP is banned for 12 hours.".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val a = EhAvailabilityService(
                directProxyManager(),
                "http://127.0.0.1:${server.address.port}/",
                5000,
                siteFailureThreshold = 1,
                siteDownCooldownMs = 100,
                // probe=null：半开探测走真实 probeHttp。
            )
            a.reportSiteRequestFailure("emptyBody2xx")
            assertTrue(a.isBlocked())
            Thread.sleep(150) // 冷却到期
            assertTrue(a.isBlocked(), "冷却到期但探测未完成仍阻塞") // 触发半开探测
            Thread.sleep(400) // 等探测守护线程收尾（本地 HTTP，毫秒级）
            assertTrue(a.bannedUntilMs() > System.currentTimeMillis(), "probeHttp 封禁分支应已 recordBan")
            assertTrue(
                a.status().lastReason?.contains("banned") == true,
                "真实封禁原因不得被探测恢复覆盖（isBanMessage 守卫，expireBanIfDue 判据）",
            )
            assertTrue(a.isBlocked(), "封禁未到期仍阻塞")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `isSoftDownBody rule`() {
        assertTrue(EhAvailabilityService.isSoftDownBody(200, ""))
        assertTrue(EhAvailabilityService.isSoftDownBody(200, "   \n\t "))
        assertFalse(EhAvailabilityService.isSoftDownBody(200, "<html>ok</html>"))
        assertFalse(EhAvailabilityService.isSoftDownBody(302, ""), "3xx 空 body 属合法重定向")
        assertFalse(EhAvailabilityService.isSoftDownBody(404, ""))
    }

    private fun awaitUnblocked(a: EhAvailabilityService, timeoutMs: Long = 2000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!a.isBlocked()) return true
            Thread.sleep(10)
        }
        return !a.isBlocked()
    }
}
