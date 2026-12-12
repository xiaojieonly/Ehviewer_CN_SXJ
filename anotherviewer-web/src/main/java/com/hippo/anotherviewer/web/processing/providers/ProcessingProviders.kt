package com.hippo.anotherviewer.web.processing.providers

import com.hippo.anotherviewer.web.processing.ImageProcessor
import com.hippo.anotherviewer.web.processing.ProcessingType
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Provider-agnostic external image processing contracts (docs/image-pipeline-provider-agnostic-design.md).
 *
 * 目标：把「自己的外部图像应用」（自部署 Waifu2x、Real-ESRGAN、rembg 等）做成配置驱动，
 * 换/加应用不改业务代码。实现由 providers 包内 [ProcessingProviderRegistry] 负责；
 * [com.hippo.anotherviewer.web.processing.ImageProcessingService] 只认 [ProcessingProviderCatalog]。
 */

/** 外部应用的调用协议类型。新增协议只在本枚举与对应适配器里扩展。 */
enum class ProviderKind {
    /** waifu2x-ncnn-vulkan 系 HTTP 封装：multipart 上传图片，返回图片字节。 */
    WAIFU2X,

    /** 通用 JSON/表单：请求模板 + 响应解析（bytes / json-base64 / json-url）。 */
    GENERIC_JSON,
}

/**
 * 通用请求模板（GENERIC_JSON/WAIFU2X 均可覆盖）：
 * - `encoding=multipart`：`multipart/form-data`，图片字段 [imageField]，其余 [fields] 原样附加；
 * - `encoding=base64-json`：`application/json`，图片以 base64 放在 [imageField]，其余字段展开；
 * - [scaleField]/[noiseField] 非空时按任务类型写入 2/4 与降噪档位。
 * - 响应 [response]：`bytes`（图片二进制）、`json-base64`（JSON 里 base64 字符串）、
 *   `json-url`（JSON 里可下载 URL，需 302 跟随）。
 */
class ProviderRequestProperties {
    /** 请求方法，默认 POST。 */
    var method: String = "POST"

    /** `multipart` 或 `base64-json`。 */
    var encoding: String = "multipart"

    /** 图片字段名（multipart 的 file part 或 JSON 的 base64 字段）。 */
    var imageField: String = "file"

    /** 附加静态字段（表单值或 JSON 标量），如 `{"model":"x4plus"}`。 */
    var fields: MutableMap<String, String> = mutableMapOf()

    /** 缩放字段名；非空时由任务类型推断 2 或 4。 */
    var scaleField: String? = null

    /** 降噪字段名；非空时按 UPSCALE 类型写 0、DENOISE 写 3。 */
    var noiseField: String? = null

    /** 响应形态：`bytes` / `json-base64` / `json-url`。 */
    var response: String = "bytes"

    /** JSON 响应中取值的路径（点号分隔，如 `data.image`）；`json-base64`/`json-url` 必填。 */
    var responsePath: String = "image"

    /** 额外请求头（如鉴权）。 */
    var headers: MutableMap<String, String> = mutableMapOf()

    /** 单次请求超时（毫秒），0 = 用 provider 级 [ExternalProviderProperties.timeoutMs]。 */
    var timeoutMs: Long = 0
}

/** 一个外部应用实例的配置。 */
class ExternalProviderProperties {
    /** 唯一 id（小写字母/数字/中划线），如 `waifu2x-141`。 */
    var id: String = ""

    var kind: ProviderKind = ProviderKind.GENERIC_JSON

    /** 应用根地址或完整提交地址，如 `http://192.0.2.10:9000/` 或 `.../api/upscale`。 */
    var baseUrl: String = ""

    /** 支持的 [ProcessingType]；空 = 不路由（显式声明优先，避免误用）。 */
    var capabilities: MutableList<ProcessingType> = mutableListOf()

    /** 同能力多 provider 的优先级：小者优先；缺失按 100。 */
    var priority: Int = 100

    /** 单页业务超时（毫秒），默认 2 分钟。 */
    var timeoutMs: Long = 120_000

    /** 健康探测地址（GET）；空 = 用 baseUrl 根路径探测。 */
    var healthUrl: String? = null

    var request: ProviderRequestProperties = ProviderRequestProperties()
}

/** 绑定 `anotherviewer.processing.providers` 列表；只读装配期缓存，热更新走重启。 */
@Component
@ConfigurationProperties(prefix = "anotherviewer.processing")
class ProcessingProvidersProperties {
    var providers: MutableList<ExternalProviderProperties> = mutableListOf()
}

/** provider 对外展示信息（GET /api/v1/process/providers）。 */
data class ProviderInfo(
    val id: String,
    val kind: String,
    val baseUrl: String,
    val capabilities: List<String>,
    val priority: Int,
    val available: Boolean,
    val lastError: String? = null,
)

/** 主动探测结果（POST /api/v1/process/providers/{id}/probe）。 */
data class ProviderProbeResult(
    val id: String,
    val ok: Boolean,
    val latencyMs: Long,
    val statusCode: Int? = null,
    val message: String? = null,
)

/**
 * 处理能力目录：装配期由 [ProcessingProviderRegistry] 实现。
 * [com.hippo.anotherviewer.web.processing.ImageProcessingService] 通过它取 processor 列表，
 * 不再直接依赖 Spring 收集的 `List<ImageProcessor>`（内置 EntryPoint/Noop 仍由 Spring 注入并透传）。
 */
interface ProcessingProviderCatalog {
    /** 全部可用处理器：Spring 注入的内置实现 + 配置生成的外部实现（按 priority 排序）。 */
    fun processors(): List<ImageProcessor>

    /** 展示用 provider 视图（含内置 EntryPoint/Noop）。 */
    fun infos(): List<ProviderInfo>

    /** 主动探测指定 provider；未知 id 返回 ok=false。 */
    fun probe(id: String): ProviderProbeResult
}
