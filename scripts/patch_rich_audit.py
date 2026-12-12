import io, sys

ROOT = r'C:\Users\dev\Desktop\AnotherViewer'

def patch(rel, old, new, count=1):
    p = ROOT + '\\' + rel
    data = open(p, 'rb').read().decode('utf-8')
    crlf = '\r\n' in data
    norm = data.replace('\r\n', '\n')
    if new in norm:
        print('already patched', rel)
        return
    n = norm.count(old)
    if n != count:
        raise SystemExit(f'{rel}: expected {count} occurrence(s), found {n} for:\n{old[:120]}')
    norm = norm.replace(old, new, count)
    if crlf:
        norm = norm.replace('\n', '\r\n')
    open(p, 'wb').write(norm.encode('utf-8'))
    print('patched', rel)

# 1) CrawlAuditLogger.kt
R = 'anotherviewer-web\\src\\main\\java\\com\\hippo\\anotherviewer\\web\\crawler\\CrawlAuditLogger.kt'
patch(R,
'''import com.fasterxml.jackson.databind.ObjectMapper
''',
'''import com.fasterxml.jackson.databind.ObjectMapper
import com.hippo.anotherviewer.client.data.GalleryDetail
import com.hippo.anotherviewer.client.data.GalleryInfo
''')
patch(R,
''' *  - `page_wait_interrupted`：等待节流时被中断（抓取中止）
''',
''' *  - `page_wait_interrupted`：等待节流时被中断（抓取中止）
 *  - `list_item`：列表页单条候选的元数据快照（筛选前记录，便于事后 review）
 *  - `gallery_detail`：详情页解析结果快照（标签组/收藏数/大小）
 *  - `raw_page`：原始 HTML 归档（path/bytes/url）
''')
patch(R,
'''    /** 当前生效的日志文件（测试与运维排查用；未启用时返回 null）。 */
''',
'''    /** 列表页单条候选的完整元数据快照（筛选前记录，便于事后 review 与换规则重筛）。 */
    fun logItem(context: String, ruleId: Long?, info: GalleryInfo, url: String? = null) {
        log(
            "list_item",
            "context" to context,
            "ruleId" to ruleId,
            "gid" to info.gid,
            "token" to info.token,
            "title" to info.title,
            "titleJpn" to info.titleJpn,
            "category" to info.category,
            "posted" to info.posted,
            "uploader" to info.uploader,
            "rating" to info.rating,
            "pages" to info.pages,
            "language" to info.simpleLanguage,
            "tags" to info.simpleTags?.toList(),
            "url" to url,
        )
    }

    /** 详情页抓取结果快照（标签组/收藏数/大小等）。 */
    fun logDetail(context: String, detail: GalleryDetail, url: String? = null) {
        log(
            "gallery_detail",
            "context" to context,
            "gid" to detail.gid,
            "token" to detail.token,
            "title" to detail.title,
            "titleJpn" to detail.titleJpn,
            "category" to detail.category,
            "posted" to detail.posted,
            "uploader" to detail.uploader,
            "rating" to detail.rating,
            "pages" to detail.pages,
            "language" to (detail.language ?: detail.simpleLanguage),
            "size" to detail.size,
            "favoriteCount" to detail.favoriteCount,
            "torrentCount" to detail.torrentCount,
            "tags" to detail.tags?.map { g ->
                g.groupName + ":" + (0 until g.size()).joinToString(" ") { g.getTagAt(it) }
            },
            "simpleTags" to detail.simpleTags?.toList(),
            "url" to url,
        )
    }

    /** 当前生效的日志文件（测试与运维排查用；未启用时返回 null）。 */
''')

# 2) SiteSessionManager.kt: options after syncClock
R = 'anotherviewer-web\\src\\main\\java\\com\\hippo\\anotherviewer\\web\\service\\SiteSessionManager.kt'
patch(R,
'''    private val syncClock: SyncClock? = null,
) {''',
'''    private val syncClock: SyncClock? = null,
    /** 抓取审计流水与原始 HTML 归档（可空：测试直构时保持默认关闭）。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
    private val rawArchive: com.hippo.anotherviewer.web.crawler.CrawlRawArchive? = null,
) {''')
patch(R,
'''            .addInterceptor(CurlSiteExecutor(cookieStore, proxy = { proxyManager.activeProxy() }))''',
'''            // 原始 HTML 归档必须在 CurlSiteExecutor 外层（先注册）：站点流量由 curl
            // 合成响应，只有外层拦截器才看得到最终 body。
            .addInterceptor(com.hippo.anotherviewer.web.crawler.CrawlRawCaptureInterceptor(rawArchive))
            .addInterceptor(CurlSiteExecutor(cookieStore, proxy = { proxyManager.activeProxy() }))''')

# 3) GalleryLookupService.kt
R = 'anotherviewer-web\\src\\main\\java\\com\\hippo\\anotherviewer\\web\\service\\GalleryLookupService.kt'
patch(R,
'''    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
) {''',
'''    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,
    /** 抓取审计流水（详情页快照）。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
) {''')
patch(R,
'''        val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))
        detailCache.put(gid, detail)''',
'''        val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))
        audit?.logDetail("detail", detail, SiteUrl.getGalleryDetailUrl(gid, token))
        detailCache.put(gid, detail)''')

# 4) SubscriptionRefreshService.kt
R = 'anotherviewer-web\\src\\main\\java\\com\\hippo\\anotherviewer\\web\\service\\SubscriptionRefreshService.kt'
patch(R,
'''            val items = result.galleryInfoList ?: emptyList()
            if (items.isEmpty()) break // 无更多结果''',
'''            val items = result.galleryInfoList ?: emptyList()
            items.forEach { info ->
                audit?.logItem(
                    "refresh", rule.id, info,
                    com.hippo.anotherviewer.client.SiteUrl.getGalleryDetailUrl(info.gid, info.token),
                )
            }
            if (items.isEmpty()) break // 无更多结果''')

# 5) SubscriptionBackfillService.kt
R = 'anotherviewer-web\\src\\main\\java\\com\\hippo\\anotherviewer\\web\\service\\SubscriptionBackfillService.kt'
patch(R,
'''            val items = result.galleryInfoList ?: emptyList()
            if (items.isEmpty()) {
                stoppedReason = "END_OF_LIST"''',
'''            val items = result.galleryInfoList ?: emptyList()
            items.forEach { info ->
                audit?.logItem(
                    "backfill", rule.id, info,
                    com.hippo.anotherviewer.client.SiteUrl.getGalleryDetailUrl(info.gid, info.token),
                )
            }
            if (items.isEmpty()) {
                stoppedReason = "END_OF_LIST"''')

# 6) application.yml
R = 'anotherviewer-web\\src\\main\\resources\\application.yml'
patch(R,
"""    audit-enabled: true
""",
"""    audit-enabled: true
    # 完整内容快照：列表每条候选 + 详情解析结果写 JSONL；原始 HTML 按天归档。
    raw-html: true
    raw-dir: \${anotherviewer.data-dir}/logs/crawl-raw
""")
print('all patches applied')
