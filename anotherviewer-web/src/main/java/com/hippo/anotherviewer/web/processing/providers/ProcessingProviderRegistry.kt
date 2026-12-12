package com.hippo.anotherviewer.web.processing.providers

import com.hippo.anotherviewer.web.processing.ImageProcessor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 处理 provider 目录：内置 [ImageProcessor] + application.yml 里配置的外部自部署应用。
 *
 * 约定：
 * - 内置 processor 永远排在最前；外部 processor 按 `priority` 升序（值小优先，同值按配置顺序）。
 * - 配置不合法（缺 baseUrl/能力为空/协议拼写错误等）的外部 provider 不进入 [processors]，
 *   但仍出现在 [infos] 里（available=false + lastError），方便前端/运维看到"配了但没生效"。
 * - [probe] 是唯一会主动发网络请求的方法；[infos]/[processors] 完全本地。
 * - lastError 记录最近一次 process/probe 失败原因；probe 成功后清除。
 */
@Component
class ProcessingProviderRegistry(
    builtInProcessors: List<ImageProcessor>,
    properties: ProcessingProvidersProperties,
    okHttpClient: OkHttpClient? = null,
) : ProcessingProviderCatalog {

    private val logger = LoggerFactory.getLogger(ProcessingProviderRegistry::class.java)

    private val builtIns: List<ImageProcessor> = builtInProcessors.toList()

    /** provider id → 最近一次失败原因（process 或 probe 都可能写入，probe 成功清除）。 */
    private val lastErrors = ConcurrentHashMap<String, String>()

    /**
     * 仅当真的配置了外部 provider 时才创建默认 OkHttpClient（避免零配置时凭空多出连接池/调度线程）。
     * 应用上下文里目前没有 OkHttpClient bean，Spring 会把可空构造参数视为可选依赖。
     */
    private val httpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        okHttpClient ?: OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val externalEntries: Map<String, ExternalEntry> = buildExternalEntries(properties)

    private val externalProcessors: List<GenericExternalImageProcessor> = externalEntries.values
        .mapNotNull { it.processor }
        .sortedBy { it.priority }

    private val allProcessors: List<ImageProcessor> = builtIns + externalProcessors

    override fun processors(): List<ImageProcessor> = allProcessors

    override fun infos(): List<ProviderInfo> {
        val infos = ArrayList<ProviderInfo>(builtIns.size + externalEntries.size)
        builtIns.forEach { processor ->
            infos += ProviderInfo(
                id = processor.id,
                kind = BUILTIN_KIND,
                baseUrl = "",
                capabilities = processor.capabilities.map { it.name }.distinct(),
                priority = 0,
                available = processor.isAvailable(),
                lastError = null,
            )
        }
        externalEntries.values.forEach { entry ->
            val config = entry.properties
            val id = config.id.trim()
            infos += ProviderInfo(
                id = id,
                kind = config.kind.name,
                baseUrl = config.baseUrl.trim(),
                capabilities = config.capabilities.map { it.name }.distinct(),
                priority = config.priority,
                available = entry.processor?.isAvailable() == true,
                lastError = lastErrors[id],
            )
        }
        return infos
    }

    override fun probe(id: String): ProviderProbeResult {
        val requested = id.trim()
        if (requested.isEmpty()) {
            return ProviderProbeResult(id = id, ok = false, latencyMs = 0, message = "provider id is blank")
        }
        builtIns.firstOrNull { it.id == requested }?.let { processor ->
            val available = processor.isAvailable()
            return ProviderProbeResult(
                id = requested,
                ok = available,
                latencyMs = 0,
                message = if (available) "built-in processor is available" else "built-in processor reports unavailable",
            )
        }
        val entry = externalEntries[requested]
            ?: return ProviderProbeResult(
                id = requested,
                ok = false,
                latencyMs = 0,
                message = "unknown provider id '$requested'",
            )
        if (entry.processor == null) {
            val problem = entry.problem ?: "provider is disabled"
            lastErrors[requested] = problem
            return ProviderProbeResult(id = requested, ok = false, latencyMs = 0, message = problem)
        }
        return probeExternal(entry)
    }

    private fun buildExternalEntries(properties: ProcessingProvidersProperties): Map<String, ExternalEntry> {
        val entries = LinkedHashMap<String, ExternalEntry>()
        if (properties.providers.isEmpty()) return entries
        val builtInIds = builtIns.map { it.id }.toSet()
        properties.providers.forEachIndexed { index, config ->
            val id = config.id.trim()
            if (id.isEmpty()) {
                logger.warn("Ignoring anotherviewer.processing.providers[{}]: provider id is blank", index)
                return@forEachIndexed
            }
            if (entries.containsKey(id) || id in builtInIds) {
                logger.warn(
                    "Ignoring anotherviewer.processing.providers[{}]: provider id '{}' is already registered",
                    index, id,
                )
                return@forEachIndexed
            }
            val problem = externalProviderConfigError(config)
            if (problem != null) {
                logger.warn("External image provider '{}' is disabled: {}", id, problem)
                lastErrors[id] = problem
                entries[id] = ExternalEntry(config, null, problem)
            } else {
                val processor = GenericExternalImageProcessor(
                    config,
                    httpClient,
                    onError = { message -> lastErrors[id] = message },
                )
                entries[id] = ExternalEntry(config, processor, null)
            }
        }
        return entries
    }

    private fun probeExternal(entry: ExternalEntry): ProviderProbeResult {
        val config = entry.properties
        val id = config.id.trim()
        val url = probeUrl(config)
        if (url == null) {
            val message = "cannot derive a probe URL from baseUrl '${config.baseUrl}' and healthUrl '${config.healthUrl}'"
            lastErrors[id] = message
            return ProviderProbeResult(id = id, ok = false, latencyMs = 0, message = message)
        }
        val timeoutMs = probeTimeoutMs(config)
        val startedAt = System.nanoTime()
        return try {
            val builder = Request.Builder().url(url).get()
            config.request.headers.forEach { (name, value) ->
                if (name.isNotBlank()) builder.header(name, value)
            }
            val call = httpClient.newCall(builder.build())
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                val latency = elapsedMillis(startedAt)
                if (response.isSuccessful) {
                    lastErrors.remove(id)
                    ProviderProbeResult(id = id, ok = true, latencyMs = latency, statusCode = response.code)
                } else {
                    val snippet = runCatching { response.peekBody(MAX_PROBE_BODY).string().trim() }
                        .getOrNull()
                        .orEmpty()
                    val message = "HTTP ${response.code}" + if (snippet.isEmpty()) "" else ": $snippet"
                    lastErrors[id] = message
                    ProviderProbeResult(
                        id = id,
                        ok = false,
                        latencyMs = latency,
                        statusCode = response.code,
                        message = message,
                    )
                }
            }
        } catch (failure: Exception) {
            val message = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
            lastErrors[id] = message
            logger.warn("External image provider '{}' probe failed: {}", id, message)
            ProviderProbeResult(id = id, ok = false, latencyMs = elapsedMillis(startedAt), message = message)
        }
    }

    /** healthUrl 优先（可相对 baseUrl）；否则用 baseUrl 的根路径（scheme://host:port/）。 */
    private fun probeUrl(config: ExternalProviderProperties): HttpUrl? {
        val base = config.baseUrl.trim().toHttpUrlOrNull() ?: return null
        val healthUrl = config.healthUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (healthUrl == null) {
            return base.newBuilder().encodedPath("/").query(null).fragment(null).build()
        }
        return healthUrl.toHttpUrlOrNull() ?: base.resolve(healthUrl)
    }

    private fun probeTimeoutMs(config: ExternalProviderProperties): Long {
        val configured = effectiveTimeoutMs(config.request, config)
        return if (configured <= 0) PROBE_TIMEOUT_MS else configured.coerceAtMost(PROBE_TIMEOUT_MS)
    }

    private fun elapsedMillis(startedAt: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

    private class ExternalEntry(
        val properties: ExternalProviderProperties,
        val processor: GenericExternalImageProcessor?,
        val problem: String?,
    )
}

private const val BUILTIN_KIND = "builtin"
private const val PROBE_TIMEOUT_MS = 15_000L
private const val MAX_PROBE_BODY = 512L
