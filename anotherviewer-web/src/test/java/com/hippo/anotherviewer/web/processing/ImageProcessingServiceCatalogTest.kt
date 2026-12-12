package com.hippo.anotherviewer.web.processing

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.processing.providers.ProcessingProviderCatalog
import com.hippo.anotherviewer.web.processing.providers.ProviderInfo
import com.hippo.anotherviewer.web.processing.providers.ProviderProbeResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ApplicationEventPublisher
import java.nio.file.Path

/**
 * [ImageProcessingService] × 配置驱动目录（[ProcessingProviderCatalog]）的接线测试。
 *
 * 语义（与 ImageProcessingService.allProcessors() 一致）：
 * - 装配了 catalog 时**只**使用 `catalog.processors()`（registry 已含内置
 *   EntryPoint/Noop），构造注入的 `processors` 被完全忽略；
 * - catalog 为 null（旧装配/旧测试路径）时回落到构造注入的 `processors`。
 *
 * 不依赖 providers 包的 registry 实现，只用接口 + 内存 fake processor。
 */
class ImageProcessingServiceCatalogTest {

    @TempDir
    lateinit var tempDir: Path

    private var service: ImageProcessingService? = null

    private val testPublisher = ApplicationEventPublisher { }

    @BeforeEach
    fun setUp() {
        service = null
    }

    @AfterEach
    fun tearDown() {
        service?.destroy()
    }

    /** 统一构造：catalog 是末位可空参数；store 用 null（只验证选择逻辑，不落库）。 */
    private fun newService(
        processors: List<ImageProcessor> = emptyList(),
        catalog: ProcessingProviderCatalog? = null,
    ): ImageProcessingService = ImageProcessingService(
        processors = processors,
        eventPublisher = testPublisher,
        galleryLookup = null,
        store = null,
        downloadDirIndex = null,
        config = SiteCoreConfigProperties().apply { download.cachePath = tempDir.toString() },
        concurrency = 1,
        taskTtlMs = 60_000,
        maxTasks = 100,
        catalog = catalog,
    ).also { service = it }

    /** 最小 fake processor：支持指定能力，process 原样返回输入（单测不校验产物）。 */
    private class FakeProcessor(
        override val id: String,
        override val capabilities: Set<ProcessingType>,
        private val available: Boolean = true,
    ) : ImageProcessor {
        var processCalls = 0

        override fun isAvailable(): Boolean = available

        override suspend fun process(input: Path, options: ProcessingOptions): Path {
            processCalls++
            return input
        }
    }

    private fun fakeCatalog(vararg processors: ImageProcessor): ProcessingProviderCatalog =
        object : ProcessingProviderCatalog {
            override fun processors(): List<ImageProcessor> = processors.toList()
            override fun infos(): List<ProviderInfo> = emptyList()
            override fun probe(id: String): ProviderProbeResult =
                ProviderProbeResult(id = id, ok = false, latencyMs = 0, message = "unknown provider")
        }

    @Test
    fun `catalog processors take precedence - injected processors are ignored when catalog is empty`() {
        val injected = FakeProcessor("injected-waifu2x", setOf(ProcessingType.UPSCALE_2X))
        val svc = newService(processors = listOf(injected), catalog = fakeCatalog())

        // 注入列表本身能路由 UPSCALE_2X；catalog 为空却报无可用处理器 → 证明选了 catalog。
        val error = assertThrows<IllegalStateException> {
            svc.submitGallery(1L, 0..0, ProcessingOptions(ProcessingType.UPSCALE_2X))
        }
        assertTrue(error.message!!.contains("No available processor"), "unexpected message: ${error.message}")
        assertNull(svc.availableNonNoopProcessorId())
    }

    @Test
    fun `submitGallery routes through the processor supplied by the catalog`() {
        val catalogProcessor = FakeProcessor("waifu2x-from-catalog", setOf(ProcessingType.UPSCALE_2X))
        val svc = newService(
            processors = emptyList(),
            catalog = fakeCatalog(NoopProcessor(), catalogProcessor),
        )

        val taskId = svc.submitGallery(2L, 0..0, ProcessingOptions(ProcessingType.UPSCALE_2X))

        assertTrue(taskId.startsWith("proc-"), "unexpected taskId: $taskId")
        assertEquals("waifu2x-from-catalog", svc.availableNonNoopProcessorId())
        assertTrue(svc.nonNoopProcessorAvailable())
    }

    @Test
    fun `injected processors remain the fallback when no catalog is wired`() {
        val injected = FakeProcessor("injected-waifu2x", setOf(ProcessingType.UPSCALE_2X))
        val svc = newService(processors = listOf(injected), catalog = null)

        val taskId = svc.submitGallery(3L, 0..0, ProcessingOptions(ProcessingType.UPSCALE_2X))

        assertTrue(taskId.startsWith("proc-"), "unexpected taskId: $taskId")
        assertEquals("injected-waifu2x", svc.availableNonNoopProcessorId())
    }

    @Test
    fun `catalog noop-only list keeps nonNoopProcessorAvailable false`() {
        val svc = newService(processors = emptyList(), catalog = fakeCatalog(NoopProcessor()))

        assertFalse(svc.nonNoopProcessorAvailable())
        assertNull(svc.availableNonNoopProcessorId())
    }

    @Test
    fun `unavailable catalog processors are skipped by availability checks`() {
        val down = FakeProcessor(
            id = "catalog-down",
            capabilities = setOf(ProcessingType.UPSCALE_2X),
            available = false
        )
        val svc = newService(processors = emptyList(), catalog = fakeCatalog(down))

        assertFalse(svc.nonNoopProcessorAvailable())
        assertNull(svc.availableNonNoopProcessorId())
        assertThrows<IllegalStateException> {
            svc.submitGallery(4L, 0..0, ProcessingOptions(ProcessingType.UPSCALE_2X))
        }
    }
}
