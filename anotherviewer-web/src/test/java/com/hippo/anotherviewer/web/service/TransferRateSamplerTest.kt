package com.hippo.anotherviewer.web.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `DownloadProgress.speed` 的单位由契约固定为 **bytes/second**
 * (contracts/websocket-protocol.md §3.1)。后端此前恒发 0，前端只能退回
 * 用「页/秒」估算——页大小在不同画廊间能差一个数量级，那不是速度。
 *
 * 采样器用注入时钟验证窗口语义：累计字节 → 窗口折算 → 空闲归零。
 *
 * 关键语义：进度帧**每完成一页**才发一次，因此慢页天然跨越多个窗口，
 * 不能因为「窗口跨度大」就判定为空闲——那样任何慢页都会把字节丢掉，
 * 速率永远为 0（线上表现为一直卡在 Fetching…）。
 */
class TransferRateSamplerTest {

    /** 可推进的假时钟（毫秒）。 */
    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    @Test
    fun `reports nothing before the first window elapses`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }
        sampler.record(100_000)

        assertEquals(0L, sampler.sample(), "窗口未满时不报速率")
    }

    @Test
    fun `converts accumulated bytes to bytes per second`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        // 1 秒内落盘 2 MiB → 2 MiB/s。
        sampler.record(2 * 1024 * 1024)
        clock.advance(1_000)

        assertEquals(2L * 1024 * 1024, sampler.sample())
    }

    @Test
    fun `reports a rate for a page slower than the idle threshold`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        // 单页耗时 30s（远超 5s 空闲阈值）才落盘 3 MiB。
        clock.advance(30_000)
        sampler.record(3 * 1024 * 1024)
        clock.advance(1_000)

        val rate = sampler.sample()
        assertTrue(rate > 0, "慢页必须给出速率，不能因为跨度大就当成空闲")
    }

    @Test
    fun `smooths subsequent windows instead of jumping`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        sampler.record(1_000_000)
        clock.advance(1_000)
        assertEquals(1_000_000L, sampler.sample(), "首个窗口即为实测值")

        // 下一窗口只有 500 KB/s → 与上一值取均值，避免数字跳变。
        sampler.record(500_000)
        clock.advance(1_000)
        assertEquals(750_000L, sampler.sample())
    }

    @Test
    fun `returns zero once the transfer stalls`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        sampler.record(1_000_000)
        clock.advance(1_000)
        assertEquals(1_000_000L, sampler.sample())

        // 超过 RESET_MS 没有任何新字节 → 不再声称有吞吐。
        clock.advance(6_000)
        assertEquals(0L, sampler.sample(), "停摆后必须归零，不能吃老本")
    }

    @Test
    fun `measures only bytes written after the stall, not during it`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        sampler.record(1_000_000)
        clock.advance(1_000)
        sampler.sample()

        // 停摆判定。
        clock.advance(6_000)
        assertEquals(0L, sampler.sample())

        // 恢复后 1 秒内落盘 1 MiB → 只按这 1 MiB 计算，不吃停摆前的老本。
        sampler.record(1_000_000)
        clock.advance(1_000)
        assertEquals(1_000_000L, sampler.sample())
    }

    @Test
    fun `ignores empty and negative page sizes`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }

        sampler.record(0)
        sampler.record(-5)
        clock.advance(1_000)

        assertEquals(0L, sampler.sample())
    }

    @Test
    fun `is safe under concurrent page writers`() {
        val clock = FakeClock()
        val sampler = DownloadService.TransferRateSampler { clock.read() }
        val threads = 8
        val perThread = 100
        val pageSize = 1_000

        val workers = (1..threads).map {
            Thread {
                repeat(perThread) { sampler.record(pageSize) }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join() }

        clock.advance(1_000)
        val rate = sampler.sample()
        // 全部字节都必须计入（原子累加不丢更新）。
        assertEquals((threads * perThread * pageSize).toLong(), rate)
        assertTrue(rate > 0)
    }
}
