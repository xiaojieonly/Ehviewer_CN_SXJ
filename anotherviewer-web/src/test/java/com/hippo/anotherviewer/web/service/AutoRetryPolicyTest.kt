package com.hippo.anotherviewer.web.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * 自动重试策略：第几次等多久、什么时候放弃。
 *
 * 这条规则决定几百页的大画廊会不会无限重试，所以单独锁住。
 */
class AutoRetryPolicyTest {

    @Test
    fun `first retry waits one base delay`() {
        assertEquals(AutoRetryPolicy.BASE_DELAY_MS, AutoRetryPolicy.delayFor(1))
    }

    @Test
    fun `delay grows linearly with the attempt number`() {
        assertEquals(AutoRetryPolicy.BASE_DELAY_MS * 2, AutoRetryPolicy.delayFor(2))
        assertEquals(AutoRetryPolicy.BASE_DELAY_MS * 3, AutoRetryPolicy.delayFor(3))
    }

    @Test
    fun `gives up after the configured maximum`() {
        assertNull(AutoRetryPolicy.delayFor(AutoRetryPolicy.MAX_RETRIES + 1))
        assertNull(AutoRetryPolicy.delayFor(99))
    }

    @Test
    fun `rejects non-positive attempts`() {
        assertNull(AutoRetryPolicy.delayFor(0))
        assertNull(AutoRetryPolicy.delayFor(-1))
    }

    @Test
    fun `the cap is small enough not to clog the queue forever`() {
        // 3 次 × 1/2/3 分钟 = 最多 6 分钟的总退避，对后台任务合理。
        assertEquals(3, AutoRetryPolicy.MAX_RETRIES)
    }
}
