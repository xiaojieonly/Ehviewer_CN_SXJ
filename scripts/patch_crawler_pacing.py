#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Wire EhTrafficGovernor + CrawlAuditLogger into web services (LF/CRLF safe)."""
import io, re, sys

ROOT = "C:/Users/dev/Desktop/AnotherViewer/anotherviewer-web/src/main/java/com/hippo/anotherviewer/web/"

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
        if old not in text:
            print(f"FAIL {label}: snippet not found:\n---\n{old[:300]}\n---")
            sys.exit(1)
        if text.count(old) != 1:
            print(f"FAIL {label}: snippet appears {text.count(old)}x:\n---\n{old[:200]}")
            sys.exit(1)
        text = text.replace(old, new)
    save(path, text, crlf)
    print(f"OK {label}")

# ---------- GalleryLookupService ----------
p = ROOT + "service/GalleryLookupService.kt"
patch(p, [
    ("    private val availability: EhAvailabilityService,\n) {\n",
     "    private val availability: EhAvailabilityService,\n"
     "    /** EH 抓取速率总闸（真实用户节奏）：详情/预览/页请求全部经此放行。 */\n"
     "    private val governor: com.hippo.anotherviewer.web.crawler.EhTrafficGovernor? = null,\n) {\n"),
    # fast path page URL
    ("            val pageUrl = previewSet.getPageUrlAt(page - 1)\n"
     "            val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)\n",
     "            val pageUrl = previewSet.getPageUrlAt(page - 1)\n"
     "            pace(\"page\", gid)\n"
     "            val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)\n"),
    # paged detail branch
    ("        val pagedUrl = SiteUrl.getGalleryDetailUrl(gid, token) + \"?p=\" + detailPageIndex\n"
     "        val paged = SiteEngine.getPreviewSet(null, client, pagedUrl)\n",
     "        val pagedUrl = SiteUrl.getGalleryDetailUrl(gid, token) + \"?p=\" + detailPageIndex\n"
     "        pace(\"preview\", gid)\n"
     "        val paged = SiteEngine.getPreviewSet(null, client, pagedUrl)\n"),
    # paged page URL
    ("        val pageUrl = pagedSet.getPageUrlAt(idx)\n"
     "        val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)\n",
     "        val pageUrl = pagedSet.getPageUrlAt(idx)\n"
     "        pace(\"page\", gid)\n"
     "        val result = SiteEngine.getGalleryPage(null, client, pageUrl, gid, token)\n"),
    # getDetailCached
    ("        if (token.isNullOrBlank()) return null\n"
     "        return try {\n"
     "            val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))\n"
     "            detailCache.put(gid, detail)\n",
     "        if (token.isNullOrBlank()) return null\n"
     "        return try {\n"
     "            pace(\"detail\", gid)\n"
     "            val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))\n"
     "            detailCache.put(gid, detail)\n"),
    # fetchDetailFresh
    ("            val url = SiteUrl.getGalleryDetailUrl(gid, token, 0, allComments)\n"
     "            val detail = SiteEngine.getGalleryDetail(null, client, url)\n",
     "            val url = SiteUrl.getGalleryDetailUrl(gid, token, 0, allComments)\n"
     "            pace(\"detail\", gid)\n"
     "            val detail = SiteEngine.getGalleryDetail(null, client, url)\n"),
    # detail() cache miss
    ("        val cached = detailCache.getIfPresent(gid)\n"
     "        if (cached != null) return cached\n"
     "        val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))\n",
     "        val cached = detailCache.getIfPresent(gid)\n"
     "        if (cached != null) return cached\n"
     "        pace(\"detail\", gid)\n"
     "        val detail = SiteEngine.getGalleryDetail(null, client, SiteUrl.getGalleryDetailUrl(gid, token))\n"),
    # helper before class closing brace (last occurrence of "\n}\n" at file end)
    ("    fun bestEffortDetail(gid: Long, token: String): GalleryDetail? =\n"
     "        try {\n"
     "            detail(gid, token)\n"
     "        } catch (e: Exception) {\n"
     "            null\n"
     "        }\n}\n",
     "    fun bestEffortDetail(gid: Long, token: String): GalleryDetail? =\n"
     "        try {\n"
     "            detail(gid, token)\n"
     "        } catch (e: Exception) {\n"
     "            null\n"
     "        }\n\n"
     "    /** 经速率总闸放行一次 EH 页面请求；等待被中断时中止本次抓取。 */\n"
     "    private fun pace(kind: String, gid: Long) {\n"
     "        val gate = governor ?: return\n"
     "        if (!gate.acquirePage(kind, gid)) throw InterruptedException(\"crawl pacing interrupted\")\n"
     "    }\n}\n"),
], "GalleryLookupService")
