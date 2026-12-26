package com.hippo.anotherviewer.web.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import java.nio.file.Path

/**
 * Wave 3a：内存池热配置验收——有效上限解析（server_config 热键 → MIN/MAX 钳制 →
 * 堆约束 min(配置, 最大堆/2)）、堆约束 WARN 按配置值一次、内存层 Caffeine
 * 热重建（无需重启）。测试替身形态与 ImageCacheServiceTest（mock serverConfig +
 * 内存 store）、DownloadDirIndexTest（ListAppender 捕获日志）一致。
 */
class ImageCacheServiceMemoryPoolTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var serverConfig: ServerConfigService
    private val scStore = mutableMapOf<String, String>()

    @BeforeEach
    fun setUp() {
        scStore.clear()
        serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getLong(anyString(), anyLong())).thenAnswer { inv ->
            scStore[inv.getArgument<String>(0)]?.toLongOrNull() ?: inv.getArgument<Long>(1)
        }
    }

    private fun newService(sc: ServerConfigService? = serverConfig): ImageCacheService {
        val config = SiteCoreConfigProperties()
        config.download.cachePath = tempDir.toFile().absolutePath
        config.download.cacheSizeMb = 1
        val svc = ImageCacheService(config, sc)
        svc.init()
        return svc
    }

    private fun captureLogs(): Pair<Logger, ListAppender<ILoggingEvent>> {
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val logger = LoggerFactory.getLogger(ImageCacheService::class.java) as Logger
        logger.addAppender(appender)
        return logger to appender
    }

    private fun warnCount(appender: ListAppender<ILoggingEvent>): Int =
        appender.list.count { it.level == Level.WARN }

    private fun putSc(valueMb: String) {
        scStore[ServerConfigService.KEY_CACHE_MEMORY_POOL_MB] = valueMb
    }

    @Test
    fun `pure resolution takes the min of configured MB and half heap`() {
        val svc = newService(sc = null)
        assertEquals(8L * 1024 * 1024, svc.computeEffectiveMemoryCapBytes(8192, 16L * 1024 * 1024))
        assertEquals(512L * 1024 * 1024, svc.computeEffectiveMemoryCapBytes(512, 8L * 1024 * 1024 * 1024))
        // 相等时取配置值：堆半 == 配置值即不钳制。
        assertEquals(64L * 1024 * 1024, svc.computeEffectiveMemoryCapBytes(64, 128L * 1024 * 1024))
    }

    @Test
    fun `legacy construction without serverConfig reads yml cacheMemoryMb raw`() {
        val config = SiteCoreConfigProperties()
        config.download.cachePath = tempDir.toFile().absolutePath
        config.download.cacheMemoryMb = 3
        val svc = ImageCacheService(config)
        svc.init()
        assertEquals(3L * 1024 * 1024, svc.maxMemoryBytes)
        assertEquals(3L * 1024 * 1024, svc.builtMemoryCapBytes())
        // 遗留路径不钳制脏值（保持历史行为，与热键路径对照）。
        config.download.cacheMemoryMb = 99_999
        assertEquals(99_999L * 1024 * 1024, svc.maxMemoryBytes)
    }

    @Test
    fun `configured 512MB under a large heap keeps 512MB effective`() {
        putSc("512")
        val svc = newService()
        // 模拟生产大内存机种：配置值主导（8G 堆 → 半 4G ≥ 512M）。
        svc.heapMaxBytesOverride = 8L * 1024 * 1024 * 1024
        assertEquals(512L * 1024 * 1024, svc.maxMemoryBytes)
        // 首次内存层访问后构建上限与有效上限对齐。
        svc.cacheImage("https://img.example/u1.png", ByteArray(1024))
        assertEquals(512L * 1024 * 1024, svc.builtMemoryCapBytes())
    }

    @Test
    fun `heap clamp binds under a small heap and WARNs once per configured value`() {
        val (logger, appender) = captureLogs()
        try {
            putSc("8192")
            val svc = newService()
            // 模拟小堆机种：8M 堆 → 半 4M，配置 8192M 必被钳制。
            svc.heapMaxBytesOverride = 8L * 1024 * 1024
            assertEquals(4L * 1024 * 1024, svc.maxMemoryBytes)
            // 重复解析不刷屏：同一配置值只 WARN 一次。
            assertEquals(4L * 1024 * 1024, svc.maxMemoryBytes)
            assertEquals(1, warnCount(appender))
            assertTrue(appender.list.any { it.level == Level.WARN && it.formattedMessage.contains("堆约束") })

            // 配置值变化 → 再次 WARN。
            putSc("16384")
            assertEquals(4L * 1024 * 1024, svc.maxMemoryBytes)
            assertEquals(2, warnCount(appender))
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `dirty stored values are coerced into the MIN-MAX window`() {
        putSc("10")
        val svc = newService()
        svc.heapMaxBytesOverride = 128L * 1024 * 1024 * 1024 // 半 64G：确保堆约束不干扰本用例
        assertEquals(64L * 1024 * 1024, svc.maxMemoryBytes)

        putSc("99999")
        assertEquals(32_768L * 1024 * 1024, svc.maxMemoryBytes)
    }

    @Test
    fun `clamp WARN watermark resets when the clamp stops binding`() {
        val (logger, appender) = captureLogs()
        try {
            putSc("8192")
            val svc = newService() // 构造期可能已 WARN（取决于真实堆），计数基线后取
            svc.heapMaxBytesOverride = 4L * 1024 * 1024 * 1024
            // 1024M 在 4G 堆下不触发约束 → WARN 水位复位。
            putSc("1024")
            assertEquals(1024L * 1024 * 1024, svc.maxMemoryBytes)
            val before = warnCount(appender)

            // 约束再生效（8M 堆 → 半 4M < 1024M）→ 必须再次 WARN。
            svc.heapMaxBytesOverride = 8L * 1024 * 1024
            assertEquals(4L * 1024 * 1024, svc.maxMemoryBytes)
            assertEquals(before + 1, warnCount(appender))
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `configured cap change hot-resizes the memory tier without restart`() {
        putSc("512")
        val svc = newService()
        svc.heapMaxBytesOverride = 4L * 1024 * 1024 * 1024 // 半 2G ≥ 512M：配置值主导

        svc.cacheImage("https://img.example/a.png", ByteArray(100 * 1024))
        svc.cacheImage("https://img.example/b.png", ByteArray(200 * 1024))
        // 首次访问后构建上限对齐（构造期可能按真实堆钳制过）。
        assertEquals(512L * 1024 * 1024, svc.builtMemoryCapBytes())
        assertEquals(300L * 1024, svc.getMemorySizeBytes())

        // 上调 512→1024M：无需重启；旧条目丢弃，记账一次性扣减。
        putSc("1024")
        svc.cacheImage("https://img.example/c.png", ByteArray(50 * 1024))
        assertEquals(1024L * 1024 * 1024, svc.builtMemoryCapBytes())
        assertEquals(50L * 1024, svc.getMemorySizeBytes())

        // 被重建丢弃的条目仍走磁盘回退可读（内存层 best-effort）。
        assertNotNull(svc.getCachedImage("https://img.example/a.png"))

        // 下调 1024→64M：同一机制。
        putSc("64")
        svc.cacheImage("https://img.example/d.png", ByteArray(10 * 1024))
        assertEquals(64L * 1024 * 1024, svc.builtMemoryCapBytes())
        assertEquals(10L * 1024, svc.getMemorySizeBytes())
    }
}
