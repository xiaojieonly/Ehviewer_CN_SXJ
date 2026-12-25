package com.hippo.anotherviewer.web.service

import okhttp3.CookieJar
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * P4: per-request curl `--max-time` —— 请求方可通过 OkHttp request tag
 * （Int 类型，秒）覆盖默认 60s，钳 1..maxTimeoutSec；无 tag 的调用
 * （如阅读器页图）维持默认值。tag 只是 OkHttp 元数据，不进线路。
 */
class CurlSiteExecutorTest {

    private val executor = CurlSiteExecutor(CookieJar.NO_COOKIES, proxy = { null })

    private fun request(tagSec: Int? = null): Request {
        val builder = Request.Builder().url("https://e-hentai.org/g/1/t1/")
        if (tagSec != null) {
            builder.tag(Int::class.javaObjectType, tagSec)
        }
        return builder.build()
    }

    // ── resolveMaxTimeSec ───────────────────────────────────────

    @Test
    fun `request without tag keeps the default 60s`() {
        assertEquals(60L, executor.resolveMaxTimeSec(request()))
    }

    @Test
    fun `request tag overrides the max time`() {
        assertEquals(10L, executor.resolveMaxTimeSec(request(tagSec = 10)))
    }

    @Test
    fun `request tag above the ceiling is clamped to maxTimeoutSec`() {
        assertEquals(60L, executor.resolveMaxTimeSec(request(tagSec = 500)))
    }

    @Test
    fun `request tag below one second is clamped up to 1`() {
        assertEquals(1L, executor.resolveMaxTimeSec(request(tagSec = 0)))
    }

    // ── buildCommand 落到 curl --max-time 参数 ───────────────────

    @Test
    fun `curl command carries the tagged max time`(@TempDir tmp: File) {
        val outFile = File(tmp, "out.bin")
        val headerFile = File(tmp, "hdr.txt")
        val request = request(tagSec = 10)

        val cmd = executor.buildCommand(request, outFile, headerFile, null)

        val maxTimeIdx = cmd.indexOf("--max-time")
        assertEquals("--max-time", cmd[maxTimeIdx])
        assertEquals("10", cmd[maxTimeIdx + 1])
    }

    @Test
    fun `curl command falls back to the default max time without a tag`(@TempDir tmp: File) {
        val outFile = File(tmp, "out.bin")
        val headerFile = File(tmp, "hdr.txt")
        val request = request()

        val cmd = executor.buildCommand(request, outFile, headerFile, null)

        val maxTimeIdx = cmd.indexOf("--max-time")
        assertEquals("60", cmd[maxTimeIdx + 1])
    }

    // ── 重定向跟随（-L --max-redirs）────────────────────────────

    @Test
    fun `curl command follows redirects with a bounded hop count`(@TempDir tmp: File) {
        val outFile = File(tmp, "out.bin")
        val headerFile = File(tmp, "hdr.txt")

        val cmd = executor.buildCommand(request(), outFile, headerFile, null)

        assertTrue("-L" in cmd)
        val maxRedirsIdx = cmd.indexOf("--max-redirs")
        assertTrue(maxRedirsIdx >= 0)
        assertEquals("5", cmd[maxRedirsIdx + 1])
    }

    // ── remoteapi.php 会话挑战检测 ──────────────────────────────

    @Test
    fun `write-out template carries the effective url for challenge detection`() {
        // %{url_effective} 是跟随重定向后判定 remoteapi.php 落点的依据。
        assertTrue(CurlSiteExecutor.RESPONSE_TEMPLATE_FOR_TEST.contains("%{url_effective}"))
    }

    @Test
    fun `challenge detection flags remoteapi effective url and location header`() {
        // 最终 URL 落在 remoteapi.php：会话挑战。
        assertTrue(CurlSiteExecutor.isSessionChallengeForTest(
            effectiveUrl = "https://forums.e-hentai.org/remoteapi.php?ex=abc",
            headersRaw = "",
        ))
        // -L 跟完后头文件里仍暴露 remoteapi Location（如超限/中间跳）。
        assertTrue(CurlSiteExecutor.isSessionChallengeForTest(
            effectiveUrl = "https://e-hentai.org/g/1/t1/",
            headersRaw = "Location: https://forums.e-hentai.org/remoteapi.php?ex=abc\r\n",
        ))
        // 正常画廊页：不是挑战。
        assertFalse(CurlSiteExecutor.isSessionChallengeForTest(
            effectiveUrl = "https://e-hentai.org/g/1/t1/",
            headersRaw = "Location: https://e-hentai.org/g/2/t2/\r\n",
        ))
    }

    @Test
    fun `challenge callback constructor accepts the invalidation hook`() {
        // 回调注入路径（SiteSessionManager 接线用）：构造不炸、默认 no-op 不触发。
        var fired = false
        val executorWithCallback = CurlSiteExecutor(
            CookieJar.NO_COOKIES,
            proxy = { null },
            onSessionChallenge = { fired = true },
        )
        assertNotNull(executorWithCallback)
        assertFalse(fired)
    }
}
