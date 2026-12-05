package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.eq
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import java.util.concurrent.ConcurrentHashMap

/**
 * 订阅三道硬预算（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3 / §7.1）。
 *
 * [ServerConfigService] 用 map 背书的 mock：只桩 getLong（读 map，缺省回落
 * default）与 set（写 map）。生产代码经 [SubscriptionBudgetService.KEYS] 的字面量
 * 常量读写，本测试**另以字面量字符串断言**，把 KV 键形态钉住（键是跨版本
 * 持久化契约，改键等于丢计数器/冷却）。
 *
 * 时间只有墙钟一个来源，跨窗用例靠把窗口起点改成「过去」（而不是睡眠）。
 */
class SubscriptionBudgetServiceTest {

    // 生产 KEYS 的字面量镜像——键一旦漂移这里必须失败。
    private val hourWindowStart = "subscription.budget.hour_window_start"
    private val hourRequests = "subscription.budget.hour_requests"
    private val dayWindowStart = "subscription.budget.day_window_start"
    private val dayAutoDownloads = "subscription.budget.day_auto_downloads"
    private val rateLimitUntil = "subscription.budget.rate_limit_until"
    private val rateLimitCooldownMinutes = "subscription.budget.rate_limit_cooldown_minutes"

    private val store = ConcurrentHashMap<String, String>()
    private lateinit var serverConfig: ServerConfigService
    private lateinit var service: SubscriptionBudgetService

    @BeforeEach
    fun setUp() {
        store.clear()
        serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getLong(anyString(), anyLong())).thenAnswer { inv ->
            val key = inv.getArgument<String>(0)
            store[key]?.toLongOrNull() ?: inv.getArgument<Long>(1)
        }
        `when`(serverConfig.set(anyString(), anyString())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<String>(1)
            Unit
        }
        service = SubscriptionBudgetService(serverConfig)
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    // ── 每小时上游请求上限 ──────────────────────────────────────────

    @Test
    fun `canFetch is false once the hourly fetch cap is reached in the current window`() {
        store[hourWindowStart] = nowMs().toString()
        store[hourRequests] = SubscriptionBudgetService.MAX_REQUESTS_PER_HOUR.toString()

        assertFalse(service.canFetch())
        assertEquals(SubscriptionBudgetService.MAX_REQUESTS_PER_HOUR, service.hourRequestsUsed())
    }

    @Test
    fun `canFetch is true one request below the hourly cap`() {
        store[hourWindowStart] = nowMs().toString()
        store[hourRequests] = (SubscriptionBudgetService.MAX_REQUESTS_PER_HOUR - 1).toString()

        assertTrue(service.canFetch())
    }

    @Test
    fun `recordFetch increments the counter and the next canFetch sees the cap`() {
        repeat(SubscriptionBudgetService.MAX_REQUESTS_PER_HOUR.toInt()) {
            assertTrue(service.canFetch(), "第 ${it + 1} 次请求仍应在预算内")
            service.recordFetch()
        }

        assertFalse(service.canFetch(), "打满 $hourRequests 后 mustFetch=false")
        assertEquals(
            SubscriptionBudgetService.MAX_REQUESTS_PER_HOUR.toString(),
            store[hourRequests],
        )
    }

    @Test
    fun `an elapsed hour window resets the fetch counter`() {
        // 窗口起点在一小时零一秒前：即使计数已打满，新窗口也允许请求。
        store[hourWindowStart] = (nowMs() - 3_600_000L - 1_000L).toString()
        store[hourRequests] = "99"

        assertTrue(service.canFetch())
        assertEquals(0L, service.hourRequestsUsed())

        service.recordFetch()
        assertEquals("1", store[hourRequests], "跨窗后的首次计数从 1 起")
        assertTrue((nowMs() - (store[hourWindowStart]?.toLong() ?: 0L)) < 5_000L, "窗口起点被重写为 now")
    }

    // ── 每日自动下载上限 ────────────────────────────────────────────

    @Test
    fun `canAutoDownload is false once the daily cap is reached in the current day window`() {
        store[dayWindowStart] = nowMs().toString()
        store[dayAutoDownloads] = SubscriptionBudgetService.MAX_AUTO_DOWNLOADS_PER_DAY.toString()

        assertFalse(service.canAutoDownload())
        assertEquals(SubscriptionBudgetService.MAX_AUTO_DOWNLOADS_PER_DAY, service.dayAutoDownloadsUsed())
    }

    @Test
    fun `recordAutoDownload increments and caps out`() {
        repeat(SubscriptionBudgetService.MAX_AUTO_DOWNLOADS_PER_DAY.toInt()) {
            assertTrue(service.canAutoDownload())
            service.recordAutoDownload()
        }

        assertFalse(service.canAutoDownload())
        assertEquals(
            SubscriptionBudgetService.MAX_AUTO_DOWNLOADS_PER_DAY.toString(),
            store[dayAutoDownloads],
        )
    }

    @Test
    fun `an elapsed day window resets the auto-download counter`() {
        store[dayWindowStart] = (nowMs() - 86_400_000L - 1_000L).toString()
        store[dayAutoDownloads] = "99"

        assertTrue(service.canAutoDownload())
        assertEquals(0L, service.dayAutoDownloadsUsed())

        service.recordAutoDownload()
        assertEquals("1", store[dayAutoDownloads])
    }

    // ── 限流冷却 ────────────────────────────────────────────────────

    @Test
    fun `noteRateLimited opens a cooldown that blocks canFetch`() {
        val before = nowMs()
        service.noteRateLimited()
        val after = nowMs()

        assertTrue(service.isRateLimited(), "冷却期内 isRateLimited()=true")
        assertFalse(service.canFetch(), "冷却期内 canFetch()=false")

        val until = store[rateLimitUntil]?.toLong() ?: error("未写 $rateLimitUntil")
        val expected = SubscriptionBudgetService.DEFAULT_RATE_LIMIT_COOLDOWN_MINUTES * 60_000L
        assertTrue(until >= before + expected, "冷却截止时刻至少为 now+默认冷却窗")
        assertTrue(until <= after + expected + 1_000L, "冷却截止时刻不得远超前 now+默认冷却窗")
    }

    @Test
    fun `noteRateLimited pushes the scheduler watermark so the next sweep skips`() {
        service.noteRateLimited()

        // 复用调度水位键推后下一轮扫描（SubscriptionScheduler 到期判断读它）。
        verify(serverConfig).set(eq(ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN), any<String>())
        val stamp = store[ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN]?.toLongOrNull()
            ?: error("未写 ${ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN}")
        assertTrue((nowMs() - stamp) < 5_000L, "水位推到当前时刻")
    }

    @Test
    fun `canFetch recovers once the cooldown deadline has passed`() {
        service.noteRateLimited()
        assertFalse(service.canFetch())

        // 时钟越过冷却截止：手动把截止时刻挪到过去（不睡眠）。
        store[rateLimitUntil] = (nowMs() - 1_000L).toString()

        assertFalse(service.isRateLimited())
        assertTrue(service.canFetch())
    }

    @Test
    fun `cooldown length is read from the KV key`() {
        store[rateLimitCooldownMinutes] = "45"
        val before = nowMs()
        service.noteRateLimited()
        val until = store[rateLimitUntil]?.toLong() ?: error("未写 $rateLimitUntil")

        assertTrue(until >= before + 45 * 60_000L)
        assertEquals("45", store[rateLimitCooldownMinutes], "读到的冷却窗不回写")
    }

    @Test
    fun `cooldown length is coerced to at least five minutes`() {
        store[rateLimitCooldownMinutes] = "1"
        val before = nowMs()
        service.noteRateLimited()
        val until = store[rateLimitUntil]?.toLong() ?: error("未写 $rateLimitUntil")

        assertTrue(until >= before + 5 * 60_000L, "低于 5 分钟的配置被抬到 5 分钟")
    }

    // ── 键字面量与缺省值 ────────────────────────────────────────────

    @Test
    fun `fresh store allows fetching and downloading with zero observed usage`() {
        assertTrue(service.canFetch())
        assertTrue(service.canAutoDownload())
        assertFalse(service.isRateLimited())
        assertEquals(0L, service.hourRequestsUsed())
        assertEquals(0L, service.dayAutoDownloadsUsed())
    }

    @Test
    fun `all persisted keys use the documented literal names`() {
        service.recordFetch()
        service.recordAutoDownload()
        service.noteRateLimited()

        assertTrue(store.containsKey(hourWindowStart), "缺 $hourWindowStart")
        assertTrue(store.containsKey(hourRequests), "缺 $hourRequests")
        assertTrue(store.containsKey(dayWindowStart), "缺 $dayWindowStart")
        assertTrue(store.containsKey(dayAutoDownloads), "缺 $dayAutoDownloads")
        assertTrue(store.containsKey(rateLimitUntil), "缺 $rateLimitUntil")
        assertEquals(setOf(hourWindowStart, hourRequests, dayWindowStart, dayAutoDownloads, rateLimitUntil,
            ServerConfigService.KEY_SUBSCRIPTION_LAST_SCAN), store.keys.toSet())
    }

    @Test
    fun `unparsable counter falls back to the default zero`() {
        store[hourWindowStart] = nowMs().toString()
        store[hourRequests] = "not-a-number"

        // getLong(..., 0L) 的默认值生效：按 0 已用处理，仍可请求。
        assertTrue(service.canFetch())
    }
}
