package com.hippo.anotherviewer.web.crawler

import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path

/** 原始 HTML 归档：站点 HTML 落盘 + 审计事件；非站点/非 HTML/空 body 不落盘。 */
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

    @Test
    fun `empty body writes no capture file and passes the response through`() {
        val audit = CrawlAuditLogger(true, auditDir.toString())
        try {
            val archive = CrawlRawArchive(true, rawDir.toString(), audit)
            val (request, response) = responseFor("https://e-hentai.org/g/147999/abc/", "")
            val returned = archive.capture(request, response)

            // 透传语义：返回同一响应实例，body 仍可被下游正常消费。
            assertSame(response, returned)
            assertEquals("", returned.body!!.string())

            // 不落盘、不建审计事件（没有文件可指）。
            assertEquals(0, Files.walk(rawDir).filter { Files.isRegularFile(it) }.count().toInt())
            val auditText = audit.currentFile()?.takeIf { Files.exists(it) }?.let { Files.readString(it) } ?: ""
            assertFalse(auditText.contains("raw_page"))
        } finally {
            audit.close()
        }
    }

    @Test
    fun `whitespace-only body writes no capture file`() {
        val archive = CrawlRawArchive(true, rawDir.toString(), null)
        val (request, response) = responseFor("https://e-hentai.org/g/4390662/abc/", "  \n\t\r\n ")
        archive.capture(request, response)
        assertEquals(0, Files.walk(rawDir).filter { Files.isRegularFile(it) }.count().toInt())
    }

    @Test
    fun `non-empty body is archived and response body remains readable`() {
        val archive = CrawlRawArchive(true, rawDir.toString(), null)
        val (request, response) = responseFor("https://e-hentai.org/g/4390662/abc/", "<html>x</html>")
        val returned = archive.capture(request, response)

        // peek 落盘不消费 body：下游仍读到完整内容。
        assertSame(response, returned)
        assertEquals("<html>x</html>", returned.body!!.string())

        val files = Files.walk(rawDir).filter { Files.isRegularFile(it) }.toList()
        assertEquals(1, files.size)
        assertTrue(files[0].fileName.toString().contains("-detail-4390662.html"))
    }

    @Test
    fun `interceptor skips empty html body end to end and archives non-empty`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("").addHeader("Content-Type", "text/html; charset=UTF-8"))
            server.enqueue(MockResponse().setBody("<html>ok</html>").addHeader("Content-Type", "text/html; charset=UTF-8"))

            val archive = CrawlRawArchive(true, rawDir.toString(), null)
            val client = OkHttpClient.Builder()
                // 归档只认 e-hentai/exhentai 域名：把域名指到本机 MockWebServer。
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname == "e-hentai.org") listOf(InetAddress.getByName("127.0.0.1"))
                        else Dns.SYSTEM.lookup(hostname)
                })
                .addInterceptor(CrawlRawCaptureInterceptor(archive))
                .build()

            // 第一次请求：空 body → 不落盘，响应照常透传给调用方。
            val emptyRequest = Request.Builder().url("http://e-hentai.org:${server.port}/g/147999/abc/").build()
            client.newCall(emptyRequest).execute().use { resp ->
                assertEquals("", resp.body!!.string())
            }
            assertEquals(0, Files.walk(rawDir).filter { Files.isRegularFile(it) }.count().toInt())

            // 第二次请求：非空 body → 正常落盘且内容一致。
            val okRequest = Request.Builder().url("http://e-hentai.org:${server.port}/g/4390662/abc/").build()
            client.newCall(okRequest).execute().use { resp ->
                assertEquals("<html>ok</html>", resp.body!!.string())
            }
            val files = Files.walk(rawDir).filter { Files.isRegularFile(it) }.toList()
            assertEquals(1, files.size)
            assertTrue(files[0].fileName.toString().contains("-detail-4390662.html"))
            assertEquals("<html>ok</html>", Files.readString(files[0]))
        } finally {
            server.shutdown()
        }
    }
}
