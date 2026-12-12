package com.hippo.anotherviewer.web.crawler

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 真实用户速率总闸 + 抓取审计流水的单元测试（2026-12-12）。
 *
 * 时间断言留足容差（>= interval*0.8），避免慢 CI 上的抖动；核心是证明
 * 「第二次请求被压到间隔之后」「画廊级同理」「审计行可解析」。
 */
class EhTrafficGovernorTest {

    @TempDir
    lateinit var tempDir: Path

    private fun logger(enabled: Boolean = true): CrawlAuditLogger =
        CrawlAuditLogger(enabled = enabled, auditDir = tempDir.toString())

    @Test
    fun `页面请求按最小间隔放行`() {
        val audit = logger()
        val governor = EhTrafficGovernor(
            pageIntervalMs = 120,
            pageJitterMs = 0,
            galleryIntervalMs = 1000,
            galleryJitterMs = 0,
            audit = audit,
        )

        val t0 = System.currentTimeMillis()
        assertTrue(governor.acquirePage("detail", gid = 1))
        assertTrue(governor.acquirePage("page", gid = 1))
        val elapsed = System.currentTimeMillis() - t0

        assertTrue(elapsed >= 100, "页面间隔应 >=120ms，实测 ${elapsed}ms")
    }

    @Test
    fun `画廊开始按最小间隔放行`() {
        val governor = EhTrafficGovernor(
            pageIntervalMs = 10,
            pageJitterMs = 0,
            galleryIntervalMs = 150,
            galleryJitterMs = 0,
            audit = logger(),
        )

        val t0 = System.currentTimeMillis()
        assertTrue(governor.acquireGallery(100))
        assertTrue(governor.acquireGallery(200))
        val elapsed = System.currentTimeMillis() - t0

        assertTrue(elapsed >= 120, "画廊间隔应 >=150ms，实测 ${elapsed}ms")
    }

    @Test
    fun `审计流水按天写 JSONL 且可解析`() {
        val audit = logger()
        val governor = EhTrafficGovernor(
            pageIntervalMs = 1,
            pageJitterMs = 0,
            galleryIntervalMs = 1,
            galleryJitterMs = 0,
            audit = audit,
        )

        governor.acquirePage("detail", gid = 42, url = "https://e-hentai.org/g/42/token/")

        val file = audit.currentFile()
        assertNotNull(file)
        assertTrue(Files.exists(file), "审计文件应存在")
        val lines = Files.readAllLines(file).filter { it.isNotBlank() }
        assertEquals(1, lines.size)
        val row = jacksonObjectMapper().readValue(lines[0], Map::class.java)
        assertEquals("page_request", row["event"])
        assertEquals(42, (row["gid"] as Number).toInt())
        assertEquals("detail", row["kind"])
        assertNotNull(row["ts"])
    }

    @Test
    fun `图片请求固定间隔放行`() {
        val governor = EhTrafficGovernor(
            pageIntervalMs = 1,
            pageJitterMs = 0,
            galleryIntervalMs = 1,
            galleryJitterMs = 0,
            imageIntervalMs = 150,
            audit = logger(),
        )

        val t0 = System.currentTimeMillis()
        assertTrue(governor.acquireImage(42, "https://ehgt.org/x.jpg"))
        assertTrue(governor.acquireImage(42, "https://ehgt.org/y.jpg"))
        val elapsed = System.currentTimeMillis() - t0

        assertTrue(elapsed >= 120, "图片间隔应 >=150ms，实测 ${elapsed}ms")
        assertEquals(150L, governor.imageInterval())
    }

    @Test
    fun `关闭审计开关时不写文件`() {
        val audit = logger(enabled = false)
        val governor = EhTrafficGovernor(
            pageIntervalMs = 1,
            pageJitterMs = 0,
            galleryIntervalMs = 1,
            galleryJitterMs = 0,
            audit = audit,
        )

        governor.acquirePage("detail", gid = 7)
        assertFalse(Files.exists(audit.currentFile() ?: tempDir.resolve("crawl-audit-x.jsonl")))
    }
}
