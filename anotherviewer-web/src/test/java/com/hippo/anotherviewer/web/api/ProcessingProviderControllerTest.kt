package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.processing.ImageProcessor
import com.hippo.anotherviewer.web.processing.providers.ProcessingProviderCatalog
import com.hippo.anotherviewer.web.processing.providers.ProviderInfo
import com.hippo.anotherviewer.web.processing.providers.ProviderProbeResult
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Standalone MockMvc tests for [ProcessingProviderController].
 *
 * 契约固化（与 KDoc 一致）：
 * - GET  → HTTP 200 + `{ok:true, data:[ProviderInfo...]}`；
 * - POST probe 已知 id → HTTP 200 + `{ok:true, data: ProviderProbeResult}`；
 * - POST probe 未知 id → **HTTP 200 + `ok=false`**（不是 404）：catalog 契约把
 *   「未知」与「不可达」都表达为 `ok=false`，控制器不臆造 404 语义。
 */
class ProcessingProviderControllerTest {

    /** 只依赖接口的 fake 目录：infos/probe 由测试数据驱动，不触碰真实网络。 */
    private class FakeCatalog(
        private val processorList: List<ImageProcessor> = emptyList(),
        private val providerInfos: List<ProviderInfo> = emptyList(),
        private val probeResults: Map<String, ProviderProbeResult> = emptyMap(),
    ) : ProcessingProviderCatalog {
        val probeCalls = mutableListOf<String>()

        override fun processors(): List<ImageProcessor> = processorList

        override fun infos(): List<ProviderInfo> = providerInfos

        override fun probe(id: String): ProviderProbeResult {
            probeCalls += id
            return probeResults[id] ?: ProviderProbeResult(
                id = id,
                ok = false,
                latencyMs = 0,
                statusCode = null,
                message = "unknown provider"
            )
        }
    }

    private fun mockMvc(catalog: ProcessingProviderCatalog): MockMvc =
        MockMvcBuilders.standaloneSetup(ProcessingProviderController(catalog)).build()

    private fun info(
        id: String,
        kind: String = "WAIFU2X",
        baseUrl: String = "http://192.0.2.10:9000/",
        capabilities: List<String> = listOf("UPSCALE_2X", "UPSCALE_4X"),
        priority: Int = 10,
        available: Boolean = true,
        lastError: String? = null,
    ) = ProviderInfo(
        id = id,
        kind = kind,
        baseUrl = baseUrl,
        capabilities = capabilities,
        priority = priority,
        available = available,
        lastError = lastError
    )

    @Test
    fun `GET providers returns ok envelope with every catalog info field`() {
        val catalog = FakeCatalog(
            providerInfos = listOf(
                info("waifu2x-141"),
                info(
                    id = "rembg",
                    kind = "GENERIC_JSON",
                    baseUrl = "http://192.0.2.10:7000/api/remove",
                    capabilities = listOf("REMOVE_BG"),
                    priority = 50,
                    available = false,
                    lastError = "connection refused"
                )
            )
        )

        mockMvc(catalog).perform(get("/api/v1/process/providers"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.data", hasSize<Any>(2)))
            .andExpect(jsonPath("$.data[0].id").value("waifu2x-141"))
            .andExpect(jsonPath("$.data[0].kind").value("WAIFU2X"))
            .andExpect(jsonPath("$.data[0].baseUrl").value("http://192.0.2.10:9000/"))
            .andExpect(jsonPath("$.data[0].capabilities[0]").value("UPSCALE_2X"))
            .andExpect(jsonPath("$.data[0].capabilities[1]").value("UPSCALE_4X"))
            .andExpect(jsonPath("$.data[0].priority").value(10))
            .andExpect(jsonPath("$.data[0].available").value(true))
            .andExpect(jsonPath("$.data[1].id").value("rembg"))
            .andExpect(jsonPath("$.data[1].available").value(false))
            .andExpect(jsonPath("$.data[1].lastError").value("connection refused"))
    }

    @Test
    fun `GET providers on an empty catalog returns ok envelope with an empty data array`() {
        mockMvc(FakeCatalog()).perform(get("/api/v1/process/providers"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.data", hasSize<Any>(0)))
    }

    @Test
    fun `POST probe returns ok envelope for a reachable provider`() {
        val catalog = FakeCatalog(
            probeResults = mapOf(
                "waifu2x-141" to ProviderProbeResult(
                    id = "waifu2x-141",
                    ok = true,
                    latencyMs = 42,
                    statusCode = 200,
                    message = null
                )
            )
        )

        mockMvc(catalog).perform(
            post("/api/v1/process/providers/waifu2x-141/probe")
                .contentType(MediaType.APPLICATION_JSON)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.data.id").value("waifu2x-141"))
            .andExpect(jsonPath("$.data.ok").value(true))
            .andExpect(jsonPath("$.data.latencyMs").value(42))
            .andExpect(jsonPath("$.data.statusCode").value(200))

        assertEquals(listOf("waifu2x-141"), catalog.probeCalls)
    }

    @Test
    fun `POST probe of an unknown id stays HTTP 200 with ok false`() {
        val catalog = FakeCatalog()

        mockMvc(catalog).perform(
            post("/api/v1/process/providers/no-such-provider/probe")
                .contentType(MediaType.APPLICATION_JSON)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.data.id").value("no-such-provider"))
            .andExpect(jsonPath("$.data.ok").value(false))
            .andExpect(jsonPath("$.data.latencyMs").value(0))
            .andExpect(jsonPath("$.data.message").value("unknown provider"))

        assertEquals(listOf("no-such-provider"), catalog.probeCalls)
    }

    @Test
    fun `POST probe of a known but unreachable provider also returns HTTP 200 with ok false`() {
        val catalog = FakeCatalog(
            probeResults = mapOf(
                "rembg" to ProviderProbeResult(
                    id = "rembg",
                    ok = false,
                    latencyMs = 3000,
                    statusCode = 503,
                    message = "upstream unavailable"
                )
            )
        )

        mockMvc(catalog).perform(
            post("/api/v1/process/providers/rembg/probe")
                .contentType(MediaType.APPLICATION_JSON)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ok").value(false))
            .andExpect(jsonPath("$.data.id").value("rembg"))
            .andExpect(jsonPath("$.data.statusCode").value(503))
            .andExpect(jsonPath("$.data.message").value("upstream unavailable"))
    }
}
