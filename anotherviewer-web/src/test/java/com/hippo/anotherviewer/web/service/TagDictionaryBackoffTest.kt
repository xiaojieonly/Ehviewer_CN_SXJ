package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.repository.TagDictionaryRepository
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.JdbcTemplate
import java.net.InetSocketAddress

/**
 * [TagDictionaryService] 失败退避的行为测试：正常 24h 大周期、失败后 1 小时
 * 独立重试、首轮必拉。
 *
 * 背景（生产 2026-12-26 三连败 00:36/00:47/00:53）：旧实现 `fixedDelay=24h`
 * 直挂大周期，全部源失败后没有任何 sooner 重试，词库 stale 到明天同一时刻。
 */
class TagDictionaryBackoffTest {

    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    private fun newService(): TagDictionaryService {
        // shouldRefreshNow / 时间戳记录都不碰依赖，全 mock 即可。
        return TagDictionaryService(
            mock(TagDictionaryRepository::class.java),
            mock(JdbcTemplate::class.java),
            mock(TagDictionaryService::class.java),
            mock(WebProxyManager::class.java),
        )
    }

    @Test
    fun `never succeeded means refresh now`() {
        val service = newService()
        assertTrue(service.shouldRefreshNow(System.currentTimeMillis()), "启动后首轮必须拉")
    }

    @Test
    fun `normal 24h cycle measured from last success`() {
        val service = newService()
        val now = System.currentTimeMillis()
        service.lastSuccessAt.set(now - day + 1000)
        assertFalse(service.shouldRefreshNow(now), "距上次成功不足 24h 不应再拉")
        service.lastSuccessAt.set(now - day - 1000)
        assertTrue(service.shouldRefreshNow(now), "超过 24h 应正常刷新")
    }

    @Test
    fun `failure after success retries after one hour`() {
        val service = newService()
        val now = System.currentTimeMillis()
        // 2 小时前成功过，之后 1 小时前失败了一次：大周期未到，但失败退避已到点。
        service.lastSuccessAt.set(now - 2 * hour)
        service.lastFailureAt.set(now - hour)
        assertTrue(service.shouldRefreshNow(now), "失败满 1 小时应重试，而不是等 24h 大周期")
        // 失败才 59 分钟：退避未到点。
        service.lastFailureAt.set(now - 59 * 60 * 1000L)
        assertFalse(service.shouldRefreshNow(now), "失败不足 1 小时不应重试")
    }

    @Test
    fun `stale failure before last success does not trigger retry`() {
        val service = newService()
        val now = System.currentTimeMillis()
        // 失败早于成功（失败之后又成功过）：只按 24h 大周期，不做 1h 重试。
        service.lastSuccessAt.set(now - hour)
        service.lastFailureAt.set(now - 2 * hour)
        assertFalse(service.shouldRefreshNow(now))
    }

    @Test
    fun `never succeeded but recently failed also waits out the backoff`() {
        val service = newService()
        val now = System.currentTimeMillis()
        // 首轮 30 分钟前就失败过（词库从未拉到）：退避未到点，不能每个心跳都重试。
        service.lastFailureAt.set(now - 30 * 60 * 1000L)
        assertFalse(service.shouldRefreshNow(now))
        // 失败满 1 小时：重试。
        service.lastFailureAt.set(now - hour - 1000)
        assertTrue(service.shouldRefreshNow(now))
    }

    @Test
    fun `download failure records the failure timestamp`() {
        val service = newService()
        // 指向一个已关闭的回环端口：直连腿立即被拒 → 全部源失败。
        val dead = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val deadPort = dead.address.port
        dead.stop(0)
        service.mirrors = emptyList()
        service.sourceUrl = "http://127.0.0.1:$deadPort/db.text.json"

        assertEquals(0, service.refresh(), "下载失败应返回 0 并保留旧库")
        assertTrue(service.lastFailureAt.get() > 0, "失败应记时，供 1h 退避使用")
        assertEquals(0, service.lastSuccessAt.get(), "失败不算成功")
    }
}
