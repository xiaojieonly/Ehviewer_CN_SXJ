package com.hippo.anotherviewer.web.service

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.data.GalleryDetail
import com.hippo.anotherviewer.client.exception.SiteException
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import com.hippo.anotherviewer.web.repository.LocalFavoriteInfoRepository
import jakarta.annotation.PostConstruct
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit

/**
 * Shared gateway for resolving Gallery Site gallery metadata through the single
 * [SiteSessionManager] client: token lookup (downloads → history → favorites),
 * gallery page counts (via `SiteEngine.getGalleryDetail`) and per-page image
 * URLs (via `SiteEngine.getGalleryPage`, EH page numbers are 1-based).
 *
 * Used by the image streaming endpoint, the processing pipeline and the
 * torrent/archive services so every upstream request shares one cookie jar
 * and one browser fingerprint.
 *
 * Image URLs: EH serves every image page under its own token
 * (`/s/<pageToken>/<gid>-<page>`, distinct from the gallery detail token).
 * The per-page URLs are parsed from the gallery detail page's preview data
 * ([GalleryDetail.previewSet]); the detail page is cached per gid so page
 * fetches (reader paging, downloads) do not re-fetch it for every page.
 */
@Service
class GalleryLookupService(
    private val downloadRepository: DownloadInfoRepository,
    private val historyRepository: HistoryInfoRepository,
    private val favoriteRepository: LocalFavoriteInfoRepository,
    private val sessionManager: SiteSessionManager,
    private val availability: EhAvailabilityService,
    /** EH 抓取速率总闸（真实用户节奏）：详情/预览/页请求全部经此放行。 */
    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
    /** 抓取审计流水（详情页快照）。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
) {
    private val client get() = sessionManager.okHttpClient

    /**
     * Detail-page cache keyed by gid. The preview data carries every page's
     * `/s/` URL (each with its own token); a short TTL bounds token staleness
     * while keeping reader paging and batch downloads off the detail page.
     */
    private val detailCache: Cache<Long, GalleryDetail> = Caffeine.newBuilder()
        .expireAfterWrite(10, TimeUnit.MINUTES)
        .maximumSize(200)
        .build()

    @PostConstruct
    fun init() {
        // SiteEngine.getGalleryList applies the shared filter; make sure the
        // filter singleton exists before any list call (web process never
        // goes through the Android initializer). This is a no-op when
        // BlockFilterService already installed rules — it only seeds the
        // default empty instance.
        SiteEngine.initialize()
    }

    /**
     * Resolve the gallery token from locally stored rows. Returns null when
     * the server has no record of the gallery (no download/history/favorite).
     */
    fun findToken(gid: Long): String? =
        downloadRepository.findByGid(gid)?.token
            ?: historyRepository.findByGid(gid)?.token
            ?: favoriteRepository.findByGid(gid)?.token

    /**
     * Fetch the total page count from the Gallery Site gallery detail page.
     * Throws when the upstream request or parse fails — and immediately
     * [EhUnavailableException] when EH is currently DOWN (no network I/O).
     */
    fun fetchPageCount(gid: Long, token: String): Int {
        if (availability.isBlocked()) throw EhUnavailableException()
        return detail(gid, token).pages
    }

    /**
     * Resolve the page count for a gallery known to the server
     * (token from local rows). Returns null when the gallery is unknown or
     * the count cannot be fetched.
     */
    fun resolvePageCount(gid: Long): Int? {
        val token = findToken(gid) ?: return null
        return try {
            fetchPageCount(gid, token).takeIf { it > 0 }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Resolve the original image URL for a gallery page.
     *
     * @param page 1-based Gallery Site page number
     */
    fun fetchImageUrl(gid: Long, token: String, page: Int): String {
        if (availability.isBlocked()) throw EhUnavailableException()
        val previewSet = detail(gid, token).previewSet
        if (page in 1..previewSet.size()) {
            // Fast path: the first detail page's preview set (20/40 entries).
            val pageUrl = previewSet.getPageUrlAt(page - 1)
            pace("page", gid)
            val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)
            return result.imageUrl
        }
        // 统一阅读器（2026-08-25）：>首页条数的页码走详情分页（?p=N，0-based）——
        // core getGalleryDetail 只解析第一页预览，多页画廊此前第 21 页起全部
        // "Invalid page"。以首页条数为步长定位对应详情页的预览集。
        val perPage = previewSet.size().coerceAtLeast(1)
        val detailPageIndex = (page - 1) / perPage
        if (detailPageIndex <= 0) throw SiteException("Invalid page.")
        val pagedUrl = SiteUrl.getGalleryDetailUrl(gid, token) + "?p=" + detailPageIndex
        pace("preview", gid)
        val paged = SiteEngine.getPreviewSet(null, client, pagedUrl)
        val pagedSet = paged.first
        val idx = (page - 1) % perPage
        if (idx >= pagedSet.size()) throw SiteException("Invalid page.")
        val pageUrl = pagedSet.getPageUrlAt(idx)
        pace("page", gid)
        val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)
        return result.imageUrl
    }

    /**
     * 详情页富化专用的缓存直读（WebUI 详情补强路径）。
     *
     * gid 键查询 [detailCache]（10min TTL 沿用）→ 命中零上游；miss 时经共享
     * client 拉 `SiteEngine.getGalleryDetail` 并回填缓存。上游失败返回 null
     * （调用方回落本地 DTO，语义与原 enrichHistoryDetail 的 try/catch 一致），
     * 评论随 detail 带回。可用性门禁由调用方负责（DOWN 时调用方直接跳过补强）。
     */
    fun getDetailCached(gid: Long, token: String?): GalleryDetail? {
        detailCache.getIfPresent(gid)?.let { return it }
        if (token.isNullOrBlank()) return null
        return try {
            pace("detail", gid)
            val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))
            detailCache.put(gid, detail)
            detail
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 强制上游直取（用户主动打开下载条目时用）：**不读** [detailCache]，
     * 一定打一次详情页，拿到最新字段与**全部评论**（`?hc=1`），并回填缓存。
     *
     * 为什么不走 [getDetailCached]：那里读的是 10 分钟 TTL 的缓存，用户点开
     * 条目就是想看最新的评论和字段，命中旧缓存等于没同步。写回缓存是为了让
     * 紧随其后的页数/预览图解析复用同一次抓取，不再多打一次。
     *
     * 上游失败返回 null（调用方回落本地 DTO，与补强路径语义一致）。
     */
    fun fetchDetailFresh(gid: Long, token: String?, allComments: Boolean = true): GalleryDetail? {
        if (token.isNullOrBlank()) return null
        return try {
            val url = SiteUrl.getGalleryDetailUrl(gid, token, 0, allComments)
            pace("detail", gid)
            val detail = SiteEngine.getGalleryDetail(null, client, url)
            detailCache.put(gid, detail)
            detail
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Gallery detail (page count + per-page preview URLs), cached per gid.
     * On cache miss the detail page is fetched through the shared client.
     * While EH is DOWN the entry point short-circuits with
     * [EhUnavailableException] — even a cache hit is not served, because a
     * caller reaching here was about to issue page-URL fetches against the
     * upstream (which are impossible while DOWN).
     */
    private fun detail(gid: Long, token: String): GalleryDetail {
        if (availability.isBlocked()) throw EhUnavailableException()
        val cached = detailCache.getIfPresent(gid)
        if (cached != null) return cached
        pace("detail", gid)
        val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))
        audit?.logDetail("detail", detail, SiteUrl.getGalleryDetailUrl(gid, token))
        detailCache.put(gid, detail)
        return detail
    }

    /**
     * 详情页 best-effort 获取（标题回填数据源，2026-10-11 打码边界修复）：
     * 命中 10 分钟详情缓存（与 [fetchPageCount]/[fetchImageUrl] 同源，正常下载
     * 路径零额外请求）；EH DOWN / 解析失败返回 null，调用方按「无变化」处理。
     */
    fun bestEffortDetail(gid: Long, token: String): GalleryDetail? =
        try {
            detail(gid, token)
        } catch (e: Exception) {
            null
        }

    /** 经速率总闸放行一次 EH 页面请求；等待被中断时中止本次抓取。 */
    private fun pace(kind: String, gid: Long) {
        val gate = governor ?: return
        if (!gate.acquirePage(kind, gid)) throw InterruptedException("crawl pacing interrupted")
    }
}
