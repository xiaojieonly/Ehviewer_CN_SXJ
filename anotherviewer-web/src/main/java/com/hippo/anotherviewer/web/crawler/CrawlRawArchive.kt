package com.hippo.anotherviewer.web.crawler

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import java.time.LocalDate

/**
 * 原始 HTML 归档（`anotherviewer.crawler.raw-html`）：把 Gallery Site 的
 * 文档页响应原样落盘（按天分目录），供事后 review、重放解析或复核规则命中。
 *
 * 只拦截同站 GET text/html 响应；图片/CDN 字节流与接口 JSON 不归档。
 * 落盘失败只告警——归档绝不阻塞抓取主链路。
 * 空 body（0 字节或仅空白）不落盘：站点请求失败时 curl 会合成空响应
 * （退出码 0、text/html、0 字节），照写会产出无信息量的 0 字节文件并
 * 污染归档目录（生产曾单日积累上万个）。跳过时留一条 DEBUG 便于排查。
 *
 * 归档路径：`${anotherviewer.data-dir}/logs/crawl-raw/yyyy-MM-dd/<epochMs>-<kind>-<gid>.html`，
 * 并在同一份审计流水里写一条 `raw_page` 事件（path/bytes/url）。
 */
@Component
class CrawlRawArchive(
    @Value("\${anotherviewer.crawler.raw-html:true}")
    private val enabled: Boolean = true,
    @Value("\${anotherviewer.crawler.raw-dir:\${anotherviewer.data-dir}/logs/crawl-raw}")
    private val rawDir: String = "./data/logs/crawl-raw",
    private val audit: CrawlAuditLogger? = null,
) {
    companion object {
        /** 单页上限：正常列表/详情页 50–150KB，8MB 足以覆盖异常大页面并防爆内存。 */
        private const val MAX_CAPTURE_BYTES = 8L * 1024 * 1024
        private val SITE_HOSTS = setOf("e-hentai.org", "exhentai.org")
        private val GID = Regex("/g/(\\d+)/|/s/[^/]+/(\\d+)(?:-|/)|/p/(\\d+)/")
    }

    private val logger = LoggerFactory.getLogger(CrawlRawArchive::class.java)

    fun capture(request: Request, response: Response): Response {
        if (!enabled) return response
        if (request.method != "GET") return response
        if (request.url.host.lowercase() !in SITE_HOSTS) return response
        val contentType = response.body?.contentType()?.toString() ?: ""
        if (!contentType.contains("text/html", ignoreCase = true)) return response
        return try {
            val bytes = response.peekBody(MAX_CAPTURE_BYTES).bytes()
            // 空 body 不落盘也不记审计事件（没有文件可指）；peek 不消费
            // body，响应原样透传，下游语义不变。
            if (isEmptyBody(bytes)) {
                logger.debug("raw HTML body 为空（{} 字节），跳过归档：{}", bytes.size, request.url)
                return response
            }
            val kind = kindOf(request.url.toString())
            val gid = gidOf(request.url.toString())
            val dir = Paths.get(rawDir, LocalDate.now().toString())
            Files.createDirectories(dir)
            val file = dir.resolve("${Instant.now().toEpochMilli()}-$kind-$gid.html")
            Files.write(file, bytes)
            audit?.log(
                "raw_page",
                "kind" to kind,
                "gid" to gid,
                "url" to request.url.toString(),
                "path" to file.toAbsolutePath().toString(),
                "bytes" to bytes.size,
            )
            response
        } catch (e: Exception) {
            logger.warn("raw HTML 归档失败（{}）：{}", request.url, e.message)
            response
        }
    }

    private fun kindOf(url: String): String = when {
        url.contains("/g/") -> "detail"
        url.contains("/s/") -> "page"
        url.contains("/p/") -> "preview"
        url.contains("f_search") || url.contains("/?") -> "list"
        else -> "doc"
    }

    private fun gidOf(url: String): String {
        val m = GID.find(url) ?: return "0"
        return m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: "0"
    }

    /** body 是否为空：0 字节，或全部由 ASCII 空白字符组成。 */
    private fun isEmptyBody(bytes: ByteArray): Boolean = bytes.all { b ->
        b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\n'.code.toByte() ||
            b == '\r'.code.toByte() || b == '\u000B'.code.toByte() || b == '\u000C'.code.toByte()
    }
}

/**
 * 把 [CrawlRawArchive] 挂到 Gallery Site 客户端。必须位于 [CurlSiteExecutor]
 * 外层（先注册）：站点流量由 curl 合成响应，只有外层拦截器才看得到最终 body。
 */
class CrawlRawCaptureInterceptor(private val archive: CrawlRawArchive?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val target = archive ?: return response
        return try {
            target.capture(chain.request(), response)
        } catch (e: Exception) {
            response
        }
    }
}
