package com.hippo.anotherviewer.web.processing.providers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hippo.anotherviewer.web.processing.ImageProcessor
import com.hippo.anotherviewer.web.processing.ProcessingOptions
import com.hippo.anotherviewer.web.processing.ProcessingType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 外部自部署图像应用适配器：把 [ImageProcessor] 的"读本地图 → 出本地图"契约翻译成一次 HTTP 调用。
 *
 * 协议形态由 [ExternalProviderProperties.request] 决定：
 * - 请求：`multipart`（文件字段 + 普通字段）或 `base64-json`（JSON 体内嵌标准 Base64 字符串）；
 * - 响应：原始 `bytes`、JSON 里的 `json-base64`（可带 `data:image/...;base64,` 前缀），
 *   或 JSON 里的 `json-url`（相对地址按请求 URL 解析，跟随 302 再下载）。
 *
 * 输出写到系统临时目录，返回的 [Path] 所有权归调用方（沿用 EntryPointProcessor 的清理契约）。
 * 任何网络/解析/HTTP 失败都抛 [ExternalProviderException]（RuntimeException），绝不吞错静默返回。
 */
class GenericExternalImageProcessor(
    private val properties: ExternalProviderProperties,
    okHttpClient: OkHttpClient,
    private val objectMapper: ObjectMapper = jacksonObjectMapper(),
    private val onError: ((String) -> Unit)? = null,
) : ImageProcessor {

    private val logger = LoggerFactory.getLogger(GenericExternalImageProcessor::class.java)

    /** 强制跟随重定向：json-url 形态通常返回 302 到实际结果地址。 */
    private val client: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    override val id: String = properties.id.trim()

    /** 同能力多 provider 的路由优先级（值小优先）；Registry 排序用，默认 100。 */
    val priority: Int = properties.priority

    override val capabilities: Set<ProcessingType> = properties.capabilities.toSet()

    /** 便宜判断：只做本地配置校验，绝不网络探测（探测由 Registry.probe 承担）。 */
    override fun isAvailable(): Boolean = externalProviderConfigError(properties) == null

    internal fun validationError(): String? = externalProviderConfigError(properties)

    override suspend fun process(input: Path, options: ProcessingOptions): Path = withContext(Dispatchers.IO) {
        try {
            processBlocking(input, options)
        } catch (failure: Exception) {
            val error = if (failure is ExternalProviderException) {
                failure
            } else {
                ExternalProviderException("provider '$id' failed on ${options.type}: ${failure.message}", failure)
            }
            recordError(error.message ?: "provider '$id' failed on ${options.type}")
            throw error
        }
    }

    private fun processBlocking(input: Path, options: ProcessingOptions): Path {
        validationError()?.let { problem ->
            throw ExternalProviderException("provider '$id' is misconfigured: $problem")
        }
        if (options.type !in capabilities) {
            throw ExternalProviderException("provider '$id' does not declare capability ${options.type}")
        }
        val outputFormat = normalizedOutputFormat(options)
        val requestUrl = properties.baseUrl.trim().toHttpUrlOrNull()
            ?: throw ExternalProviderException("provider '$id' has an invalid baseUrl '${properties.baseUrl}'")
        val imageBytes = try {
            Files.readAllBytes(input)
        } catch (failure: Exception) {
            throw ExternalProviderException("provider '$id' cannot read input image $input: ${failure.message}", failure)
        }
        if (imageBytes.isEmpty()) {
            throw ExternalProviderException("provider '$id' input image is empty: $input")
        }

        val timeoutMs = effectiveTimeoutMs(properties.request, properties)
        val request = buildRequest(requestUrl, input, imageBytes, options)
        val call = client.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)

        val resultBytes = call.execute().use { response ->
            if (!response.isSuccessful) {
                throw httpFailure(response)
            }
            when (responseMode()) {
                RESPONSE_BYTES -> response.body?.bytes()
                RESPONSE_JSON_BASE64 -> decodeBase64(extractText(response), "base64 payload")
                RESPONSE_JSON_URL -> fetchResultUrl(extractText(response), requestUrl, timeoutMs)
                else -> throw ExternalProviderException(
                    "provider '$id' has an unsupported request.response '${properties.request.response}'",
                )
            }
        } ?: ByteArray(0)

        if (resultBytes.isEmpty()) {
            throw ExternalProviderException("provider '$id' returned an empty result for ${options.type}")
        }
        val target = Files.createTempFile(tempPrefix(), ".$outputFormat")
        try {
            Files.write(target, resultBytes)
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(target) }
            throw ExternalProviderException("provider '$id' cannot write output file $target: ${failure.message}", failure)
        }
        logger.info(
            "external provider '{}' processed {} ({} input bytes) -> {} ({} output bytes)",
            id, options.type, imageBytes.size, target, resultBytes.size,
        )
        return target
    }

    private fun responseMode(): String = properties.request.response.trim().lowercase(Locale.ROOT)

    private fun buildRequest(
        url: HttpUrl,
        input: Path,
        imageBytes: ByteArray,
        options: ProcessingOptions,
    ): Request {
        val builder = Request.Builder().url(url)
        properties.request.headers.forEach { (name, value) ->
            if (name.isNotBlank()) builder.header(name, value)
        }
        val method = properties.request.method.trim().uppercase(Locale.ROOT)
        val body = when (properties.request.encoding.trim().lowercase(Locale.ROOT)) {
            ENCODING_MULTIPART -> multipartBody(input, imageBytes, options)
            ENCODING_BASE64_JSON -> jsonBody(imageBytes, options)
            else -> throw ExternalProviderException(
                "provider '$id' has an unsupported request.encoding '${properties.request.encoding}'",
            )
        }
        return builder.method(method, body).build()
    }

    private fun multipartBody(input: Path, imageBytes: ByteArray, options: ProcessingOptions): RequestBody {
        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
        val fileName = input.fileName?.toString()?.takeIf { it.isNotBlank() } ?: DEFAULT_INPUT_NAME
        builder.addFormDataPart(
            properties.request.imageField,
            fileName,
            imageBytes.toRequestBody(imageMediaType(fileName)),
        )
        properties.request.fields.forEach { (name, value) ->
            if (name.isNotBlank()) builder.addFormDataPart(name, value)
        }
        val scaleField = properties.request.scaleField
        val scale = scaleFor(options.type)
        if (!scaleField.isNullOrBlank() && scale != null) {
            builder.addFormDataPart(scaleField, scale.toString())
        }
        val noiseField = properties.request.noiseField
        val noise = noiseFor(options.type)
        if (!noiseField.isNullOrBlank() && noise != null) {
            builder.addFormDataPart(noiseField, noise.toString())
        }
        return builder.build()
    }

    private fun jsonBody(imageBytes: ByteArray, options: ProcessingOptions): RequestBody {
        val node: ObjectNode = objectMapper.createObjectNode()
        node.put(properties.request.imageField, Base64.getEncoder().encodeToString(imageBytes))
        properties.request.fields.forEach { (name, value) ->
            if (name.isNotBlank()) node.put(name, value)
        }
        val scaleField = properties.request.scaleField
        val scale = scaleFor(options.type)
        if (!scaleField.isNullOrBlank() && scale != null) {
            node.put(scaleField, scale)
        }
        val noiseField = properties.request.noiseField
        val noise = noiseFor(options.type)
        if (!noiseField.isNullOrBlank() && noise != null) {
            node.put(noiseField, noise)
        }
        return objectMapper.writeValueAsBytes(node).toRequestBody(JSON_MEDIA_TYPE)
    }

    /** json-url：结果地址可能是相对路径，按发起请求的 URL 解析；下载请求复用同一组 headers/超时。 */
    private fun fetchResultUrl(target: String, base: HttpUrl, timeoutMs: Long): ByteArray {
        val resolved = target.toHttpUrlOrNull() ?: base.resolve(target)
            ?: throw ExternalProviderException("provider '$id' response URL '$target' cannot be resolved against $base")
        val builder = Request.Builder().url(resolved).get()
        properties.request.headers.forEach { (name, value) ->
            if (name.isNotBlank()) builder.header(name, value)
        }
        val call = client.newCall(builder.build())
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        return call.execute().use { response ->
            if (!response.isSuccessful) throw httpFailure(response)
            response.body?.bytes()
                ?: throw ExternalProviderException("provider '$id' result download returned an empty body")
        }
    }

    private fun extractText(response: Response): String {
        val payload = response.body?.bytes()
            ?: throw ExternalProviderException("provider '$id' returned an empty JSON body")
        val root = try {
            objectMapper.readTree(payload)
        } catch (failure: Exception) {
            throw ExternalProviderException("provider '$id' returned malformed JSON: ${failure.message}", failure)
        }
        val path = properties.request.responsePath
        val node = extractPath(root, path)
            ?: throw ExternalProviderException("provider '$id' response has no node at path '$path'")
        if (!node.isTextual) {
            throw ExternalProviderException(
                "provider '$id' response node '$path' is ${node.nodeType.name.lowercase(Locale.ROOT)}, expected a string",
            )
        }
        val text = node.asText().trim()
        if (text.isEmpty()) {
            throw ExternalProviderException("provider '$id' response node '$path' is blank")
        }
        return text
    }

    private fun extractPath(root: JsonNode, path: String): JsonNode? {
        if (path.isBlank()) return root
        var node: JsonNode = root
        for (segment in path.split('.')) {
            if (segment.isBlank()) return null
            node = if (node.isArray) {
                val index = segment.toIntOrNull() ?: return null
                node.path(index)
            } else {
                node.path(segment)
            }
        }
        return node.takeUnless { it.isMissingNode }
    }

    private fun decodeBase64(raw: String, description: String): ByteArray {
        var text = raw.trim()
        val markerIndex = text.indexOf("base64,", ignoreCase = true)
        if (text.startsWith("data:", ignoreCase = true) && markerIndex >= 0) {
            text = text.substring(markerIndex + "base64,".length)
        }
        text = text.replace(WHITESPACE, "")
        if (text.isEmpty()) {
            throw ExternalProviderException("provider '$id' returned a blank $description")
        }
        return try {
            Base64.getDecoder().decode(text)
        } catch (failure: IllegalArgumentException) {
            throw ExternalProviderException("provider '$id' returned an invalid $description", failure)
        }
    }

    private fun httpFailure(response: Response): ExternalProviderException {
        val snippet = runCatching { response.peekBody(MAX_ERROR_SNIPPET).string().trim() }
            .getOrNull()
            .orEmpty()
        val detail = if (snippet.isEmpty()) "" else ": ${snippet.take(MAX_ERROR_SNIPPET.toInt())}"
        return ExternalProviderException("provider '$id' HTTP ${response.code}$detail")
    }

    /**
     * ProcessingType → 外部应用 scale/noise。契约明确只支持 scale ∈ {2,4}、noise ∈ {0,3}：
     * 纯 DENOISE 模式不放大，因此省略 scale；UPSCALE 写 noise=0（不降噪），
     * DENOISE/DENOISE_UPSCALE 写 noise=3；REMOVE_BG 与两者无关。
     */
    private fun scaleFor(type: ProcessingType): Int? {
        val value = when (type) {
            ProcessingType.UPSCALE_2X -> 2
            ProcessingType.UPSCALE_4X -> 4
            ProcessingType.DENOISE_UPSCALE -> 2
            ProcessingType.DENOISE, ProcessingType.REMOVE_BG -> null
        } ?: return null
        return if (properties.request.scaleField.isNullOrBlank()) null else value
    }

    private fun noiseFor(type: ProcessingType): Int? {
        val value = when (type) {
            ProcessingType.UPSCALE_2X, ProcessingType.UPSCALE_4X -> 0
            ProcessingType.DENOISE, ProcessingType.DENOISE_UPSCALE -> 3
            ProcessingType.REMOVE_BG -> null
        } ?: return null
        return if (properties.request.noiseField.isNullOrBlank()) null else value
    }

    private fun normalizedOutputFormat(options: ProcessingOptions): String {
        val format = options.outputFormat.trim().lowercase(Locale.ROOT)
        if (format !in SUPPORTED_OUTPUT_FORMATS) {
            throw ExternalProviderException(
                "provider '$id' does not support output format '${options.outputFormat}' (png|jpg|jpeg|webp)",
            )
        }
        return format
    }

    private fun tempPrefix(): String {
        val safe = id.replace(UNSAFE_ID_CHARS, "_").take(MAX_PREFIX_ID_LENGTH)
        return "provider-${safe.ifEmpty { "external" }}-"
    }

    private fun recordError(message: String) {
        runCatching { onError?.invoke(message) }
            .onFailure { logger.warn("external provider '{}' error callback failed", id, it) }
    }

    private fun imageMediaType(fileName: String): MediaType = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "gif" -> "image/gif"
        "tif", "tiff" -> "image/tiff"
        "avif" -> "image/avif"
        else -> "image/png"
    }.toMediaType()
}

/** 外部 provider 协议/网络/配置失败。继承 RuntimeException，调用方可直接作为 500 处理。 */
class ExternalProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 共享的便宜配置校验：Processor.isAvailable 与 Registry 构建都走这里，避免两套规则漂移。 */
internal fun externalProviderConfigError(properties: ExternalProviderProperties): String? {
    val id = properties.id.trim()
    if (id.isEmpty()) return "id is blank"
    if (!PROVIDER_ID_PATTERN.matches(id)) {
        return "id '$id' must match ${PROVIDER_ID_PATTERN.pattern} (lowercase letters, digits, '-')"
    }
    val baseUrl = properties.baseUrl.trim()
    if (baseUrl.isEmpty()) return "baseUrl is blank"
    val parsedBase = baseUrl.toHttpUrlOrNull() ?: return "baseUrl '$baseUrl' is not an absolute http(s) URL"
    if (parsedBase.scheme != "http" && parsedBase.scheme != "https") {
        return "baseUrl must use http or https, got '${parsedBase.scheme}'"
    }
    if (properties.capabilities.isEmpty()) {
        return "capabilities is empty, so the provider would never be routed"
    }
    val request = properties.request
    val method = request.method.trim().uppercase(Locale.ROOT)
    if (method !in SUBMISSION_METHODS) {
        return "request.method '$method' is not supported (POST|PUT|PATCH)"
    }
    val encoding = request.encoding.trim().lowercase(Locale.ROOT)
    if (encoding != ENCODING_MULTIPART && encoding != ENCODING_BASE64_JSON) {
        return "request.encoding '$encoding' is not supported (multipart|base64-json)"
    }
    if (request.imageField.isBlank()) return "request.imageField is blank"
    val response = request.response.trim().lowercase(Locale.ROOT)
    if (response != RESPONSE_BYTES && response != RESPONSE_JSON_BASE64 && response != RESPONSE_JSON_URL) {
        return "request.response '$response' is not supported (bytes|json-base64|json-url)"
    }
    if (response != RESPONSE_BYTES && request.responsePath.isBlank()) {
        return "request.responsePath is required for response '$response'"
    }
    if (effectiveTimeoutMs(request, properties) <= 0) {
        return "timeoutMs must be positive (request.timeoutMs=${request.timeoutMs}, provider.timeoutMs=${properties.timeoutMs})"
    }
    return null
}

/** request.timeoutMs > 0 时优先，否则回退 provider.timeoutMs；调用方需自行判断非正数。 */
internal fun effectiveTimeoutMs(request: ProviderRequestProperties, properties: ExternalProviderProperties): Long =
    if (request.timeoutMs > 0) request.timeoutMs else properties.timeoutMs

internal const val ENCODING_MULTIPART = "multipart"
internal const val ENCODING_BASE64_JSON = "base64-json"
internal const val RESPONSE_BYTES = "bytes"
internal const val RESPONSE_JSON_BASE64 = "json-base64"
internal const val RESPONSE_JSON_URL = "json-url"

private val PROVIDER_ID_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,63}")
private val SUBMISSION_METHODS = setOf("POST", "PUT", "PATCH")
private val SUPPORTED_OUTPUT_FORMATS = setOf("png", "jpg", "jpeg", "webp")
private val WHITESPACE = Regex("\\s+")
private val UNSAFE_ID_CHARS = Regex("[^A-Za-z0-9_-]")
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private const val DEFAULT_INPUT_NAME = "input.png"
private const val MAX_ERROR_SNIPPET = 512L
private const val MAX_PREFIX_ID_LENGTH = 32
