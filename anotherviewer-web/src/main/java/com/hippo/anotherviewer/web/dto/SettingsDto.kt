package com.hippo.anotherviewer.web.dto

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Size

data class SettingsResponse(
    val download: DownloadSettings,
    val cache: CacheSettings,
    val smb: SmbSettings,
    val security: SecuritySettings,
    val processing: ProcessingSettings,
    val proxy: ProxySettings,
    val llm: LlmSettings = LlmSettings(),
    val metadata: MetadataSettings = MetadataSettings(),
)

data class DownloadSettings(
    val path: String,
    @field:Min(0, message = "downloadDelay must be non-negative")
    val downloadDelay: Int,
    @field:Min(0, message = "downloadTimeout must be non-negative")
    val downloadTimeout: Long,
    // Bounds mirror the admin UI stepper (AdminDownload.vue clamps 1..20).
    @field:Min(1, message = "maxConcurrentGalleries must be between 1 and 20")
    @field:Max(20, message = "maxConcurrentGalleries must be between 1 and 20")
    val maxConcurrentGalleries: Int,
    @field:Min(1, message = "maxConcurrentImages must be between 1 and 20")
    @field:Max(20, message = "maxConcurrentImages must be between 1 and 20")
    val maxConcurrentImages: Int
)

data class CacheSettings(
    val path: String,
    @field:Min(1, message = "sizeMb must be positive")
    val sizeMb: Long
)

data class SmbSettings(
    val enabled: Boolean
)

data class SettingsUpdateRequest(
    // All sections optional; every field is nullable with a default so partial
    // PUT bodies deserialize and only explicitly-present fields are applied
    // (deep-merge over stored values, per contracts/openapi.yaml "partial update
    // supported"). A missing/null field keeps the stored value.
    @field:Valid val download: DownloadSettingsUpdate? = null,
    @field:Valid val cache: CacheSettingsUpdate? = null,
    @field:Valid val smb: SmbSettingsUpdate? = null,
    @field:Valid val security: SecuritySettingsUpdate? = null,
    @field:Valid val processing: ProcessingSettingsUpdate? = null,
    @field:Valid val proxy: ProxySettingsUpdate? = null,
    @field:Valid val llm: LlmSettingsUpdate? = null,
    @field:Valid val metadata: MetadataSettingsUpdate? = null,
)

/** PUT /settings metadata section — deprecated alias，仅文档/老客户端兼容用。 */
typealias CommentSettingsUpdate = MetadataSettingsUpdate

/** GET /settings metadata section — deprecated alias，仅文档/老客户端兼容用。 */
typealias CommentSettings = MetadataSettings

/** PUT /settings metadata section — nullable fields are applied only when present. */
data class MetadataSettingsUpdate(
    val enabled: Boolean? = null,
    // 下限 6h：巡检本质是全库补抓，太密只是白打上游；上限 365 天。
    @field:Min(360, message = "intervalMinutes must be at least 360")
    @field:Max(525600, message = "intervalMinutes must be at most 525600")
    val intervalMinutes: Int? = null,
    @field:Min(0, message = "lookbackDays must be non-negative")
    @field:Max(365, message = "lookbackDays must be at most 365")
    val lookbackDays: Int? = null,
    // 评论没有独立开关：它是元数据的一部分，跟着上面的 enabled 走。
    // 只有节奏独立——评论得逐条打详情页，比 gdata 贵一个数量级，故窗口可以更宽。
    @field:Min(1, message = "commentRefreshDays must be at least 1")
    @field:Max(365, message = "commentRefreshDays must be at most 365")
    val commentRefreshDays: Int? = null,
)

/**
 * GET /settings metadata section（巡检开关与节奏）。
 *
 * 评论并在这里（2026-12-06）：它是元数据的组成部分，不再有独立的 enabled，
 * 也不再出现在请求体顶层——`commentRefreshDays` 就是它全部的配置面。
 */
data class MetadataSettings(
    val enabled: Boolean = false,
    val intervalMinutes: Int = 10080,
    val lookbackDays: Int = 7,
    val commentRefreshDays: Int = 7,
)

/** PUT /settings download section — nullable fields are applied only when present. */
data class DownloadSettingsUpdate(
    val path: String? = null,
    @field:Min(0, message = "downloadDelay must be non-negative")
    val downloadDelay: Int? = null,
    @field:Min(0, message = "downloadTimeout must be non-negative")
    val downloadTimeout: Long? = null,
    // Bounds mirror the admin UI stepper (AdminDownload.vue clamps 1..20).
    @field:Min(1, message = "maxConcurrentGalleries must be between 1 and 20")
    @field:Max(20, message = "maxConcurrentGalleries must be between 1 and 20")
    val maxConcurrentGalleries: Int? = null,
    @field:Min(1, message = "maxConcurrentImages must be between 1 and 20")
    @field:Max(20, message = "maxConcurrentImages must be between 1 and 20")
    val maxConcurrentImages: Int? = null,
)

data class CacheSettingsUpdate(
    val path: String? = null,
    @field:Min(1, message = "sizeMb must be positive")
    val sizeMb: Long? = null,
)

data class SmbSettingsUpdate(
    val enabled: Boolean? = null,
)

data class SecuritySettingsUpdate(
    val requireAuth: Boolean? = null,
    @field:Min(0, message = "sessionTimeout must be non-negative")
    val sessionTimeout: Long? = null,
)

data class ProcessingSettingsUpdate(
    val enabled: Boolean? = null,
    @field:Size(max = 32, message = "defaultType must be at most 32 characters")
    val defaultType: String? = null,
    @field:Size(max = 16, message = "outputFormat must be at most 16 characters")
    val outputFormat: String? = null,
    @field:Min(1, message = "outputQuality must be between 1 and 100")
    @field:Max(100, message = "outputQuality must be between 1 and 100")
    val outputQuality: Int? = null,
    // EntryPoint（图像处理管线副武器）接线。
    @field:Size(max = 255, message = "entrypointUrl must be at most 255 characters")
    val entrypointUrl: String? = null,
    /** Write-only: empty/absent keeps the stored token (mirrors proxy.password). */
    @field:Size(max = 255, message = "entrypointToken must be at most 255 characters")
    val entrypointToken: String? = null,
    val automationEnabled: Boolean? = null,
    val periodicEnabled: Boolean? = null,
    @field:Min(15, message = "periodicIntervalMinutes must be at least 15")
    @field:Max(10080, message = "periodicIntervalMinutes must be at most 10080")
    val periodicIntervalMinutes: Int? = null,
)

/**
 * LLM 甄别设置节（docs/plan-2026-11-29-autoharvest-llm-triage.md §3.1）。
 * 只在本地服务器运行；api_key 永不明文回传（只报 apiKeySet）。
 */
data class LlmSettingsUpdate(
    val enabled: Boolean? = null,
    @field:Size(max = 255, message = "baseUrl must be at most 255 characters")
    val baseUrl: String? = null,
    @field:Size(max = 128, message = "model must be at most 128 characters")
    val model: String? = null,
    /** Write-only: 空/缺失保留已存 key（照搬 entrypointToken/proxy.password 语义）。 */
    @field:Size(max = 255, message = "apiKey must be at most 255 characters")
    val apiKey: String? = null,
    @field:Size(max = 4000, message = "systemPrompt must be at most 4000 characters")
    val systemPrompt: String? = null,
    @field:Min(1, message = "dailyCallBudget must be at least 1")
    @field:Max(100000, message = "dailyCallBudget must be at most 100000")
    val dailyCallBudget: Int? = null,
    @field:Min(0, message = "confidenceThreshold must be between 0 and 1")
    @field:Max(1, message = "confidenceThreshold must be between 0 and 1")
    val confidenceThreshold: Double? = null,
    @field:Size(max = 32, message = "autoDownloadPolicy must be at most 32 characters")
    val autoDownloadPolicy: String? = null,
)

/** GET /settings llm 节：token 永不回传，只报是否已配置（apiKeySet）。 */
data class LlmSettings(
    val enabled: Boolean = false,
    @field:Size(max = 255, message = "baseUrl must be at most 255 characters")
    val baseUrl: String = "",
    @field:Size(max = 128, message = "model must be at most 128 characters")
    val model: String = "",
    val apiKeySet: Boolean = false,
    @field:Size(max = 4000, message = "systemPrompt must be at most 4000 characters")
    val systemPrompt: String = "",
    @field:Min(1, message = "dailyCallBudget must be at least 1")
    @field:Max(100000, message = "dailyCallBudget must be at most 100000")
    val dailyCallBudget: Int = 200,
    @field:Min(0, message = "confidenceThreshold must be between 0 and 1")
    @field:Max(1, message = "confidenceThreshold must be between 0 and 1")
    val confidenceThreshold: Double = 0.9,
    /** "suggest" | "auto_high_confidence" | "always_auto"。 */
    @field:Size(max = 32, message = "autoDownloadPolicy must be at most 32 characters")
    val autoDownloadPolicy: String = "suggest",
)

data class ProxySettingsUpdate(
    val enabled: Boolean? = null,
    @field:Size(max = 32, message = "type must be at most 32 characters")
    val type: String? = null,
    @field:Size(max = 255, message = "host must be at most 255 characters")
    val host: String? = null,
    @field:Min(0, message = "port must be between 0 and 65535")
    @field:Max(65535, message = "port must be between 0 and 65535")
    val port: Int? = null,
    @field:Size(max = 255, message = "username must be at most 255 characters")
    val username: String? = null,
    @field:Size(max = 255, message = "password must be at most 255 characters")
    val password: String? = null,
)

/** GET /settings response sections (non-nullable; server always reports full values). */
data class SecuritySettings(
    val requireAuth: Boolean = false,
    @field:Min(0, message = "sessionTimeout must be non-negative")
    val sessionTimeout: Long = 86400,
)

data class ProcessingSettings(
    val enabled: Boolean = false,
    @field:Size(max = 32, message = "defaultType must be at most 32 characters")
    val defaultType: String = "UPSCALE_2X",
    @field:Size(max = 16, message = "outputFormat must be at most 16 characters")
    val outputFormat: String = "png",
    @field:Min(1, message = "outputQuality must be between 1 and 100")
    @field:Max(100, message = "outputQuality must be between 1 and 100")
    val outputQuality: Int = 90,
    // EntryPoint（图像处理管线副武器）接线；token 永不回传，只报是否已配置。
    @field:Size(max = 255, message = "entrypointUrl must be at most 255 characters")
    val entrypointUrl: String = "http://<server-host>:9800",
    val entrypointTokenSet: Boolean = false,
    val automationEnabled: Boolean = false,
    val periodicEnabled: Boolean = false,
    @field:Min(15, message = "periodicIntervalMinutes must be at least 15")
    @field:Max(10080, message = "periodicIntervalMinutes must be at most 10080")
    val periodicIntervalMinutes: Int = 60,
)

data class ProxySettings(
    val enabled: Boolean = false,
    @field:Size(max = 32, message = "type must be at most 32 characters")
    val type: String = "http",
    @field:Size(max = 255, message = "host must be at most 255 characters")
    val host: String = "",
    @field:Min(0, message = "port must be between 0 and 65535")
    @field:Max(65535, message = "port must be between 0 and 65535")
    val port: Int = 0,
    @field:Size(max = 255, message = "username must be at most 255 characters")
    val username: String = "",
    @field:Size(max = 255, message = "password must be at most 255 characters")
    val password: String = "",
    val proxyPasswordSet: Boolean = false,
)

/** Optional request body for POST /api/v1/proxy/test — tests the given values. */
data class ProxyTestRequest(
    val enabled: Boolean? = null,
    @field:Size(max = 32, message = "type must be at most 32 characters")
    val type: String? = null,
    @field:Size(max = 255, message = "host must be at most 255 characters")
    val host: String? = null,
    @field:Min(0, message = "port must be between 0 and 65535")
    @field:Max(65535, message = "port must be between 0 and 65535")
    val port: Int? = null,
    @field:Size(max = 255, message = "username must be at most 255 characters")
    val username: String? = null,
    @field:Size(max = 255, message = "password must be at most 255 characters")
    val password: String? = null,
)

data class ProxyTestResponse(
    val success: Boolean,
    val latencyMs: Long = 0,
    val error: String = "",
)
