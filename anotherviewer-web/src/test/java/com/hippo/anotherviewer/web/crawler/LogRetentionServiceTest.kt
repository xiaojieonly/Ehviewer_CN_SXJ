package com.hippo.anotherviewer.web.crawler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/** 日志保留清理：只删超过 90 天的按天命名产物，最近数据与非日期命名文件不受影响。 */
class LogRetentionServiceTest {

    @TempDir
    lateinit var auditDir: Path

    @TempDir
    lateinit var rawDir: Path

    private fun touch(path: Path, text: String = "x") {
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    @Test
    fun `deletes only expired dated audit files and raw dirs`() {
        val today = LocalDate.now()
        val expired = today.minusDays(91).toString()
        val recent = today.minusDays(10).toString()

        touch(auditDir.resolve("crawl-audit-$expired.jsonl"))
        touch(auditDir.resolve("crawl-audit-$recent.jsonl"))
        // 非审计文件（如应用日志）即便日期很老也不能被本类删除。
        touch(auditDir.resolve("server-$expired.log"))
        touch(rawDir.resolve(expired).resolve("1700000000000-list-0.html"))
        touch(rawDir.resolve(recent).resolve("1700000000001-detail-5.html"))
        touch(rawDir.resolve("not-a-date").resolve("keep.html"))

        LogRetentionService(90, auditDir.toString(), rawDir.toString()).purge()

        assertFalse(Files.exists(auditDir.resolve("crawl-audit-$expired.jsonl")))
        assertTrue(Files.exists(auditDir.resolve("crawl-audit-$recent.jsonl")))
        assertTrue(Files.exists(auditDir.resolve("server-$expired.log")))
        assertFalse(Files.exists(rawDir.resolve(expired)))
        assertTrue(Files.exists(rawDir.resolve(recent).resolve("1700000000001-detail-5.html")))
        assertTrue(Files.exists(rawDir.resolve("not-a-date").resolve("keep.html")))
    }

    @Test
    fun `retains everything exactly at the retention boundary and newer`() {
        val today = LocalDate.now()
        val boundary = today.minusDays(90).toString()
        val recent = today.toString()
        touch(auditDir.resolve("crawl-audit-$boundary.jsonl"))
        touch(auditDir.resolve("crawl-audit-$recent.jsonl"))
        touch(rawDir.resolve(boundary).resolve("a-list-0.html"))
        touch(rawDir.resolve(recent).resolve("b-detail-1.html"))

        LogRetentionService(90, auditDir.toString(), rawDir.toString()).purge()

        assertTrue(Files.exists(auditDir.resolve("crawl-audit-$boundary.jsonl")))
        assertTrue(Files.exists(auditDir.resolve("crawl-audit-$recent.jsonl")))
        assertTrue(Files.exists(rawDir.resolve(boundary).resolve("a-list-0.html")))
        assertTrue(Files.exists(rawDir.resolve(recent).resolve("b-detail-1.html")))
    }

    @Test
    fun `missing directories are tolerated`() {
        LogRetentionService(90, auditDir.resolve("missing").toString(), rawDir.resolve("missing").toString()).purge()
    }
}
