package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.processing.providers.ProcessingProviderCatalog
import com.hippo.anotherviewer.web.processing.providers.ProviderInfo
import com.hippo.anotherviewer.web.processing.providers.ProviderProbeResult
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 配置驱动 provider 的管理面（用户手册：docs/image-processing-providers.md）。
 *
 * 端点：
 * - `GET  /api/v1/process/providers`            → `{ok:true, data:[ProviderInfo...]}`
 * - `POST /api/v1/process/providers/{id}/probe` → `{ok:<probe.ok>, data:ProviderProbeResult}`
 *
 * 未知 id 不抛异常：契约（providers/ProcessingProviders.kt）要求
 * [ProcessingProviderCatalog.probe] 对其返回 `ok=false`，本控制器保持 HTTP 200，
 * 用顶层 `ok`（跟随 `data.ok`）表达探测失败——「未知 id」与「已知但连不通」
 * 都走同一条 200 + `ok=false` 路径，避免把网络故障误报成 404。
 * 测试 ProcessingProviderControllerTest 固化该选择。
 *
 * 真正的处理触发仍在 [ProcessingController] 的 `POST /api/v1/process/gallery/{id}`；
 * 鉴权由全局 AuthTokenFilter 处理，本控制器不新增注解。
 */
@RestController
@RequestMapping("/api/v1/process/providers")
class ProcessingProviderController(
    private val catalog: ProcessingProviderCatalog
) {

    /** 列出全部 provider（内置 EntryPoint/Noop + 配置生成的外部 provider）。 */
    @GetMapping
    fun listProviders(): ResponseEntity<ProviderCatalogResponse> =
        ResponseEntity.ok(ProviderCatalogResponse(data = catalog.infos()))

    /** 主动探测一个 provider；探测结果本身（ok/latency/status/message）即响应 data。 */
    @PostMapping("/{id}/probe")
    fun probeProvider(@PathVariable id: String): ResponseEntity<ProviderProbeResponse> {
        val result = catalog.probe(id)
        return ResponseEntity.ok(ProviderProbeResponse(ok = result.ok, data = result))
    }
}

/** 统一成功信封：`{ok:true, data:...}`；错误路径仍沿用 [errorEnvelope] 的 `{error:{...}}`。 */
data class ProviderCatalogResponse(
    val ok: Boolean = true,
    val data: List<ProviderInfo>
)

/** 主动探测信封：顶层 `ok` 跟随 [ProviderProbeResult.ok]（未知/不可达时 HTTP 200 + `ok=false`）。 */
data class ProviderProbeResponse(
    val ok: Boolean = true,
    val data: ProviderProbeResult
)
