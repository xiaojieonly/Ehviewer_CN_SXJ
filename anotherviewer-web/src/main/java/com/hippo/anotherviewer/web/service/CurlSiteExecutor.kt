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
    /**
     * P0-1 熔断喂入回调：站点软质形态失败（curlTimeout/curlExitN/emptyBody2xx/
     * nonHtmlBody2xx/http403/http5xx）上报。SiteSessionManager 接到
     * EhAvailabilityService.reportSiteRequestFailure。默认 no-op（直构测试不喂）。
     */
    private val onSiteRequestFailure: (String) -> Unit = {},
    /** P0-1：任何真实上游投递上报（清零连续失败计数）。默认 no-op。 */
    private val onSiteRequestSuccess: () -> Unit = {},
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

        /**
         * P0-1 形态分类纯函数（与 [intercept] 异常分支同一口径，可直测）：
         * - 2xx 且空 body → "emptyBody2xx"；
         * - 403 / 429 / 5xx → "http<code>"（保留原码，聚合按形态 key）；
         * - 其它 4xx → "http4xx"（同 key 聚合，避免 404/410 等碎片化）；
         * - 其余（0、3xx 等）→ "http<code>"。
         * 注意：intercept 仅在「非 2xx 或空 body」分支调用本函数；(200, false)
         * 生产不可达，若被调用落入 else 分支得 "http200"（测试钉住）。
         */
        internal fun morphologyFor(code: Int, bodyEmpty: Boolean): String = when {
            code in 200..299 && bodyEmpty -> "emptyBody2xx"
            code == 403 || code == 429 || code in 500..599 -> "http$code"
            code in 400..499 -> "http4xx"
            else -> "http$code"
        }

        /**
         * P0-1 熔断喂入谓词（与 [intercept] 内同一口径）：仅 2xx 空 body / 403 / 5xx
         * 计入连续失败；404/429/3xx 等形态不喂（ban 另有 onDownloadBan 通道）。
         */
        internal fun feedsCircuit(morphology: String, code: Int): Boolean =
            morphology == "emptyBody2xx" || morphology == "http403" || code in 500..599

        /**
         * P0-1 垃圾页判定纯函数：gallery 页面主机（见 [isGalleryPageHost]，非图片
         * 主机、非 API 端点）的 2xx body 连 '<' 都没有——SiteEngine 必抛解析异常，
         * 软质失败计入连续失败（2026-12-26 事故形态）。
         */
        internal fun isJunkPage2xx(host: String, url: String, bytes: ByteArray): Boolean =
            isGalleryPageHost(host) &&
                !url.contains("api.php") &&
                !url.contains(REMOTE_API_MARKER) &&
                bytes.indexOf('<'.code.toByte()) < 0

        /** P0-1：是否 gallery 页面主机（服务 HTML）——图片主机（lofi./ehgt）不算。 */
        internal fun isGalleryPageHost(host: String): Boolean =
            !host.startsWith("lofi.") &&
                (host.equals("exhentai.org") || host.endsWith(".exhentai.org") ||
                    host.equals("e-hentai.org") || host.endsWith(".e-hentai.org"))
    }

    private val logger = LoggerFactory.getLogger(CurlSiteExecutor::class.java)

    /** P2-1 异常日志聚合器（5 分钟窗口、按形态 key、惰性刷新；见 CurlSiteAnomalyAggregator）。 */
    private val siteAnomalyAggregator = CurlSiteAnomalyAggregator(
        emitSummary = { summary -> logger.warn(summary) },
    )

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
                runCatching { onSiteRequestFailure("curlTimeout") }
                    .onFailure { logger.warn("Site request failure callback failed (curlTimeout): {}", it.message) }
                throw java.io.IOException("curl timed out for ${request.url}")
            }
            val exit = process.exitValue()
            if (exit != 0) {
                runCatching { onSiteRequestFailure("curlExit$exit") }
                    .onFailure { logger.warn("Site request failure callback failed (curlExit$exit): {}", it.message) }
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

            // 诊断日志（P2-1 聚合）：非 2xx 或空 body——5 分钟窗口内同一形态 key 仅
            // 首条完整 WARN，后续只计数抑制，窗口到期惰性刷一条汇总 WARN（见
            // CurlSiteAnomalyAggregator）。此前这类响应在下游日志里只剩
            // "SiteException: "（空消息），状态码被 SiteEngine 的 ParseException 分支
            // 吞掉，根因不可定位（2026-12-26 生产事故：detail 请求全部空 body、
            // curl 退出码 0、无任何状态信息可见）。
            if (code !in 200..299 || bytes.isEmpty()) {
                val hops = headersRaw.lineSequence()
                    .filter { it.startsWith("HTTP/") || it.trim().lowercase().startsWith("location:") }
                    .joinToString(" | ") { it.trim() }
                val morphology = morphologyFor(code, bytes.isEmpty())
                // P0-1 熔断喂入：仅站点软质形态计入连续失败（2xx 空 body / 403 / 5xx）；
                // 404/429/3xx 属单页缺失或限流事件，不喂熔断（ban 另有 onDownloadBan 通道）。
                if (feedsCircuit(morphology, code)) {
                    runCatching { onSiteRequestFailure(morphology) }
                        .onFailure { logger.warn("Site request failure callback failed ($morphology): {}", it.message) }
                }
                val sample = "url=${request.url} code=$code effectiveUrl=$effectiveUrl " +
                    "bodyLen=${bytes.size} contentType=$contentType hops=[${hops.take(800)}]"
                if (siteAnomalyAggregator.record(morphology, sample) == CurlSiteAnomalyAggregator.Decision.LOG_FULL) {
                    logger.warn(
                        "Gallery Site response anomaly: url={} code={} effectiveUrl={} bodyLen={} " +
                            "contentType={} hops=[{}]",
                        request.url, code, effectiveUrl, bytes.size, contentType, hops.take(800),
                    )
                }
            } else if (code in 200..299) {
                // P0-1 熔断喂入：2xx 有真实内容＝成功，清零连续失败计数。例外形态：
                // gallery 页面主机（非图片主机、非 API 端点）的 2xx body 连 '<' 都没有——
                // SiteEngine 必抛解析异常（"HTTP 200 non-HTML body"，SiteEngine.java:156-165），
                // 软质失败，计入连续失败（2026-12-26 事故：detail body 全空/垃圾、curl 退出码 0）。
                val junkPage = isJunkPage2xx(request.url.host, request.url.toString(), bytes)
                if (junkPage) {
                    runCatching { onSiteRequestFailure("nonHtmlBody2xx") }
                        .onFailure { logger.warn("Site request failure callback failed (nonHtmlBody2xx): {}", it.message) }
                } else {
                    runCatching { onSiteRequestSuccess() }
                        .onFailure { logger.warn("Site request success callback failed: {}", it.message) }
                }
            }

            // 跟随完重定向后仍落在 remoteapi.php（或响应头暴露了该跳转）＝存储的
            // 会话 cookie 已被 EH 拒绝。合成响应本身带 body（挑战页/跳转页），
            // 不再是空 body，解析器至少能拿到可识别的页面；同时触发会话失效回调
            // 并留下 WARN，避免「image URL unavailable」式的无限重试风暴。
            val sessionChallenge = effectiveUrl.contains(REMOTE_API_MARKER) ||
                headersRaw.contains(REMOTE_API_MARKER, ignoreCase = true)
            if (sessionChallenge) {
                // P2-1：挑战 WARN 同窗口聚合（行为不变：标记头+失效回调每请求照旧）。
                if (siteAnomalyAggregator.record(
                        "sessionChallenge",
                        "url=${request.url} effectiveUrl=$effectiveUrl",
                    ) == CurlSiteAnomalyAggregator.Decision.LOG_FULL) {
                    logger.warn(
                        "Gallery Site session challenge detected (remoteapi.php) for {}; " +
                            "stored session rejected, invalidating so re-login can proceed",
                        request.url,
                    )
                }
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

/**
 * P2-1 CurlSiteExecutor 侧异常日志聚合器（自包含副本；DownloadService 侧另有一份
 * DownloadAnomalyAggregator——刻意不抽公共基类，设计约束不允许新增主源文件）。
 *
 * 5 分钟窗口内按 key：[record] 首次返回 [Decision.LOG_FULL]（调用方打完整 WARN），
 * 后续只累计抑制计数；每次 record 时惰性刷新——窗口已过期且抑制数 > 0 的 key 经
 * [emitSummary] 发一条汇总 WARN（形态/样例/累计/抑制数/时间跨度）后移除；抑制数
 * == 0 的 key 静默移除。不引入常驻线程：刷新点就是每次异常事件。
 */
internal class CurlSiteAnomalyAggregator(
    private val windowMs: Long = 5 * 60 * 1000L,
    private val emitSummary: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal enum class Decision { LOG_FULL, SUPPRESS }

    private class Entry(
        var first: Long,
        var last: Long,
        var count: Int,
        var suppressed: Int,
        var sample: String,
    )

    private val entries = LinkedHashMap<String, Entry>()

    /** 记录一次异常：窗口内首条返回 [Decision.LOG_FULL]（调用方打完整 WARN），其余 SUPPRESS（已计数）。 */
    @Synchronized
    fun record(key: String, sample: String): Decision {
        val t = now()
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (t - e.value.last > windowMs) {
                if (e.value.suppressed > 0) {
                    emitSummary(
                        "Curl Site anomaly summary (${windowMs}ms window): key=${e.key} " +
                            "cumulative ${e.value.count} times (suppressed ${e.value.suppressed} full WARNs) " +
                            "first=${java.time.Instant.ofEpochMilli(e.value.first)} " +
                            "last=${java.time.Instant.ofEpochMilli(e.value.last)} sample=${e.value.sample}"
                    )
                }
                it.remove()
            }
        }
        val entry = entries.getOrPut(key) { Entry(t, t, 0, 0, sample.take(300)) }
        entry.last = t
        entry.count++
        return if (entry.count == 1) {
            entry.sample = sample.take(300)
            Decision.LOG_FULL
        } else {
            entry.suppressed++
            Decision.SUPPRESS
        }
    }
}
