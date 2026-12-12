package com.hippo.anotherviewer.web.processing.providers

import com.hippo.anotherviewer.web.processing.ImageProcessor
import com.hippo.anotherviewer.web.processing.ProcessingOptions
import com.hippo.anotherviewer.web.processing.ProcessingType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ProcessingProviderRegistryTest {

    private lateinit var server: MockWebServer

    @BeforeEach
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun `processors keeps builtins first and external providers by ascending priority`() {
        val builtIns: List<ImageProcessor> = listOf(
            StubProcessor("builtin-a", setOf(ProcessingType.UPSCALE_2X)),
            StubProcessor("builtin-b", setOf(ProcessingType.REMOVE_BG)),
        )
        val registry = registry(
            builtIns,
            listOf(
                externalProvider("ext-high", server.url("/high").toString(), listOf(ProcessingType.UPSCALE_2X), priority = 30),
                externalProvider("ext-low", server.url("/low").toString(), listOf(ProcessingType.UPSCALE_2X), priority = 10),
                externalProvider("ext-mid", server.url("/mid").toString(), listOf(ProcessingType.DENOISE), priority = 20),
            ),
        )

        assertEquals(
            listOf("builtin-a", "builtin-b", "ext-low", "ext-mid", "ext-high"),
            registry.processors().map { it.id },
        )
        assertEquals(
            listOf("builtin-a", "ext-low", "ext-high"),
            registry.processors().filter { ProcessingType.UPSCALE_2X in it.capabilities }.map { it.id },
        )
    }

    @Test
    fun `invalid duplicate and blank providers are skipped but invalid ones surface in infos`() {
        val builtIns: List<ImageProcessor> = listOf(StubProcessor("builtin-a"))
        val registry = registry(
            builtIns,
            listOf(
                externalProvider("", server.url("/blank").toString()),
                externalProvider("ext-invalid", ""),
                externalProvider("builtin-a", server.url("/duplicate").toString()),
                externalProvider("ext-ok", server.url("/ok").toString(), priority = 5),
            ),
        )

        assertEquals(listOf("builtin-a", "ext-ok"), registry.processors().map { it.id })

        val infos = registry.infos()
        assertEquals(listOf("builtin-a", "ext-invalid", "ext-ok"), infos.map { it.id })
        val builtin = infos.first { it.id == "builtin-a" }
        assertEquals("builtin", builtin.kind)
        assertEquals(0, builtin.priority)
        assertEquals("", builtin.baseUrl)
        assertTrue(builtin.available)
        assertNull(builtin.lastError)
        assertEquals(listOf("UPSCALE_2X"), builtin.capabilities)

        val invalid = infos.first { it.id == "ext-invalid" }
        assertEquals("GENERIC_JSON", invalid.kind)
        assertFalse(invalid.available)
        assertTrue(invalid.lastError!!.contains("baseUrl"), invalid.lastError)

        val ok = infos.first { it.id == "ext-ok" }
        assertEquals(5, ok.priority)
        assertEquals(listOf("UPSCALE_2X"), ok.capabilities)
        assertTrue(ok.available)
        assertNull(ok.lastError)
    }

    @Test
    fun `probe uses relative health url and records failures in lastError`() {
        val provider = externalProvider(
            "ext-probe",
            server.url("/api/upscale").toString(),
            healthUrl = "health",
        ).also { it.request.headers["X-Probe"] = "yes" }
        val registry = registry(listOf(StubProcessor("builtin-a")), listOf(provider))

        server.enqueue(MockResponse().setResponseCode(200))
        val healthy = registry.probe("ext-probe")
        assertTrue(healthy.ok)
        assertEquals(200, healthy.statusCode ?: -1)
        assertTrue(healthy.latencyMs >= 0)
        val healthRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/health", healthRequest.path)
        assertEquals("yes", healthRequest.getHeader("X-Probe"))
        assertNull(registry.infos().first { it.id == "ext-probe" }.lastError)

        server.enqueue(MockResponse().setResponseCode(503).setBody("upstream unavailable"))
        val failed = registry.probe("ext-probe")
        assertFalse(failed.ok)
        assertEquals(503, failed.statusCode ?: -1)
        assertTrue(failed.message!!.contains("HTTP 503"), failed.message)
        assertEquals(failed.message, registry.infos().first { it.id == "ext-probe" }.lastError)

        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(registry.probe("ext-probe").ok)
        assertNull(registry.infos().first { it.id == "ext-probe" }.lastError)
    }

    @Test
    fun `probe falls back to base url root and handles unknown and builtin ids`() {
        val registry = registry(
            listOf(StubProcessor("builtin-a"), StubProcessor("builtin-down", available = false)),
            listOf(externalProvider("ext-root", server.url("/deep/path").toString())),
        )

        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(registry.probe("ext-root").ok)
        assertEquals("/", server.takeRequest(5, TimeUnit.SECONDS)!!.path)

        val unknown = registry.probe("does-not-exist")
        assertFalse(unknown.ok)
        assertTrue(unknown.message!!.contains("unknown provider id"), unknown.message)

        val builtin = registry.probe("builtin-a")
        assertTrue(builtin.ok)
        assertEquals(0, builtin.latencyMs)

        assertFalse(registry.probe("builtin-down").ok)
    }

    @Test
    fun `probe reports misconfigured providers without a network call`() {
        val registry = registry(
            emptyList(),
            listOf(externalProvider("ext-bad", "").also { it.request.encoding = "nonsense" }),
        )
        val probe = registry.probe("ext-bad")
        assertFalse(probe.ok)
        assertTrue(probe.message!!.contains("baseUrl"), probe.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `process failures are recorded as lastError`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val registry = registry(
            emptyList(),
            listOf(externalProvider("ext-failing", server.url("/fail").toString())),
        )
        val input = tempImage()
        try {
            assertThrows(ExternalProviderException::class.java) {
                runBlocking {
                    registry.processors().first { it.id == "ext-failing" }
                        .process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X))
                }
            }
            val info = registry.infos().first { it.id == "ext-failing" }
            assertTrue(info.lastError != null && info.lastError!!.contains("HTTP 500"), info.lastError)
            assertTrue(info.available)
        } finally {
            Files.deleteIfExists(input)
        }
    }

    private fun registry(
        builtIns: List<ImageProcessor>,
        providers: List<ExternalProviderProperties>,
    ): ProcessingProviderRegistry {
        val properties = ProcessingProvidersProperties()
        properties.providers = providers.toMutableList()
        return ProcessingProviderRegistry(builtIns, properties, OkHttpClient())
    }
}
