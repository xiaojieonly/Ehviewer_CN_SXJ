package com.hippo.anotherviewer.web.processing.providers

import com.hippo.anotherviewer.web.processing.ImageProcessor
import com.hippo.anotherviewer.web.processing.ProcessingOptions
import com.hippo.anotherviewer.web.processing.ProcessingType
import java.nio.file.Files
import java.nio.file.Path

internal val PNG_BYTES: ByteArray = byteArrayOf(
    0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
    0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
    0x00.toByte(), 0x01.toByte(), 0x02.toByte(), 0x03.toByte(),
    0x7F.toByte(), 0x40.toByte(), 0x55.toByte(), 0x66.toByte(),
)

internal val OUTPUT_BYTES: ByteArray = ByteArray(64) { index -> (index * 3 % 251).toByte() }

internal fun tempImage(bytes: ByteArray = PNG_BYTES, fileName: String = "input.png"): Path {
    val dir = Files.createTempDirectory("provider-test")
    dir.toFile().deleteOnExit()
    val file = dir.resolve(fileName)
    Files.write(file, bytes)
    file.toFile().deleteOnExit()
    return file
}

internal fun externalProvider(
    id: String,
    baseUrl: String,
    capabilities: List<ProcessingType> = listOf(ProcessingType.UPSCALE_2X),
    priority: Int = 100,
    timeoutMs: Long = 5_000,
    healthUrl: String? = null,
): ExternalProviderProperties = ExternalProviderProperties().also { provider ->
    provider.id = id
    provider.kind = ProviderKind.GENERIC_JSON
    provider.baseUrl = baseUrl
    provider.capabilities = capabilities.toMutableList()
    provider.priority = priority
    provider.timeoutMs = timeoutMs
    provider.healthUrl = healthUrl
    provider.request = ProviderRequestProperties()
}

/** 从 multipart 原始体里取普通字段值；找不到返回 null。 */
internal fun multipartFormValue(body: String, name: String): String? {
    val markerIndex = body.indexOf("name=\"$name\"")
    if (markerIndex < 0) return null
    val headerEnd = body.indexOf("\r\n\r\n", markerIndex)
    if (headerEnd < 0) return null
    val valueStart = headerEnd + 4
    val valueEnd = body.indexOf("\r\n", valueStart)
    if (valueEnd < 0) return null
    return body.substring(valueStart, valueEnd)
}

internal class StubProcessor(
    override val id: String,
    override val capabilities: Set<ProcessingType> = setOf(ProcessingType.UPSCALE_2X),
    private val available: Boolean = true,
) : ImageProcessor {
    override fun isAvailable(): Boolean = available

    override suspend fun process(input: Path, options: ProcessingOptions): Path = input
}
