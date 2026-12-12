#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Wire governor/audit into DownloadService, refresh, backfill + yml (LF-safe)."""
import sys

BASE = "C:/Users/dev/Desktop/AnotherViewer/anotherviewer-web/"

def load(path):
    raw = open(path, "rb").read()
    crlf = b"\r\n" in raw
    return raw.decode("utf-8").replace("\r\n", "\n"), crlf

def save(path, text, crlf):
    data = text.replace("\n", "\r\n") if crlf else text
    open(path, "wb").write(data.encode("utf-8"))

def patch(path, pairs, label):
    text, crlf = load(path)
    for old, new in pairs:
        n = text.count(old)
        if n != 1:
            print(f"FAIL {label}: snippet count={n}:\n---\n{old[:300]}")
            sys.exit(1)
        text = text.replace(old, new)
    save(path, text, crlf)
    print(f"OK {label}")

GOV = "com.hippo.anotherviewer.web.crawler.EhTrafficGovernor"
AUD = "com.hippo.anotherviewer.web.crawler.CrawlAuditLogger"

# ---------- DownloadService ----------
patch(BASE + "src/main/java/com/hippo/anotherviewer/web/service/DownloadService.kt", [
    ("""    // 评论落库（2026-12-06）：下载完成异步抓一次，可空以便既有测试构造。
    private val galleryCommentService: GalleryCommentService? = null,
) : DisposableBean {""",
     """    // 评论落库（2026-12-06）：下载完成异步抓一次，可空以便既有测试构造。
    private val galleryCommentService: GalleryCommentService? = null,
    // 抓取节奏总闸（2026-12-12 真实用户速率要求）：页面请求间距与画廊开始
    // 间距统一由 EhTrafficGovernor 放行。默认 null 仅为既有直构测试的源兼容。
    private val governor: """ + GOV + """? = null,
    // 本地抓取审计流水（JSONL）：下载开始/结束事件，供事后 review。
    private val audit: """ + AUD + """? = null,
) : DisposableBean {"""),
    ("""    /**
     * EH 页面请求全局节流：搜索/详情/页 HTML 共用一个最小间隔，跨任务、跨
     * 订阅共享。单靠每任务并发限制，在 2–3 个任务同时跑时仍会叠出高频页
     * 请求（2026-12-11 实测：持续高频页请求直接吃到 IP 封禁）。
     */
    @Value("\\${anotherviewer.download.min-page-request-interval-ms:1200}")
    private var minPageRequestIntervalMs: Long = 1200

    private val pageRequestLock = Any()
    private var lastPageRequestAtMs = 0L
""",
     """    // 页面/画廊节流已收敛到 EhTrafficGovernor（全进程共享，含随机抖动）；
    // 这里不再保留独立的最小间隔，避免两套节拍叠加出不可控的等待。
"""),
    ("""    /**
     * 页面请求节流：等待到距离上一次页请求不足 [minPageRequestIntervalMs] 之后
     * 再放行。返回 false 表示等待被中断（调用方应尽快退出）。
     */
    private fun pacePageRequest(): Boolean {
        val interval = minPageRequestIntervalMs
        if (interval <= 0) return true
        synchronized(pageRequestLock) {
            val wait = lastPageRequestAtMs + interval - System.currentTimeMillis()
            if (wait > 0 && !sleepQuietly(wait)) return false
            lastPageRequestAtMs = System.currentTimeMillis()
        }
        return true
    }
""",
     """    /**
     * 页面请求节流：交由全局 [EhTrafficGovernor] 按真实用户节奏放行。
     * 返回 false 表示等待被中断（调用方应尽快退出）。
     */
    private fun pacePageRequest(kind: String, gid: Long): Boolean =
        governor?.acquirePage(kind, gid) ?: true
"""),
    ("""            if (!pacePageRequest()) return null
            val count = try {""",
     """            if (!pacePageRequest("page_count", gid)) return null
            val count = try {"""),
    ("""            if (!pacePageRequest()) return null
            return try {""",
     """            if (!pacePageRequest("page_url", task.gid)) return null
            return try {"""),
    ("""    private fun runDownload(task: DownloadTask) {
        val downloadDir = File(task.downloadDir)
        downloadDir.mkdirs()
""",
     """    private fun runDownload(task: DownloadTask) {
        val downloadDir = File(task.downloadDir)
        downloadDir.mkdirs()

        // 画廊级节奏：批量下载也要按「一分钟一部」的真人节奏错开开始。
        if (governor?.acquireGallery(task.gid) == false) {
            updateEntity(task.id) {
                it.state = 0
                it.error = "crawl pacing interrupted"
            }
            publishProgress(task, 0, 0, 0)
            return
        }
        audit?.log("gallery_download_start", "gid" to task.gid, "taskId" to task.id)
"""),
    ("""            task.finished.countDown()""",
     """            audit?.log("gallery_download_end", "gid" to task.gid, "taskId" to task.id)
            task.finished.countDown()"""),
], "DownloadService")

# ---------- SubscriptionRefreshService ----------
patch(BASE + "src/main/java/com/hippo/anotherviewer/web/service/SubscriptionRefreshService.kt", [
    ("""    /** 元数据缓存：先缓存再筛选（本地评估不额外请求 EH）。 */
    private val metaCache: SubscriptionMetaCacheService,
) {""",
     """    /** 元数据缓存：先缓存再筛选（本地评估不额外请求 EH）。 */
    private val metaCache: SubscriptionMetaCacheService,
    /** 抓取节奏总闸（真实用户速率）：列表页逐页放行。 */
    private val governor: """ + GOV + """? = null,
    /** 本地抓取审计流水（JSONL）：列表页结果供事后 review。 */
    private val audit: """ + AUD + """? = null,
) {"""),
    ("""            if (!budget.canFetch()) break
            val url = nextUrl
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))""",
     """            if (!budget.canFetch()) break
            val url = nextUrl
            if (governor?.acquirePage("list", url = url) == false) {
                logger.warn("规则 {} 抓取节奏等待被中断，结束本轮", rule.id)
                break
            }
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))"""),
    ("""            budget.recordFetch()
            pagesFetched++

            val items = result.galleryInfoList ?: emptyList()""",
     """            budget.recordFetch()
            pagesFetched++
            audit?.log(
                "list_page",
                "ruleId" to rule.id,
                "url" to url,
                "items" to (result.galleryInfoList?.size ?: 0),
                "gids" to (result.galleryInfoList ?: emptyList()).map { it.gid },
            )

            val items = result.galleryInfoList ?: emptyList()"""),
], "SubscriptionRefreshService")

# ---------- SubscriptionBackfillService ----------
patch(BASE + "src/main/java/com/hippo/anotherviewer/web/service/SubscriptionBackfillService.kt", [
    ("""    /** EH 可用性/封禁状态：封禁页识别与到期自动恢复。 */
    private val availability: EhAvailabilityService,
) {""",
     """    /** EH 可用性/封禁状态：封禁页识别与到期自动恢复。 */
    private val availability: EhAvailabilityService,
    /** 抓取节奏总闸（真实用户速率）：列表页逐页放行。 */
    private val governor: """ + GOV + """? = null,
    /** 本地抓取审计流水（JSONL）：列表页结果供事后 review。 */
    private val audit: """ + AUD + """? = null,
) {"""),
    ("""        val rule = ruleRepository.findById(ruleId).orElse(null)
            ?: return emptyResult(ruleId, "RULE_NOT_FOUND")

        runCatching { sessionManager.requireValidSession() }.onFailure {""",
     """        val rule = ruleRepository.findById(ruleId).orElse(null)
            ?: return emptyResult(ruleId, "RULE_NOT_FOUND")
        if (availability.isBlocked()) return emptyResult(ruleId, "EH_UNAVAILABLE")

        runCatching { sessionManager.requireValidSession() }.onFailure {"""),
    ("""        while (nextUrl != null && pagesScanned < maxPages) {
            val url = nextUrl
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))""",
     """        while (nextUrl != null && pagesScanned < maxPages) {
            val url = nextUrl
            if (governor?.acquirePage("backfill_list", url = url) == false) {
                stoppedReason = "INTERRUPTED"
                break
            }
            val result = runCatching {
                SiteEngine.getGalleryList(null, sessionManager.okHttpClient, url, ruleMode(rule))"""),
    ("""            pagesScanned++

            val items = result.galleryInfoList ?: emptyList()""",
     """            pagesScanned++
            audit?.log(
                "list_page",
                "ruleId" to rule.id,
                "url" to url,
                "items" to (result.galleryInfoList?.size ?: 0),
                "gids" to (result.galleryInfoList ?: emptyList()).map { it.gid },
                "backfill" to true,
            )

            val items = result.galleryInfoList ?: emptyList()"""),
], "SubscriptionBackfillService")

# ---------- application.yml ----------
patch(BASE + "src/main/resources/application.yml", [
    ("""anotherviewer:
  data-dir: ${ANOTHERVIEWER_DATA_DIR:./data}
  download:""",
     """anotherviewer:
  data-dir: ${ANOTHERVIEWER_DATA_DIR:./data}
  # 抓取节奏（2026-12-12）：让爬虫接近真人浏览速率以降低 EH 风控概率。
  # 每次 EH 页面请求（列表/详情/预览页）之间至少 page-interval + 随机
  # page-jitter；每个下载画廊开始之间至少 gallery-interval + gallery-jitter。
  # 抓取流水按天落 data-dir/logs/crawl-audit-*.jsonl，供事后 review。
  crawler:
    page-interval-ms: 5000
    page-jitter-ms: 4000
    gallery-interval-ms: 60000
    gallery-jitter-ms: 15000
    audit-enabled: true
    # audit-dir 缺省 = ${anotherviewer.data-dir}/logs，显式覆盖示例：
    # audit-dir: /srv/anotherviewer/data/logs
  download:"""),
], "application.yml")
