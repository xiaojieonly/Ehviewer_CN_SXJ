package com.hippo.anotherviewer.web.processing.providers

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hippo.anotherviewer.web.processing.ProcessingOptions
import com.hippo.anotherviewer.web.processing.ProcessingType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

class GenericExternalImageProcessorTest {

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
    fun `multipart upload sends image and fields and returns raw bytes`() = runBlocking {
        server.enqueue(binaryResponse(OUTPUT_BYTES))
        val input = tempImage()
        val properties = externalProvider(
            id = "ext-multipart",
            baseUrl = server.url("/upscale").toString(),
            capabilities = listOf(ProcessingType.DENOISE_UPSCALE),
        ).also { provider ->
            provider.request.method = "POST"
            provider.request.encoding = "multipart"
            provider.request.imageField = "image"
            provider.request.scaleField = "scale"
            provider.request.noiseField = "noise"
            provider.request.fields["model"] = "realesrgan-x4plus"
            provider.request.headers["X-Api-Key"] = "secret"
        }
        val processor = GenericExternalImageProcessor(properties, OkHttpClient())
        assertTrue(processor.isAvailable())

        val output = processor.process(input, ProcessingOptions(type = ProcessingType.DENOISE_UPSCALE))
        try {
            assertArrayEquals(OUTPUT_BYTES, Files.readAllBytes(output))
            assertEquals("png", output.fileName.toString().substringAfterLast('.'))
        } finally {
            cleanup(input, output)
        }

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/upscale", request.path)
        assertEquals("secret", request.getHeader("X-Api-Key"))
        val contentType = request.getHeader("Content-Type")
        assertTrue(contentType != null && contentType.startsWith("multipart/form-data"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("name=\"image\"; filename=\"input.png\""), body)
        assertTrue(body.contains("Content-Type: image/png"), body)
        assertEquals("realesrgan-x4plus", multipartFormValue(body, "model"))
        assertEquals("2", multipartFormValue(body, "scale"))
        assertEquals("3", multipartFormValue(body, "noise"))
    }

    @Test
    fun `scale and noise fields follow the processing type mapping`() = runBlocking {
        val expectations = linkedMapOf(
            ProcessingType.UPSCALE_2X to ("2" to "0"),
            ProcessingType.UPSCALE_4X to ("4" to "0"),
            ProcessingType.DENOISE to (null to "3"),
            ProcessingType.DENOISE_UPSCALE to ("2" to "3"),
            ProcessingType.REMOVE_BG to (null to null),
        )
        val properties = externalProvider(
            id = "ext-mapping",
            baseUrl = server.url("/mapping").toString(),
            capabilities = expectations.keys.toList(),
        ).also { provider ->
            provider.request.scaleField = "scale"
            provider.request.noiseField = "noise"
        }
        val processor = GenericExternalImageProcessor(properties, OkHttpClient())

        expectations.forEach { (type, expected) ->
            server.enqueue(binaryResponse(OUTPUT_BYTES))
            val input = tempImage()
            val output = processor.process(input, ProcessingOptions(type = type))
            try {
                assertArrayEquals(OUTPUT_BYTES, Files.readAllBytes(output))
            } finally {
                cleanup(input, output)
            }
            val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertEquals(expected.first, multipartFormValue(body, "scale"), "scale for $type")
            assertEquals(expected.second, multipartFormValue(body, "noise"), "noise for $type")
        }
    }

    @Test
    fun `base64-json request embeds image and decodes json-base64 response`() = runBlocking {
        val encodedOutput = Base64.getEncoder().encodeToString(OUTPUT_BYTES)
        server.enqueue(
            jsonResponse("""{"result":{"image":"data:image/png;base64,$encodedOutput"}}"""),
        )
        val properties = externalProvider(
            id = "ext-json",
            baseUrl = server.url("/infer").toString(),
            capabilities = listOf(ProcessingType.UPSCALE_4X),
        ).also { provider ->
            provider.request.encoding = "base64-json"
            provider.request.imageField = "image"
            provider.request.scaleField = "scale"
            provider.request.noiseField = "noise"
            provider.request.fields["model"] = "realesrgan"
            provider.request.fields["format"] = "png"
            provider.request.response = "json-base64"
            provider.request.responsePath = "result.image"
            provider.request.headers["Authorization"] = "Bearer token"
        }
        val processor = GenericExternalImageProcessor(properties, OkHttpClient())
        val input = tempImage()

        val output = processor.process(input, ProcessingOptions(type = ProcessingType.UPSCALE_4X))
        try {
            assertArrayEquals(OUTPUT_BYTES, Files.readAllBytes(output))
        } finally {
            cleanup(input, output)
        }

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/infer", request.path)
        assertEquals("Bearer token", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        val json = jacksonObjectMapper().readTree(request.body.readUtf8())
        assertEquals(Base64.getEncoder().encodeToString(PNG_BYTES), json["image"].asText())
        assertEquals("realesrgan", json["model"].asText())
        assertEquals("png", json["format"].asText())
        assertTrue(json["scale"].isNumber)
        assertEquals(4, json["scale"].asInt())
        assertTrue(json["noise"].isNumber)
        assertEquals(0, json["noise"].asInt())
    }

    @Test
    fun `json-url response resolves relative url and follows 302`() = runBlocking {
        server.enqueue(jsonResponse("""{"data":{"url":"files/result.png"}}"""))
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "/final/result.png"),
        )
        server.enqueue(binaryResponse(OUTPUT_BYTES))
        val properties = externalProvider(
            id = "ext-url",
            baseUrl = server.url("/api/jobs").toString(),
        ).also { provider ->
            provider.request.response = "json-url"
            provider.request.responsePath = "data.url"
            provider.request.headers["X-Token"] = "abc"
        }
        // 显式传入禁止重定向的 client，验证 processor 自己强制跟随 302。
        val redirectsOff = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val processor = GenericExternalImageProcessor(properties, redirectsOff)
        val input = tempImage()

        val output = processor.process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X))
        try {
            assertArrayEquals(OUTPUT_BYTES, Files.readAllBytes(output))
        } finally {
            cleanup(input, output)
        }

        val submission = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/jobs", submission.path)
        assertEquals("abc", submission.getHeader("X-Token"))
        val relativeDownload = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/files/result.png", relativeDownload.path)
        assertEquals("abc", relativeDownload.getHeader("X-Token"))
        val redirected = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/final/result.png", redirected.path)
    }

    @Test
    fun `non 2xx responses throw and report the error`() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("upstream busy"))
        var recorded: String? = null
        val properties = externalProvider(id = "ext-fail", baseUrl = server.url("/fail").toString())
        val processor = GenericExternalImageProcessor(
            properties,
            OkHttpClient(),
            onError = { message -> recorded = message },
        )
        val input = tempImage()
        try {
            val failure = assertThrows(ExternalProviderException::class.java) {
                runBlocking { processor.process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X)) }
            }
            assertTrue(failure.message!!.contains("HTTP 503"), failure.message)
            assertTrue(failure.message!!.contains("upstream busy"), failure.message)
            assertTrue(recorded != null && recorded!!.contains("HTTP 503"), recorded)
        } finally {
            cleanup(input)
        }
    }

    @Test
    fun `malformed json and empty bodies are surfaced as errors`() {
        val jsonProperties = externalProvider(id = "ext-malformed", baseUrl = server.url("/json").toString()).also {
            it.request.response = "json-base64"
            it.request.responsePath = "data.image"
        }
        server.enqueue(jsonResponse("not-json"))
        val input = tempImage()
        try {
            val malformed = assertThrows(ExternalProviderException::class.java) {
                runBlocking {
                    GenericExternalImageProcessor(jsonProperties, OkHttpClient())
                        .process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X))
                }
            }
            assertTrue(malformed.message!!.contains("malformed JSON"), malformed.message)

            server.enqueue(MockResponse().setResponseCode(200))
            val empty = assertThrows(ExternalProviderException::class.java) {
                runBlocking {
                    GenericExternalImageProcessor(
                        externalProvider(id = "ext-empty", baseUrl = server.url("/empty").toString()),
                        OkHttpClient(),
                    ).process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X))
                }
            }
            assertTrue(empty.message!!.contains("empty result"), empty.message)
        } finally {
            cleanup(input)
        }
    }

    @Test
    fun `request timeout aborts slow upstreams`() {
        server.enqueue(binaryResponse(OUTPUT_BYTES).setBodyDelay(2, TimeUnit.SECONDS))
        val properties = externalProvider(id = "ext-slow", baseUrl = server.url("/slow").toString()).also {
            it.request.timeoutMs = 150
        }
        val input = tempImage()
        try {
            val failure = assertThrows(ExternalProviderException::class.java) {
                runBlocking {
                    GenericExternalImageProcessor(properties, OkHttpClient())
                        .process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X))
                }
            }
            assertTrue(failure.message!!.contains("timeout"), failure.message)
        } finally {
            cleanup(input)
        }
    }

    @Test
    fun `misconfiguration and unsupported capabilities fail without network`() {
        val misconfigured = externalProvider(id = "ext-broken", baseUrl = "")
        val brokenProcessor = GenericExternalImageProcessor(misconfigured, OkHttpClient())
        assertFalse(brokenProcessor.isAvailable())
        val input = tempImage()
        try {
            val failure = assertThrows(ExternalProviderException::class.java) {
                runBlocking { brokenProcessor.process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X)) }
            }
            assertTrue(failure.message!!.contains("misconfigured"), failure.message)

            val unsupported = externalProvider(
                id = "ext-no-denoise",
                baseUrl = server.url("/no-denoise").toString(),
                capabilities = listOf(ProcessingType.UPSCALE_2X),
            )
            val unsupportedProcessor = GenericExternalImageProcessor(unsupported, OkHttpClient())
            assertTrue(unsupportedProcessor.isAvailable())
            val capabilityFailure = assertThrows(ExternalProviderException::class.java) {
                runBlocking { unsupportedProcessor.process(input, ProcessingOptions(type = ProcessingType.DENOISE)) }
            }
            assertTrue(capabilityFailure.message!!.contains("does not declare capability"), capabilityFailure.message)

            val formatFailure = assertThrows(ExternalProviderException::class.java) {
                runBlocking {
                    unsupportedProcessor.process(input, ProcessingOptions(type = ProcessingType.UPSCALE_2X, outputFormat = "gif"))
                }
            }
            assertTrue(formatFailure.message!!.contains("output format"), formatFailure.message)
        } finally {
            cleanup(input)
        }
        assertEquals(0, server.requestCount)
    }

    private fun jsonResponse(payload: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(payload)

    private fun binaryResponse(bytes: ByteArray): MockResponse = MockResponse()
        .setResponseCode(200)
        .setBody(Buffer().write(bytes))

    private fun cleanup(vararg paths: Path) {
        paths.forEach { path -> runCatching { Files.deleteIfExists(path) } }
    }
}
