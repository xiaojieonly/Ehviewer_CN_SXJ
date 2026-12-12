package com.hippo.anotherviewer.web.crawler

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** 原始 HTML 归档：站点 HTML 落盘 + 审计事件；非站点/非 HTML 不落盘。 */
class CrawlRawArchiveTest {

    @TempDir
    lateinit var rawDir: Path

    @TempDir
    lateinit var auditDir: Path

    private fun responseFor(url: String, body: String, contentType: String = "text/html; charset=UTF-8"): Pair<Request, Response> {
        val request = Request.Builder().url(url).get().build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()
        return request to response
    }

    @Test
    fun `captures site html into dated file and audits it`() {
        val audit = CrawlAuditLogger(true, auditDir.toString())
        try {
            val archive = CrawlRawArchive(true, rawDir.toString(), audit)
            val (request, response) = responseFor("https://e-hentai.org/g/123/abc/", "<html>detail</html>")
            archive.capture(request, response)

            val files = Files.walk(rawDir).filter { Files.isRegularFile(it) }.toList()
            assertEquals(1, files.size)
            assertTrue(files[0].fileName.toString().contains("-detail-123.html"))
            assertEquals("<html>detail</html>", Files.readString(files[0]))

            val auditText = Files.readString(audit.currentFile()!!)
            assertTrue(auditText.contains("\"event\":\"raw_page\""))
            assertTrue(auditText.contains("\"gid\":\"123\""))
        } finally {
            audit.close()
        }
    }

    @Test
    fun `ignores non-site hosts and non-html bodies`() {
        val archive = CrawlRawArchive(true, rawDir.toString(), null)
        val (r1, s1) = responseFor("https://example.com/g/1/a/", "<html>x</html>")
        archive.capture(r1, s1)
        val (r2, s2) = responseFor("https://e-hentai.org/api.php", "{}", "application/json")
        archive.capture(r2, s2)
        val (r3, s3) = responseFor("https://e-hentai.org/s/hash/9-1", "<html>page</html>")
        archive.capture(r3, s3)

        val files = Files.walk(rawDir).filter { Files.isRegularFile(it) }.toList()
        assertEquals(1, files.size)
        assertTrue(files[0].fileName.toString().contains("-page-9.html"))
    }

    @Test
    fun `disabled archive writes nothing`() {
        val archive = CrawlRawArchive(false, rawDir.toString(), null)
        val (request, response) = responseFor("https://e-hentai.org/g/1/a/", "<html>x</html>")
        archive.capture(request, response)
        assertEquals(0, Files.walk(rawDir).filter { Files.isRegularFile(it) }.count().toInt())
    }
}
