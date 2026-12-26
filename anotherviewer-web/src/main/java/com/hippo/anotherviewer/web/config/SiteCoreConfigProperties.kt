package com.hippo.anotherviewer.web.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration

@Configuration
@ConfigurationProperties(prefix = "anotherviewer")
class SiteCoreConfigProperties {
    /** Base directory for all runtime data (db, downloads, cache, security key). */
    var dataDir: String = "./data"
    var download: DownloadProperties = DownloadProperties()
    var reader: ReaderProperties = ReaderProperties()
    var smb: SmbProperties = SmbProperties()
    var security: SecurityProperties = SecurityProperties()
    var proxy: ProxyProperties = ProxyProperties()

    /** Proxy/fetch hardening (MASTER-2026-08-22 S2). */
    class ProxyProperties {
        /** Hard cap for buffering an upstream proxied response, in bytes. */
        var maxResponseBytes: Long = 32L * 1024 * 1024
    }

    class DownloadProperties {
        // Paths are bound from application.yml via `${anotherviewer.data-dir}/...`
        var path: String = ""
        var cachePath: String = ""
        var cacheSizeMb: Long = 10240
        /**
         * MASTER-2026-08-22 P4：图片内存缓存字节上限（MB）。
         * Wave 3a 起为遗留：生产有效上限由 server_config 热键 cache.memory_pool_mb 决定
         * （另含堆约束钳制，见 ImageCacheService.resolveEffectiveMemoryCapBytes）；本属性
         * 仅在未注入 serverConfig 的旧式回退路径被读取，启动回喂管线不再涉及
         * （application.yml 也从未配置过该键）。
         */
        var cacheMemoryMb: Long = 64
        var workerCount: Int = 3
        var downloadDelay: Int = 0
        var downloadTimeout: Long = 60000
        var maxConcurrentGalleries: Int = 3
        var maxConcurrentImages: Int = 3
    }

    class ReaderProperties {
        /** Number of pages to prefetch into the image cache after a cache-miss serve. */
        var prefetchPages: Int = 3
    }

    class SmbProperties {
        var enabled: Boolean = false
    }

    class SecurityProperties {
        var sessionTimeout: Long = 86400
        var encryptionKeyPath: String = ""
    }
}
