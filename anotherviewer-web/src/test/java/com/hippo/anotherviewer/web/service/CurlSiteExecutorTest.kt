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

    // ── P0 修复：curl -w 输出清洗（content_type 尾随换行 → okhttp 头校验炸）──

    @Test
    fun `meta parsing tolerates trailing newlines in content type`() {
        // 生产 P0：无 Content-Type 响应头时 %{content_type} 带尾随换行，
        // metaFile 形如 "200\n\n\nhttps://...\n"，裸值 "\n" 会让
        // okhttp3.Headers.Builder().add() 抛 "Unexpected char 0x0a"。
        val parsed = CurlSiteExecutor.parseMeta(
            "200\n\n\nhttps://e-hentai.org/g/1/t1/\n",
            fallbackUrl = "https://fallback.example/",
        )

        // content-type 清洗为空 → 调用方回退 application/octet-stream，且不抛异常。
        assertEquals("", parsed.contentType)
        val headerValue = parsed.contentType.ifEmpty { "application/octet-stream" }
        assertEquals("application/octet-stream", headerValue)
        // 头值可安全交给 okhttp3.Headers.Builder（不抛）。
        val headers = okhttp3.Headers.Builder().add("Content-Type", headerValue).build()
        assertEquals("application/octet-stream", headers["Content-Type"])

        // 其余字段照常解析。
        assertEquals(200, parsed.code)
        assertEquals("https://e-hentai.org/g/1/t1/", parsed.effectiveUrl)
    }

    @Test
    fun `meta parsing strips embedded control characters from content type`() {
        // 内嵌控制字符（\n、\r、tab、NUL）一律剔除后 trim。
        val parsed = CurlSiteExecutor.parseMeta(
            "200\ntext/html; charset=UTF-8\r\n\u0000\nhttps://e-hentai.org/g/1/t1/\n",
            fallbackUrl = "https://fallback.example/",
        )
        assertEquals("text/html; charset=UTF-8", parsed.contentType)
        // okhttp 头校验不炸。
        val headers = okhttp3.Headers.Builder().add("Content-Type", parsed.contentType).build()
        assertEquals("text/html; charset=UTF-8", headers["Content-Type"])
    }

    @Test
    fun `meta parsing keeps normal content type untouched`() {
        val parsed = CurlSiteExecutor.parseMeta(
            "200\nimage/jpeg\nhttps://e-hentai.org/g/1/t1/\n",
            fallbackUrl = "https://fallback.example/",
        )
        assertEquals("image/jpeg", parsed.contentType)
        assertEquals(200, parsed.code)
        assertEquals("https://e-hentai.org/g/1/t1/", parsed.effectiveUrl)
    }

    @Test
    fun `meta parsing survives stderr interleaving for url and code`() {
        // stderr 合并进 -w 输出、且 http_code 行前有噪声时：code 取首个可解析
        // 行（噪声在前则回退 0），最终 URL 按 http(s):// 前缀定位。
        val parsed = CurlSiteExecutor.parseMeta(
            "Warning: noise\n200\nimage/png\nhttps://e-hentai.org/g/1/t1/\n",
            fallbackUrl = "https://fallback.example/",
        )
        assertEquals(0, parsed.code)
        assertEquals("200", parsed.contentType)
        assertEquals("https://e-hentai.org/g/1/t1/", parsed.effectiveUrl)
    }
}
