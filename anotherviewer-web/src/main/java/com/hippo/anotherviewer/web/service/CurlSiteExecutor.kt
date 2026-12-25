package com.hippo.anotherviewer.web.service

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.slf4j.LoggerFactory
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Network-stack replacement for Gallery Site traffic that executes every
 * request through the system `curl` binary instead of OkHttp's TLS stack.
 *
 * Cloudflare fingerprints the TLS ClientHello (JA3) of Gallery Site requests
 * and rejects the vanilla Java handshake (both JSSE and the Java-assembled
 * Conscrypt ClientHello) on the strict exhentai paths — the system curl
 * (SecureTransport/LibreSSL) fingerprint is admitted. Rather than fighting
 * that in Java, this interceptor hands the raw request (headers, cookies,
 * proxy, URL) to curl and synthesises an OkHttp [Response] from its output,
 * so the rest of the pipeline (SiteEngine parsing, cookie jar, proxy
 * selector) keeps working unchanged.
 *
 * Registered as an application interceptor on the shared Gallery Site
 * client: at that point cookies are not yet attached (that happens in
 * OkHttp's BridgeInterceptor), so this interceptor reads them from the
 * [CookieJar] itself and replays Set-Cookie headers back into it.
 *
 * Two behaviours matter for the remote-API (invalid session) path:
 *  - redirects are followed in curl (`-L --max-redirs 5`): the synthesised
 *    response used to surface the raw 3xx with an empty body, which broke
 *    parsers and turned into endless retry storms;
 *  - when the followed redirect chain ends on the EH remote-API challenge
 *    (`.../remoteapi.php?ex=...` — the stored session cookie is rejected),
 *    an optional invalidation callback (wired to site session sign-out by
 *    the registering client) fires so the re-login machinery can pick up,
 *    and the outcome is visible via a response header marker plus a WARN.
 */
class CurlSiteExecutor(
    private val cookieJar: CookieJar,
    private val proxy: () -> Proxy?,
    private val maxTimeoutSec: Long = 60,
    /**
     * Called when a request ends on the remote-API session challenge: the
     * registered client wires this to its site-session invalidation
     * (cookie store clear / sign-out) so the re-login machinery can kick in.
     * Default no-op: without wiring the challenge is only logged and marked
     * on the response.
     */
    private val onSessionChallenge: () -> Unit = {},
) : Interceptor {

    companion object {
        // 末尾 %{url_effective}：跟随重定向后的最终 URL（remoteapi.php 判定用）。
        private const val RESPONSE_TEMPLATE = "%{http_code}\n%{content_type}\n%{url_effective}"

        /** EH remote-API 挑战页（会话 cookie 被拒时 302 的落点）。 */
        private const val REMOTE_API_MARKER = "remoteapi.php"

        /** 合成响应上的挑战标记头（调用方据此区分会话挑战与正常页面）。 */
        internal const val SESSION_CHALLENGE_HEADER = "X-AnotherViewer-Session-Challenge"

        /** 测试钩子：暴露 -w 模板，验证 %{url_effective} 在位。 */
        internal const val RESPONSE_TEMPLATE_FOR_TEST: String = RESPONSE_TEMPLATE

        /**
         * 测试钩子：挑战判定纯函数（与 [intercept] 内使用同一口径）——
         * 最终 URL 含 remoteapi.php，或响应头（含 Location）暴露 remoteapi.php。
         */
        internal fun isSessionChallengeForTest(effectiveUrl: String, headersRaw: String): Boolean =
            effectiveUrl.contains(REMOTE_API_MARKER) || headersRaw.contains(REMOTE_API_MARKER, ignoreCase = true)

        /** curl -w 输出解析结果（见 [parseMeta]）。 */
        internal data class ParsedMeta(
            val code: Int,
            /** 已清洗：去控制字符、trim，可能为空串（调用方回退 application/octet-stream）。 */
            val contentType: String,
            /** 已回退到 fallbackUrl，永不为 null。 */
            val effectiveUrl: String,
        )

        /**
         * 解析 curl `-w` 输出（[RESPONSE_TEMPLATE] 的三行 + 可能合并进来的 stderr）。
         *
         * - 第 1 行 http_code：取首个可解析行（trim 后）；缺失/不可解析回退 0。
         * - 第 2 行 content_type：无 Content-Type 响应头时，部分 curl 版本的
         *   `%{content_type}` 输出带尾随换行，该行会变成 "" 或 "\n"——直接传给
         *   okhttp3.Headers.Builder() 会抛 IllegalArgumentException
         *   （"Unexpected char 0x0a"，生产 P0）。清洗掉所有控制字符并 trim 后使用；
         *   清洗后为空则保留空串，调用方回退 application/octet-stream。
         * - 最终 URL 行按 http(s):// 前缀定位，不依赖固定行号（stderr 交错时稳健）。
         */
        internal fun parseMeta(raw: String, fallbackUrl: String): ParsedMeta {
            val lines = raw.split('\n')
            val code = lines.firstOrNull { it.isNotBlank() }?.trim()?.toIntOrNull() ?: 0
            val contentType = sanitizeHeaderValue(lines.getOrElse(1) { "" })
            val effectiveUrl = lines.firstOrNull { it.startsWith("http", ignoreCase = true) && it.contains("://") }
                ?: fallbackUrl
            return ParsedMeta(code = code, contentType = contentType, effectiveUrl = effectiveUrl)
        }

        /**
         * HTTP 头值清洗：去掉所有控制字符（含 \n、\r、tab、NUL 等 <0x20 与 0x7F），
         * 再 trim 首尾空白。okhttp3.Headers.Builder().add() 会拒绝含控制字符的值。
         */
        internal fun sanitizeHeaderValue(value: String): String =
            value.filter { it.code >= 0x20 && it.code != 0x7F }.trim()
    }

    private val logger = LoggerFactory.getLogger(CurlSiteExecutor::class.java)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isGallerySiteHost(request.url.host)) {
            // Non-site traffic (never expected on this client) falls back to
            // the normal stack.
            return chain.proceed(request)
        }

        val maxTimeSec = resolveMaxTimeSec(request)
        val outFile = File.createTempFile("curl-site", ".bin")
        val metaFile = File.createTempFile("curl-meta", ".txt")
        val headerFile = File.createTempFile("curl-hdr", ".txt")
        var bodyFile: File? = null
        try {
            bodyFile = writeBodyToTemp(request)
            val cmd = buildCommand(request, outFile, headerFile, bodyFile, maxTimeSec)
            // curl's -w template writes to stdout; capture it into metaFile.
            val process = ProcessBuilder(cmd)
                .redirectOutput(metaFile)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(maxTimeSec, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw java.io.IOException("curl timed out for ${request.url}")
            }
            val exit = process.exitValue()
            if (exit != 0) {
                throw java.io.IOException("curl exited $exit for ${request.url}")
            }

            // curl -w 的三行模板可能与合并进来的 stderr 交错、且 %{content_type}
            // 在无 Content-Type 响应头时可能带尾随换行：统一走 parseMeta 清洗。
            val parsed = parseMeta(metaFile.readText(), fallbackUrl = request.url.toString())
            val code = parsed.code
            val contentType = parsed.contentType
            val bytes = outFile.readBytes()

            val effectiveUrl = parsed.effectiveUrl
            val resolvedContentType = contentType.ifEmpty { "application/octet-stream" }
            val responseHeaders = okhttp3.Headers.Builder()
                .add("Content-Type", resolvedContentType)
            // Replay raw Set-Cookie lines so OkHttp's BridgeInterceptor (which
            // runs after this application interceptor) stores them in the jar.
            val headersRaw = headerFile.readText()
            rawSetCookies(headersRaw).forEach { responseHeaders.add("Set-Cookie", it) }

            // 诊断日志：非 2xx 或空 body 时记录状态码/最终 URL/body 长度/重定向轨迹。
            // 此前这类响应在下游日志里只剩 "SiteException: "（空消息），状态码被
            // SiteEngine 的 ParseException 分支吞掉，根因不可定位（2026-12-26 生产
            // 事故：detail 请求全部空 body、curl 退出码 0、无任何状态信息可见）。
            if (code !in 200..299 || bytes.isEmpty()) {
                val hops = headersRaw.lineSequence()
                    .filter { it.startsWith("HTTP/") || it.trim().lowercase().startsWith("location:") }
                    .joinToString(" | ") { it.trim() }
                logger.warn(
                    "Gallery Site response anomaly: url={} code={} effectiveUrl={} bodyLen={} " +
                        "contentType={} hops=[{}]",
                    request.url, code, effectiveUrl, bytes.size, contentType, hops.take(800),
                )
            }

            // 跟随完重定向后仍落在 remoteapi.php（或响应头暴露了该跳转）＝存储的
            // 会话 cookie 已被 EH 拒绝。合成响应本身带 body（挑战页/跳转页），
            // 不再是空 body，解析器至少能拿到可识别的页面；同时触发会话失效回调
            // 并留下 WARN，避免「image URL unavailable」式的无限重试风暴。
            val sessionChallenge = effectiveUrl.contains(REMOTE_API_MARKER) ||
                headersRaw.contains(REMOTE_API_MARKER, ignoreCase = true)
            if (sessionChallenge) {
                logger.warn(
                    "Gallery Site session challenge detected (remoteapi.php) for {}; " +
                        "stored session rejected, invalidating so re-login can proceed",
                    request.url,
                )
                responseHeaders.add(SESSION_CHALLENGE_HEADER, "1")
                runCatching(onSessionChallenge)
                    .onFailure { logger.warn("Session challenge invalidation callback failed: {}", it.message) }
            }

            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Curl")
                .headers(responseHeaders.build())
                .body(bytes.toResponseBody(resolvedContentType.toMediaTypeOrNull()))
                .build()
        } finally {
            outFile.delete()
            metaFile.delete()
            headerFile.delete()
            bodyFile?.delete()
        }
    }

    /** Persists a non-empty request body (EH api.php POSTs JSON) for curl's --data-binary. */
    private fun writeBodyToTemp(request: Request): File? {
        val body = request.body ?: return null
        if (body.contentLength() == 0L) return null
        val file = File.createTempFile("curl-body", ".bin")
        file.outputStream().use { os ->
            CurlBodyWriter.writeBody(body, os)
        }
        return file
    }

    /**
     * P4: per-request curl `--max-time`（秒）。请求方可用 OkHttp request tag
     * （[Int] 类型）携带覆盖值，钳 1..[maxTimeoutSec]；无 tag（如阅读器页图）
     * 维持 [maxTimeoutSec]（默认 60s）。tag 只是 OkHttp 的元数据，不进线路，
     * 无需在任何方向剥离。
     */
    internal fun resolveMaxTimeSec(request: Request): Long {
        // 注意 tag 类型用 Integer（javaObjectType）：OkHttp Builder.tag 会
        // type.cast(value)，原始类型 int.class 对装箱值会 CCE。
        val tagged = request.tag(Int::class.javaObjectType) ?: return maxTimeoutSec
        return tagged.coerceIn(1, maxTimeoutSec.toInt()).toLong()
    }

    internal fun buildCommand(
        request: Request,
        outFile: File,
        headerFile: File,
        bodyFile: File?,
        maxTimeSec: Long = resolveMaxTimeSec(request),
    ): List<String> {
        val cmd = mutableListOf(
            "curl", "-sS", "--compressed",
            "-o", outFile.absolutePath,
            "-D", headerFile.absolutePath,
            "-w", RESPONSE_TEMPLATE,
            "--max-time", maxTimeSec.toString(),
            "-A", request.header("User-Agent") ?: "Mozilla/5.0",
        )

        // 跟随重定向（含 3xx → remoteapi.php 会话挑战链路）：有界 5 跳，超限后
        // curl 以退出码 47 结束——上方 exit != 0 分支照旧抛 IOException。
        cmd += listOf("-L", "--max-redirs", "5")

        if (bodyFile != null) {
            cmd += listOf("--data-binary", "@" + bodyFile.absolutePath)
        }

        val referer = request.header("Referer")
        if (!referer.isNullOrEmpty()) {
            cmd += listOf("-e", referer)
        }

        val cookies = cookieJar.loadForRequest(request.url)
        if (cookies.isNotEmpty()) {
            cmd += listOf("-H", "Cookie: " + cookies.joinToString("; ") { "${it.name}=${it.value}" })
        }

        val proxy = proxy()
        if (proxy != null && proxy.type() != Proxy.Type.DIRECT && proxy.address() is InetSocketAddress) {
            val addr = proxy.address() as InetSocketAddress
            val scheme = if (proxy.type() == Proxy.Type.SOCKS) "socks5" else "http"
            cmd += listOf("-x", "$scheme://${addr.hostString}:${addr.port}")
        }

        request.headers.forEach { (name, value) ->
            if (name.equals("User-Agent", ignoreCase = true) ||
                name.equals("Referer", ignoreCase = true) ||
                name.equals("Cookie", ignoreCase = true) ||
                name.equals("Host", ignoreCase = true) ||
                // curl derives these from --data-binary / the body itself.
                name.equals("Content-Length", ignoreCase = true) ||
                name.equals("Transfer-Encoding", ignoreCase = true)) {
                return@forEach
            }
            cmd += listOf("-H", "$name: $value")
        }

        cmd += request.url.toString()
        return cmd
    }

    /** Raw Set-Cookie header lines from curl's -D output. */
    private fun rawSetCookies(raw: String): List<String> {
        val result = mutableListOf<String>()
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("set-cookie:", ignoreCase = true)) {
                result.add(trimmed)
            }
        }
        return result
    }

    private fun isGallerySiteHost(host: String): Boolean =
        host.equals("exhentai.org") || host.endsWith(".exhentai.org") ||
            host.equals("e-hentai.org") || host.endsWith(".e-hentai.org") ||
            host.equals("lofi.e-hentai.org") || host.endsWith(".lofi.e-hentai.org") ||
            host.equals("ehgt.org") || host.endsWith(".ehgt.org")
}
