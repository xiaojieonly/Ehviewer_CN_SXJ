package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.ServerConfigEntity
import com.hippo.anotherviewer.web.repository.ServerConfigRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Wave 3a：cache.memory_pool_mb 热键验收——常量窗口、默认注册（initDefaults）、
 * 落盘往返。测试替身形态与 ServerConfigServiceCacheTest 一致
 * （mock repository + 内存 store）。
 */
class ServerConfigServiceMemoryPoolTest {

    private lateinit var repo: ServerConfigRepository
    private lateinit var service: ServerConfigService
    private val store = ConcurrentHashMap<String, ServerConfigEntity>()

    @BeforeEach
    fun setUp() {
        store.clear()
        repo = mock(ServerConfigRepository::class.java)
        `when`(repo.findById(anyString())).thenAnswer { inv ->
            Optional.ofNullable(store[inv.getArgument<String>(0)])
        }
        `when`(repo.existsById(anyString())).thenAnswer { inv ->
            store.containsKey(inv.getArgument<String>(0))
        }
        `when`(repo.save(any(ServerConfigEntity::class.java))).thenAnswer { inv ->
            val e = inv.getArgument<ServerConfigEntity>(0)
            store[e.key] = e
            e
        }
        service = ServerConfigService(repo, mock(EncryptionService::class.java), SiteCoreConfigProperties())
    }

    @Test
    fun `memory pool constants form the 64MB-32GB window with a 512MB default`() {
        assertEquals("cache.memory_pool_mb", ServerConfigService.KEY_CACHE_MEMORY_POOL_MB)
        assertEquals(64L, ServerConfigService.CACHE_MEMORY_POOL_MB_MIN)
        assertEquals(32_768L, ServerConfigService.CACHE_MEMORY_POOL_MB_MAX)
        assertEquals(512L, ServerConfigService.DEFAULT_CACHE_MEMORY_POOL_MB)
        // 默认值必须落在窗口内；上限须覆盖用户要求的 8G+ 场景。
        assertTrue(
            ServerConfigService.DEFAULT_CACHE_MEMORY_POOL_MB in
                ServerConfigService.CACHE_MEMORY_POOL_MB_MIN..ServerConfigService.CACHE_MEMORY_POOL_MB_MAX
        )
        assertTrue(8_192L <= ServerConfigService.CACHE_MEMORY_POOL_MB_MAX)
    }

    @Test
    fun `initDefaults registers the memory pool key with its default`() {
        service.initDefaults()
        assertEquals("512", store[ServerConfigService.KEY_CACHE_MEMORY_POOL_MB]?.value)
        assertEquals(512L, service.getLong(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, -1L))
    }

    @Test
    fun `initDefaults does not overwrite an existing memory pool value`() {
        store[ServerConfigService.KEY_CACHE_MEMORY_POOL_MB] = ServerConfigEntity().apply {
            key = ServerConfigService.KEY_CACHE_MEMORY_POOL_MB
            value = "4096"
        }
        service.initDefaults()
        assertEquals(4096L, service.getLong(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, -1L))
    }

    @Test
    fun `set then getLong round-trips the memory pool value`() {
        service.set(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, "8192")
        assertEquals(8192L, service.getLong(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, -1L))
        // set 必须失效缓存：再写再读立即见新值。
        service.set(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, "1024")
        assertEquals(1024L, service.getLong(ServerConfigService.KEY_CACHE_MEMORY_POOL_MB, -1L))
    }
}
