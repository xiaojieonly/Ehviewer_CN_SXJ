package com.hippo.anotherviewer.web.processing.providers

import com.hippo.anotherviewer.web.processing.ProcessingType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

/**
 * 直接绑定 `anotherviewer.processing.providers` 配置（不启动 Spring 上下文）。
 *
 * 覆盖：kebab-case 键名、枚举/列表绑定、嵌套 request 对象、可选字段缺省值。
 */
class ProcessingProvidersPropertiesBindingTest {

    private fun bind(map: Map<String, String>): ProcessingProvidersProperties {
        val propertySource = MapConfigurationPropertySource(map)
        return Binder(propertySource)
            .bind("anotherviewer.processing", ProcessingProvidersProperties::class.java)
            .orElseGet { ProcessingProvidersProperties() }
    }

    @Test
    fun `binds kebab-case multipart provider with nested request config`() {
        val properties = bind(
            mapOf(
                "anotherviewer.processing.providers[0].id" to "waifu2x",
                "anotherviewer.processing.providers[0].kind" to "WAIFU2X",
                "anotherviewer.processing.providers[0].base-url" to "http://127.0.0.1:5000/api/upscale",
                "anotherviewer.processing.providers[0].capabilities[0]" to "UPSCALE_2X",
                "anotherviewer.processing.providers[0].capabilities[1]" to "UPSCALE_4X",
                "anotherviewer.processing.providers[0].priority" to "7",
                "anotherviewer.processing.providers[0].timeout-ms" to "1234",
                "anotherviewer.processing.providers[0].health-url" to "http://127.0.0.1:5000/health",
                "anotherviewer.processing.providers[0].request.method" to "PUT",
                "anotherviewer.processing.providers[0].request.encoding" to "multipart",
                "anotherviewer.processing.providers[0].request.image-field" to "file",
                "anotherviewer.processing.providers[0].request.scale-field" to "upscale",
                "anotherviewer.processing.providers[0].request.noise-field" to "denoise",
                "anotherviewer.processing.providers[0].request.fields.format" to "png",
                "anotherviewer.processing.providers[0].request.headers.authorization" to "Bearer token",
                "anotherviewer.processing.providers[0].request.response" to "json-base64",
                "anotherviewer.processing.providers[0].request.response-path" to "data.image"
            )
        )

        assertEquals(1, properties.providers.size)
        val provider = properties.providers[0]
        assertEquals("waifu2x", provider.id)
        assertEquals(ProviderKind.WAIFU2X, provider.kind)
        assertEquals("http://127.0.0.1:5000/api/upscale", provider.baseUrl)
        assertEquals(listOf(ProcessingType.UPSCALE_2X, ProcessingType.UPSCALE_4X), provider.capabilities)
        assertEquals(7, provider.priority)
        assertEquals(1234L, provider.timeoutMs)
        assertEquals("http://127.0.0.1:5000/health", provider.healthUrl)
        assertEquals("PUT", provider.request.method)
        assertEquals("multipart", provider.request.encoding)
        assertEquals("file", provider.request.imageField)
        assertEquals("upscale", provider.request.scaleField)
        assertEquals("denoise", provider.request.noiseField)
        assertEquals(mapOf("format" to "png"), provider.request.fields)
        assertEquals(mapOf("authorization" to "Bearer token"), provider.request.headers)
        assertEquals("json-base64", provider.request.response)
        assertEquals("data.image", provider.request.responsePath)
    }

    @Test
    fun `binds base64 json provider with json url response`() {
        val properties = bind(
            mapOf(
                "anotherviewer.processing.providers[0].id" to "rembg",
                "anotherviewer.processing.providers[0].kind" to "GENERIC_JSON",
                "anotherviewer.processing.providers[0].base-url" to "http://127.0.0.1:7000/api/remove",
                "anotherviewer.processing.providers[0].capabilities[0]" to "REMOVE_BG",
                "anotherviewer.processing.providers[0].priority" to "20",
                "anotherviewer.processing.providers[0].request.encoding" to "base64-json",
                "anotherviewer.processing.providers[0].request.image-field" to "image",
                "anotherviewer.processing.providers[0].request.fields.model" to "u2net",
                "anotherviewer.processing.providers[0].request.response" to "json-url",
                "anotherviewer.processing.providers[0].request.response-path" to "data.url"
            )
        )

        val provider = properties.providers.single()
        assertEquals(ProviderKind.GENERIC_JSON, provider.kind)
        assertEquals(listOf(ProcessingType.REMOVE_BG), provider.capabilities)
        assertEquals("base64-json", provider.request.encoding)
        assertEquals("json-url", provider.request.response)
        assertEquals("u2net", provider.request.fields["model"])
        assertEquals(20, provider.priority)
    }

    @Test
    fun `minimal provider entry gets documented defaults`() {
        val properties = bind(
            mapOf(
                "anotherviewer.processing.providers[0].id" to "minimal",
                "anotherviewer.processing.providers[0].kind" to "WAIFU2X",
                "anotherviewer.processing.providers[0].base-url" to "http://127.0.0.1:9000/process",
                "anotherviewer.processing.providers[0].capabilities[0]" to "DENOISE"
            )
        )

        val provider = properties.providers.single()
        assertEquals("minimal", provider.id)
        assertEquals(100, provider.priority)
        assertEquals(120_000L, provider.timeoutMs)
        assertNull(provider.healthUrl)
        assertEquals("POST", provider.request.method)
        assertEquals("multipart", provider.request.encoding)
        assertEquals("file", provider.request.imageField)
        assertNull(provider.request.scaleField)
        assertNull(provider.request.noiseField)
        assertEquals("bytes", provider.request.response)
        assertEquals("image", provider.request.responsePath)
        assertEquals(0L, provider.request.timeoutMs)
        assertTrue(provider.request.fields.isEmpty())
        assertTrue(provider.request.headers.isEmpty())
    }

    @Test
    fun `binds an empty provider list by default`() {
        val properties = bind(emptyMap())

        assertTrue(properties.providers.isEmpty())
    }
}
