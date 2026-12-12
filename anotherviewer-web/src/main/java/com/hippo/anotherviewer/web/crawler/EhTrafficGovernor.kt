package com.hippo.anotherviewer.web.crawler

import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.Random

/**
 * EH 抓取速率总闸：全进程、跨任务/跨订阅共享的「真实用户节奏」节流器。
 *
 * 背景（2026-12-10/11 两次 IP 封禁）：单靠每任务并发限制，2–3 个下载同时跑、
 * 外加订阅刷新/追补，会在短时间内叠出远超真人的页面请求频率；EH 的限流按
 * 来源 IP 的频率判定，持续高频 = 封禁。真人的浏览节奏是「看一页停几秒、
 * 一个画廊看完再下一个」，这里就按这个模型限速：
 *
 *  - **页面级**：每两个 EH 页面请求（列表页/详情页/页预览页）之间至少间隔
 *    `page-interval-ms` + 随机抖动 `page-jitter-ms`（默认 3s + 0–2s）。随机
 *    抖动避免固定周期这种明显非人特征。
 *  - **画廊级**：两个下载画廊的开始之间至少间隔 `gallery-interval-ms` + 抖动
 *    （默认 30s + 0–10s，用户明确「一分钟抓一个都能接受」）。
 *  - **图片级**：两张图片字节流请求之间至少间隔 `image-interval-ms`（默认
 *    10s，固定值无抖动）。2026-12 风控升级期间用户要求「下载先锁成 10 秒
 *    一张图片」，下载吞吐因此固定为约 6 张/分钟。
 *
 * 调用点：页面级仅限真正发往 EH 文档页的请求（core 的 `SiteEngine.getGalleryList` /
 * `getGalleryDetail` / `getGalleryPage`，经 GalleryLookupService，以及订阅
 * 刷新/追补的列表页）；图片级在 DownloadService 下载每张图片字节流之前调用。
 * 图片 CDN 与文档页风控本独立，但风控期按最保守节奏统一排队。
 *
 * 被中断（线程 interrupt / 停机）时返回 false，调用方应中止本轮抓取而不是
 * 继续发请求。
 */
@Component
class EhTrafficGovernor(
    @Value("\${anotherviewer.crawler.page-interval-ms:3000}")
    private val pageIntervalMs: Long = 3000,
    @Value("\${anotherviewer.crawler.page-jitter-ms:2000}")
    private val pageJitterMs: Long = 2000,
    @Value("\${anotherviewer.crawler.gallery-interval-ms:30000}")
    private val galleryIntervalMs: Long = 30000,
    @Value("\${anotherviewer.crawler.gallery-jitter-ms:10000}")
    private val galleryJitterMs: Long = 10000,
    @Value("\${anotherviewer.crawler.image-interval-ms:10000}")
    private val imageIntervalMs: Long = 10000,
    private val audit: CrawlAuditLogger,
) {
    private val logger = LoggerFactory.getLogger(EhTrafficGovernor::class.java)
    private val lock = Any()
    private val random = Random()

    /** 下一次允许放行页面请求的时刻（epoch ms）。 */
    private var nextPageAt = 0L

    /** 下一次允许开始下载新画廊的时刻（epoch ms）。 */
    private var nextGalleryAt = 0L

    /** 下一次允许请求图片字节流的时刻（epoch ms）。 */
    private var nextImageAt = 0L

    /**
     * 等待并放行一次 EH 页面请求。阻塞调用线程直到节流窗口到达。
     *
     * @return false 表示等待被中断（调用方应中止抓取）；true 表示可以发请求。
     */
    fun acquirePage(kind: String, gid: Long = 0L, url: String? = null): Boolean {
        val deadline: Long
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val at = maxOf(now, nextPageAt)
            nextPageAt = at + pageIntervalMs + jitter(pageJitterMs)
            deadline = at
        }
        val waitMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        if (!waitUntil(deadline)) {
            audit.log("page_wait_interrupted", "kind" to kind, "gid" to gid, "url" to url)
            return false
        }
        audit.log(
            "page_request",
            "kind" to kind,
            "gid" to gid,
            "url" to url,
            "waitMs" to waitMs,
            "intervalMs" to pageIntervalMs,
        )
        return true
    }

    /**
     * 等待并放行「开始下载一个新的画廊」。画廊级节奏比页面级更慢，用于把
     * 批量下载摊平成「一分钟一部」的真人节奏。
     *
     * @return false 表示等待被中断。
     */
    fun acquireGallery(gid: Long): Boolean {
        val deadline: Long
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val at = maxOf(now, nextGalleryAt)
            nextGalleryAt = at + galleryIntervalMs + jitter(galleryJitterMs)
            deadline = at
        }
        val waitMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        if (!waitUntil(deadline)) {
            audit.log("gallery_wait_interrupted", "gid" to gid)
            return false
        }
        if (waitMs > 1000) {
            logger.info("画廊 {} 按真实用户节奏等待 {} ms 后开始", gid, waitMs)
        }
        audit.log("gallery_start", "gid" to gid, "waitMs" to waitMs, "intervalMs" to galleryIntervalMs)
        return true
    }

    /**
     * 等待并放行一次图片字节流请求（EH 图床 CDN）。风控期固定间隔、无抖动：
     * 「10 秒一张图片」。
     *
     * @return false 表示等待被中断（调用方应中止本轮下载）。
     */
    fun acquireImage(gid: Long = 0L, url: String? = null): Boolean {
        val deadline: Long
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val at = maxOf(now, nextImageAt)
            nextImageAt = at + imageIntervalMs
            deadline = at
        }
        val waitMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        if (!waitUntil(deadline)) {
            audit.log("image_wait_interrupted", "gid" to gid, "url" to url)
            return false
        }
        audit.log(
            "image_request",
            "gid" to gid,
            "url" to url,
            "waitMs" to waitMs,
            "intervalMs" to imageIntervalMs,
        )
        return true
    }

    /** 启动时打印一次生效节奏，部署后可直接从日志确认配置。 */
    @PostConstruct
    fun logEffectiveRate() {
        logger.info(
            "EH 抓取节奏：页面 {}~{}ms、画廊 {}~{}ms、图片固定 {}ms；审计日志 {}",
            pageIntervalMs, pageIntervalMs + pageJitterMs,
            galleryIntervalMs, galleryIntervalMs + galleryJitterMs,
            imageIntervalMs,
            audit.currentFile() ?: "disabled",
        )
    }

    /** 测试/运维观测：当前生效的页面间隔（ms，不含抖动）。 */
    fun pageInterval(): Long = pageIntervalMs

    /** 测试/运维观测：当前生效的画廊间隔（ms，不含抖动）。 */
    fun galleryInterval(): Long = galleryIntervalMs

    /** 测试/运维观测：当前生效的图片间隔（ms，固定值）。 */
    fun imageInterval(): Long = imageIntervalMs

    private fun jitter(max: Long): Long = if (max <= 0) 0L else random.nextLong(max + 1)

    /**
     * 分段 sleep 以便及时响应中断与停机；单次等待上限 10 分钟（防御性，
     * 避免配置错误导致线程永久挂起）。
     */
    private fun waitUntil(deadline: Long): Boolean {
        val giveUpAt = System.currentTimeMillis() + MAX_WAIT_MS
        while (true) {
            val now = System.currentTimeMillis()
            val wait = deadline - now
            if (wait <= 0) return true
            if (now > giveUpAt) {
                logger.warn("节流等待超过 {} ms 上限，强制放行", MAX_WAIT_MS)
                return true
            }
            try {
                Thread.sleep(minOf(wait, 500L))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private companion object {
        const val MAX_WAIT_MS = 10L * 60 * 1000
    }
}
