package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteRequestBuilder
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.parser.TorrentParser
import com.hippo.anotherviewer.web.dto.TorrentItem
import com.hippo.anotherviewer.web.util.bytesBounded
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Torrent list + download backed by anotherviewer-core's TorrentParser and the
 * shared Gallery Site session client.
 *
 * The torrent list is parsed from the gallery's `gallerytorrents.php` page.
 * Each parsed `TorrentInfo` carries its own `.torrent` href (`url`, filled from
 * the same `<form>` block as title/posted), so a download URL always belongs to
 * the row it is shown on. The previous implementation re-extracted the hrefs
 * with a page regex and paired them to the parsed rows by index; a skipped
 * `<form>` block shifted every later row onto its predecessor's torrent.
 */
@Service
class TorrentService(
    private val galleryLookup: GalleryLookupService,
    private val sessionManager: SiteSessionManager,
    private val config: com.hippo.anotherviewer.web.config.SiteCoreConfigProperties,
) {
    private val logger = LoggerFactory.getLogger(TorrentService::class.java)
    private val client get() = sessionManager.okHttpClient

    fun listTorrents(gid: Long): List<TorrentItem> {
        val token = galleryLookup.findToken(gid) ?: return emptyList()
        return try {
            val url = SiteUrl.getHost() + "gallerytorrents.php?gid=$gid&t=$token"
            val request = SiteRequestBuilder(url, SiteUrl.getGalleryDetailUrl(gid, token)).build()
            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            } ?: return emptyList()

            TorrentParser.parse(body).map { info ->
                TorrentItem(
                    gid = gid,
                    // 兜底：解析器保证成功解析的行都有 url；若该契约被破坏，宁可把 token
                    // 留空（下载时按文件不可用失败），也不回退到「按下标另抽 href」——
                    // 那种兜底会静默把别的种子 URL 配到当前行。
                    token = info.url ?: "",
                    name = info.title ?: "",
                    size = "",
                    addedTime = info.posted ?: ""
                )
            }
        } catch (e: Exception) {
            logger.warn("Failed to list torrents for gid={}", gid, e)
            emptyList()
        }
    }

    /**
     * Fetch the `.torrent` file bytes for a torrent URL/token. The host is
     * restricted to known Gallery Site torrent hosts (SSRF guard).
     */
    fun fetchTorrentFile(token: String): ByteArray? {
        val url = token.toHttpUrlOrNull() ?: return null
        if (!isAllowedTorrentHost(url.host)) {
            logger.warn("Blocked torrent download from disallowed host: {}", url.host)
            return null
        }
        return try {
            val request = okhttp3.Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                // MASTER-2026-08-22 S2：有界读取，超限视为失败（null，与既有失败语义一致）。
                try {
                    response.body?.bytesBounded(config.proxy.maxResponseBytes)
                } catch (e: com.hippo.anotherviewer.web.util.ResponseTooLargeException) {
                    logger.warn("Torrent file exceeds {} bytes, rejected: {}", e.maxBytes, token)
                    null
                }
            }
        } catch (e: Exception) {
            logger.warn("Failed to download torrent file from {}", token, e)
            null
        }
    }

    /**
     * Initiates a torrent download. Returns true when the `.torrent` file was
     * fetched successfully.
     */
    fun downloadTorrent(token: String): Boolean = fetchTorrentFile(token) != null

    private fun isAllowedTorrentHost(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("www.")
        return normalized == "ehtracker.org" ||
            normalized == "e-hentai.org" ||
            normalized == "exhentai.org"
    }
}
