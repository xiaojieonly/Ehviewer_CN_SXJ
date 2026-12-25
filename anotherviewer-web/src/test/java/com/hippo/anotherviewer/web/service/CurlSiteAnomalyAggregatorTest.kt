package com.hippo.anotherviewer.web.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** P2-1 CurlSiteExecutor 侧异常聚合器的窗口/首条完整/汇总刷新行为测试（注入时钟与汇总接收器）。 */
class CurlSiteAnomalyAggregatorTest {

    @Test
    fun `first logs full then suppresses, expired key emits one summary`() {
        var clock = 1_000L
        val summaries = mutableListOf<String>()
        val agg = CurlSiteAnomalyAggregator(windowMs = 1_000, emitSummary = { summaries += it }, now = { clock })

        assertEquals(CurlSiteAnomalyAggregator.Decision.LOG_FULL, agg.record("emptyBody2xx", "url=a"))
        assertEquals(CurlSiteAnomalyAggregator.Decision.SUPPRESS, agg.record("emptyBody2xx", "url=b"))
        assertEquals(CurlSiteAnomalyAggregator.Decision.SUPPRESS, agg.record("emptyBody2xx", "url=c"))
        assertTrue(summaries.isEmpty(), "窗口内不应刷汇总")

        clock = 2_500 // 窗口过期
        assertEquals(CurlSiteAnomalyAggregator.Decision.LOG_FULL, agg.record("other", "url=d"))
        assertEquals(1, summaries.size, "过期 key 应惰性刷出一条汇总")
        assertTrue(summaries[0].contains("key=emptyBody2xx"))
        assertTrue(summaries[0].contains("cumulative 3 times"))
        assertTrue(summaries[0].contains("suppressed 2"))
    }

    @Test
    fun `single-occurrence key expires silently without summary`() {
        var clock = 0L
        val summaries = mutableListOf<String>()
        val agg = CurlSiteAnomalyAggregator(windowMs = 500, emitSummary = { summaries += it }, now = { clock })

        assertEquals(CurlSiteAnomalyAggregator.Decision.LOG_FULL, agg.record("http403", "url=a"))
        clock = 600
        // suppressed==0 的 key 过期 → 静默移除，无汇总
        agg.record("http503", "url=b")
        assertTrue(summaries.isEmpty())
        assertEquals(CurlSiteAnomalyAggregator.Decision.LOG_FULL, agg.record("http403", "url=a2"))
        assertTrue(summaries.isEmpty(), "旧 http403 无抑制数，不应产生汇总")
    }

    @Test
    fun `each expiry emits summaries once, no duplicates`() {
        var clock = 0L
        val summaries = mutableListOf<String>()
        val agg = CurlSiteAnomalyAggregator(windowMs = 100, emitSummary = { summaries += it }, now = { clock })
        agg.record("k1", "s"); agg.record("k1", "s")
        agg.record("k2", "s"); agg.record("k2", "s"); agg.record("k2", "s")
        clock = 200
        agg.record("k3", "s") // 惰性刷新：k1(1 抑制)、k2(2 抑制) → 两条汇总
        assertEquals(2, summaries.size)
        clock = 400
        agg.record("k4", "s") // k3 suppressed==0 → 静默移除
        assertEquals(2, summaries.size)
    }
}
