package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.nio.file.Path

/**
 * Wave 3b：阅读页内存池（keyed，memory-only）验收——
 * - [ImageCacheService.cachePageBytesInMemory] 只进内存池，绝不产生 keyed 磁盘页缓存
 *   （{cachePath}/{gid}/{page}.{ext}）——阅读路径退出磁盘页缓存的红线；
 * - [ImageCacheService.getCachedPageBytesInMemory] 无磁盘兜底、无提升（promotion）；
 * - 存量 keyed 磁盘页仍经 [ImageCacheService.findCachedPageFile] 只读兜底（命中即服务、
 *   不回填、不新增删除授权），由既有全局驱逐自然 drain；
 * - 热重建（Wave 3a 机制：配置变化 → 下次内存层访问换 Caffeine 实例、丢弃全部条目）
 *   后池读返回 null——调用方回落上游（best-effort by design）。
 *
 * 测试替身形态与 [ImageCacheServiceMemoryPoolTest] 一致（mock serverConfig + 内存 store、
 * heapMaxBytesOverride 测试 seam）。
 */
class ImageCacheServiceReaderPoolTest {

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

    private fun newService(): ImageCacheService {
        val config = SiteCoreConfigProperties()
        config.download.cachePath = tempDir.toFile().absolutePath
        config.download.cacheSizeMb = 1
        val svc = ImageCacheService(config, serverConfig)
        svc.init()
        return svc
    }

    private fun putSc(valueMb: String) {
        scStore[ServerConfigService.KEY_CACHE_MEMORY_POOL_MB] = valueMb
    }

    @Test
    fun `cachePageBytesInMemory warms the pool without creating keyed disk page cache`() {
        val svc = newService()
        val bytes = ByteArray(2048) { (it % 251).toByte() }

        svc.cachePageBytesInMemory(12345L, 1, bytes)

        assertArrayEquals(bytes, svc.getCachedPageBytesInMemory(12345L, 1))
        // 红线：阅读页回填只进内存池——不得产生 {cachePath}/{gid}/ keyed 磁盘页缓存。
        assertFalse(
            tempDir.toFile().resolve("12345").exists(),
            "阅读页回填不得写 keyed 磁盘页缓存（Wave 3b：磁盘页缓存退出阅读路径）"
        )
        assertNull(svc.findCachedPageFile(12345L, 1))
        assertEquals(2048L, svc.getMemorySizeBytes())
    }

    @Test
    fun `getCachedPageBytesInMemory is memory-only so legacy disk pages are never promoted`() {
        val svc = newService()
        // 存量 keyed 磁盘页（Wave 3b 之前的阅读缓存遗留）：{cachePath}/777/0.jpg。
        val legacyDir = tempDir.toFile().resolve("777").apply { mkdirs() }
        legacyDir.resolve("0.jpg").writeBytes(ByteArray(512) { 7 })

        // 内存池读取绝不触碰磁盘：存量页不在池中，读为 null（调用方走磁盘兜底/上游）。
        assertNull(svc.getCachedPageBytesInMemory(777L, 0))
        // 只读兜底仍可发现（命中即服务），且探测本身不把存量页提升进池、不产生任何池记账。
        assertNotNull(svc.findCachedPageFile(777L, 0))
        assertNull(svc.getCachedPageBytesInMemory(777L, 0))
        assertEquals(0L, svc.getMemorySizeBytes())
    }

    @Test
    fun `hot rebuild empties the reader pool and reads fall back to null while legacy disk fallback survives`() {
        putSc("512")
        val svc = newService()
        svc.heapMaxBytesOverride = 4L * 1024 * 1024 * 1024 // 半 2G ≥ 512M：配置值主导
        val bytes = ByteArray(1024) { (it % 241).toByte() }
        svc.cachePageBytesInMemory(4242L, 3, bytes)
        assertArrayEquals(bytes, svc.getCachedPageBytesInMemory(4242L, 3))
        // 同 (gid, page) 上的存量磁盘页：兜底发现性与内存池无关。
        val legacyDir = tempDir.toFile().resolve("4242").apply { mkdirs() }
        legacyDir.resolve("3.jpg").writeBytes(ByteArray(64) { 3 })

        // 上限热更 512→1024M：重建丢弃全部旧条目（Wave 3a 设计，不跨配置变更驻留）
        // ——池读返回 null，阅读读序回落上游；不得对池条目跨变更驻留做任何假设。
        putSc("1024")
        assertNull(
            svc.getCachedPageBytesInMemory(4242L, 3),
            "热重建丢弃池条目：物化/阅读拿不到即回落上游（best-effort by design）"
        )
        // 存量磁盘页只读兜底不受重建影响。
        assertNotNull(svc.findCachedPageFile(4242L, 3))
    }

    @Test
    fun `legacy disk pages drain naturally so after the file is gone the fallback finds nothing`() {
        val svc = newService()
        val legacyDir = tempDir.toFile().resolve("31337").apply { mkdirs() }
        val legacy = legacyDir.resolve("0.jpg")
        legacy.writeBytes(ByteArray(256) { 9 })
        assertNotNull(svc.findCachedPageFile(31337L, 0))

        // 模拟既有全局驱逐把存量页 drain 掉（测试 fixture 内删除，非生产删除授权）。
        assertTrue(legacy.delete())
        assertNull(svc.findCachedPageFile(31337L, 0))
        assertNull(svc.getCachedPageBytesInMemory(31337L, 0))
        // drain 后阅读读序无任何本地命中 → 调用方回上游抓取（行为与改造前一致）。
    }
}
