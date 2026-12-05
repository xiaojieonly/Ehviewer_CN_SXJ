package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.*
import org.springframework.stereotype.Service

@Service
class SettingsService(
    private val config: SiteCoreConfigProperties,
    private val serverConfig: ServerConfigService,
    // 直接注入无环：DownloadService 不依赖 SettingsService。
    private val downloadService: DownloadService,
) {

    fun getSettings(): SettingsResponse {
        return SettingsResponse(
            download = DownloadSettings(
                path = config.download.path,
                downloadDelay = config.download.downloadDelay,
                downloadTimeout = config.download.downloadTimeout,
                maxConcurrentGalleries = config.download.maxConcurrentGalleries,
                maxConcurrentImages = config.download.maxConcurrentImages
            ),
            cache = CacheSettings(
                path = config.download.cachePath,
                sizeMb = config.download.cacheSizeMb
            ),
            smb = SmbSettings(
                enabled = config.smb.enabled
            ),
            security = SecuritySettings(
                requireAuth = serverConfig.getBoolean(ServerConfigService.KEY_REQUIRE_AUTH, false),
                sessionTimeout = serverConfig.getLong(ServerConfigService.KEY_SESSION_TIMEOUT, 86400),
            ),
            processing = ProcessingSettings(
                enabled = serverConfig.getBoolean("processing.enabled", false),
                defaultType = serverConfig.get("processing.default_type", "UPSCALE_2X"),
                outputFormat = serverConfig.get("processing.output_format", "png"),
                outputQuality = serverConfig.get("processing.output_quality", "90").toIntOrNull() ?: 90,
                entrypointUrl = serverConfig.get(
                    ServerConfigService.KEY_ENTRYPOINT_URL, "http://<server-host>:9800"
                ),
                entrypointTokenSet = serverConfig.get(ServerConfigService.KEY_ENTRYPOINT_TOKEN).isNotEmpty(),
                automationEnabled = serverConfig.getBoolean(ServerConfigService.KEY_AUTOMATION_ENABLED, false),
                periodicEnabled = serverConfig.getBoolean(ServerConfigService.KEY_PERIODIC_ENABLED, false),
                periodicIntervalMinutes = serverConfig.getLong(ServerConfigService.KEY_PERIODIC_INTERVAL, 60)
                    .toInt().coerceIn(15, 10080),
            ),
            proxy = ProxySettings(
                enabled = serverConfig.getBoolean(WebProxyManager.KEY_ENABLED, false),
                type = serverConfig.get(WebProxyManager.KEY_TYPE, "http"),
                host = serverConfig.get(WebProxyManager.KEY_HOST),
                port = serverConfig.get(WebProxyManager.KEY_PORT, "0").toIntOrNull() ?: 0,
                username = serverConfig.get(WebProxyManager.KEY_USERNAME),
                password = "",
                proxyPasswordSet = serverConfig.get(WebProxyManager.KEY_PASSWORD).isNotEmpty(),
            ),
            llm = LlmSettings(
                enabled = serverConfig.getBoolean(ServerConfigService.KEY_LLM_ENABLED, false),
                baseUrl = serverConfig.get(ServerConfigService.KEY_LLM_BASE_URL),
                model = serverConfig.get(ServerConfigService.KEY_LLM_MODEL),
                apiKeySet = serverConfig.get(ServerConfigService.KEY_LLM_API_KEY).isNotEmpty(),
                systemPrompt = serverConfig.get(ServerConfigService.KEY_LLM_SYSTEM_PROMPT),
                dailyCallBudget = serverConfig.getLong(ServerConfigService.KEY_LLM_DAILY_BUDGET, 200)
                    .toInt().coerceIn(1, 100000),
                confidenceThreshold = serverConfig.get(ServerConfigService.KEY_LLM_CONFIDENCE_THRESHOLD, "0.9")
                    .toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: 0.9,
                autoDownloadPolicy = serverConfig.get(ServerConfigService.KEY_LLM_AUTO_DOWNLOAD_POLICY, "suggest"),
            ),
            metadata = MetadataSettings(
                enabled = serverConfig.getBoolean(ServerConfigService.KEY_METADATA_ENABLED, false),
                intervalMinutes = serverConfig.getLong(ServerConfigService.KEY_METADATA_INTERVAL_MINUTES, 10080)
                    .toInt().coerceIn(360, 525600),
                lookbackDays = serverConfig.getLong(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, 7)
                    .toInt().coerceIn(0, 365),
            ),
            comment = CommentSettings(
                enabled = serverConfig.getBoolean(ServerConfigService.KEY_COMMENT_ENABLED, false),
                refreshDays = serverConfig.getLong(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, 7)
                    .toInt().coerceIn(1, 365),
            ),
        )
    }

    fun updateSettings(request: SettingsUpdateRequest): Boolean {
        request.download?.let { dl ->
            dl.path?.takeIf { it.isNotBlank() }?.let {
                config.download.path = it
                serverConfig.set(ServerConfigService.KEY_DOWNLOAD_PATH, it)
            }
            dl.downloadDelay?.let {
                config.download.downloadDelay = it
                serverConfig.set(ServerConfigService.KEY_DOWNLOAD_DELAY, it.toString())
            }
            dl.downloadTimeout?.let {
                config.download.downloadTimeout = it
                serverConfig.set(ServerConfigService.KEY_DOWNLOAD_TIMEOUT, it.toString())
            }
            dl.maxConcurrentGalleries?.let {
                config.download.maxConcurrentGalleries = it
                serverConfig.set(ServerConfigService.KEY_MAX_CONCURRENT_GALLERIES, it.toString())
                // 落盘后即时对齐 worker pool 容量（重启后由启动回喂管线路径对齐）。
                downloadService.applyGalleryConcurrency(it)
            }
            dl.maxConcurrentImages?.let {
                config.download.maxConcurrentImages = it
                serverConfig.set(ServerConfigService.KEY_MAX_CONCURRENT_IMAGES, it.toString())
            }
        }
        request.cache?.let { cache ->
            cache.path?.takeIf { it.isNotBlank() }?.let {
                config.download.cachePath = it
                serverConfig.set(ServerConfigService.KEY_CACHE_PATH, it)
            }
            cache.sizeMb?.let {
                config.download.cacheSizeMb = it
                serverConfig.set(ServerConfigService.KEY_CACHE_SIZE_MB, it.toString())
            }
        }
        request.smb?.let { smb ->
            smb.enabled?.let { config.smb.enabled = it }
        }
        request.security?.let { sec ->
            sec.requireAuth?.let { serverConfig.setBoolean(ServerConfigService.KEY_REQUIRE_AUTH, it) }
            sec.sessionTimeout?.let { serverConfig.set(ServerConfigService.KEY_SESSION_TIMEOUT, it.toString()) }
        }
        request.processing?.let { proc ->
            proc.enabled?.let { serverConfig.setBoolean("processing.enabled", it) }
            proc.defaultType?.let { serverConfig.set("processing.default_type", it) }
            proc.outputFormat?.let { serverConfig.set("processing.output_format", it) }
            proc.outputQuality?.let { serverConfig.set("processing.output_quality", it.toString()) }
            proc.entrypointUrl?.takeIf { it.isNotBlank() }?.let {
                serverConfig.set(ServerConfigService.KEY_ENTRYPOINT_URL, it)
            }
            // Empty/absent token keeps the stored one — GET never echoes it back
            // (mirrors the proxy.password contract).
            if (!proc.entrypointToken.isNullOrEmpty()) {
                serverConfig.set(ServerConfigService.KEY_ENTRYPOINT_TOKEN, proc.entrypointToken)
            }
            proc.automationEnabled?.let { serverConfig.setBoolean(ServerConfigService.KEY_AUTOMATION_ENABLED, it) }
            proc.periodicEnabled?.let { serverConfig.setBoolean(ServerConfigService.KEY_PERIODIC_ENABLED, it) }
            proc.periodicIntervalMinutes?.let {
                serverConfig.set(ServerConfigService.KEY_PERIODIC_INTERVAL, it.toString())
            }
        }
        request.proxy?.let { proxy ->
            proxy.enabled?.let { serverConfig.setBoolean(WebProxyManager.KEY_ENABLED, it) }
            proxy.type?.let { serverConfig.set(WebProxyManager.KEY_TYPE, it) }
            proxy.host?.let { serverConfig.set(WebProxyManager.KEY_HOST, it) }
            proxy.port?.let { serverConfig.set(WebProxyManager.KEY_PORT, it.toString()) }
            proxy.username?.let { serverConfig.set(WebProxyManager.KEY_USERNAME, it) }
            // An empty/absent password means "keep the stored one" — the GET
            // endpoint never echoes it back, so the UI cannot resend it.
            if (!proxy.password.isNullOrEmpty()) {
                serverConfig.set(WebProxyManager.KEY_PASSWORD, proxy.password)
            }
        }
        request.llm?.let { llm ->
            llm.enabled?.let { serverConfig.setBoolean(ServerConfigService.KEY_LLM_ENABLED, it) }
            llm.baseUrl?.let { serverConfig.set(ServerConfigService.KEY_LLM_BASE_URL, it) }
            llm.model?.let { serverConfig.set(ServerConfigService.KEY_LLM_MODEL, it) }
            // 空/缺失 api key 保留已存值 —— GET 永不明文回传（照搬 entrypointToken/proxy）。
            if (!llm.apiKey.isNullOrEmpty()) {
                serverConfig.set(ServerConfigService.KEY_LLM_API_KEY, llm.apiKey)
            }
            llm.systemPrompt?.let { serverConfig.set(ServerConfigService.KEY_LLM_SYSTEM_PROMPT, it) }
            llm.dailyCallBudget?.let { serverConfig.set(ServerConfigService.KEY_LLM_DAILY_BUDGET, it.toString()) }
            llm.confidenceThreshold?.let { serverConfig.set(ServerConfigService.KEY_LLM_CONFIDENCE_THRESHOLD, it.toString()) }
            llm.autoDownloadPolicy?.let { serverConfig.set(ServerConfigService.KEY_LLM_AUTO_DOWNLOAD_POLICY, it) }
        }
        request.metadata?.let { meta ->
            meta.enabled?.let { serverConfig.setBoolean(ServerConfigService.KEY_METADATA_ENABLED, it) }
            meta.intervalMinutes?.let { serverConfig.set(ServerConfigService.KEY_METADATA_INTERVAL_MINUTES, it.toString()) }
            meta.lookbackDays?.let { serverConfig.set(ServerConfigService.KEY_METADATA_LOOKBACK_DAYS, it.toString()) }
        }
        request.comment?.let { c ->
            c.enabled?.let { serverConfig.setBoolean(ServerConfigService.KEY_COMMENT_ENABLED, it) }
            c.refreshDays?.let { serverConfig.set(ServerConfigService.KEY_COMMENT_REFRESH_DAYS, it.toString()) }
        }
        return true
    }
}
