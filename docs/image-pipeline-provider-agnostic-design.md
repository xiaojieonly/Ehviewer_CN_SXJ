# 图片处理管线：Provider 无关设计评估

> 结论先行：**不要为每家模型厂商写业务代码，也不要绑定某一家聚合网关**。推荐"自有窄端口（Port）+
> OpenAI-compatible 线协议 + 可选 LiteLLM 自托管网关"的三段式：业务只依赖 `VisionProvider` 接口，
> 默认走 LiteLLM（或任何 OpenAI 兼容端点），本地预处理与结果持久化全部留在平台内。这样换 provider
> 只改配置，不改管线。

## 1. 问题与假设

"接入不特定提供商的图片处理"在本平台的语境下，通常包含两类任务：

| 类型 | 例子 | 特点 |
|---|---|---|
| 确定性本地处理 | 解码、EXIF 剥离、旋转矫正、缩放/转码、缩略图、pHash 去重、颜色统计 | 无外部依赖，永远本地做 |
| 模型推理 | 画面描述、标签分类、NSFW/内容审核、OCR/翻译、质量评分、相似图 embedding、超分/修复 | provider 相关，需抽象与路由 |

假设：

- 平台（`anotherviewer-web`，Spring Boot 3.4.5 / Kotlin / SQLite）是唯一执行方；Android 端只消费结果。
- 单用户自部署，预算敏感，图片是成人向内容，**隐私与合规优先于模型榜单分数**。
- provider 集合会变（OpenAI/Anthropic/Gemini/Azure/Bedrock/OpenRouter/自建 vLLM/Ollama/ComfyUI），
  不允许每次新增都改业务代码。
- 任务异步、可重试、可幂等；失败不能拖垮下载主链路。

如果实际需求只是"缩略图/转码/压缩"，则 §3 之后只需保留本地预处理层，模型推理层可以整体不做。

## 2. 方案对比

| 方案 | 优点 | 缺点 | 适用 |
|---|---|---|---|
| A. 每家 SDK 直连（openai-java、anthropic-sdk、google-genai…） | 全功能、低延迟、无中间层 | N 套鉴权/重试/错误映射；schema 漂移；升级成本高；密钥分散 | 只锁定 1-2 家且长期不变 |
| B. 自建窄 Port + OpenAI-compatible HTTP 线协议 | 一套 schema；绝大多数 provider 可被 OpenAI 兼容层覆盖；无额外服务 | 仍需处理各 provider 的鉴权与能力差异；OpenAI 兼容并不等于能力等价 | **默认推荐** |
| C. 自托管 LiteLLM 网关 | 140+ provider/2500+ 模型；统一 OpenAI 接口；fallback、成本追踪、虚拟 key、缓存、限流；MIT | 多一个 Python 服务要运维；版本升级有滞后；故障域增加 | **推荐作为默认后端**（B 的传输层） |
| D. OpenRouter 托管聚合 | 一个 key、模型覆盖广、按量计费、上手最快 | 数据出境、外部依赖、加价/手续费、无法私有化 | 快速验证/临时任务 |
| E. LangChain/LlamaIndex 等应用层抽象 | 生态全、RAG 方便 | 抽象层重、调试黑盒、JVM 侧不自然；并非网关 | 不推荐作为基础设施 |

调研支撑：LiteLLM 官方文档给出 vision 的统一 `image_url` 形态与 `supports_vision()` 能力探测
（[docs.litellm.ai](https://docs.litellm.ai/docs/completion/vision)）；OpenRouter 提供统一多模态
输入（`image_url` 支持 URL 与 base64，[openrouter.ai](https://openrouter.ai/docs/guides/overview/multimodal/overview)）；
多模型 API 的实践共识是"统一传输层，但为 tools/reasoning/images 保留显式适配器，不要抹平能力差异"
（[qveris.ai](https://qveris.ai/guides/multi-model-ai-api)）；聚合网关与自建路由的取舍（加价、延迟、
依赖 vs 控制力）在 2026 年的对比中反复出现（[internative.net](https://internative.net/insights/blog/openai-vs-anthropic-vs-google-2026-enterprise-llm)）。

## 3. 推荐架构

```
┌───────────────────────── anotherviewer-web ─────────────────────────┐
│  JobService / ProcessingService（现有异步任务 + TTL + 重试）          │
│        │                                                            │
│        ▼                                                            │
│  ImagePipeline（新，包 com.hippo.anotherviewer.web.vision）          │
│    ├─ Stage 1: LocalPreprocess   解码守卫/EXIF/方向/缩放/转码/pHash   │
│    ├─ Stage 2: TaskPlanner       任务类型 → 能力需求 → 路由策略       │
│    ├─ Stage 3: VisionPort        interface VisionProvider            │
│    │      ├─ OpenAiCompatibleProvider（默认，HTTP）                  │
│    │      ├─ AnthropicProvider / GeminiProvider（可选薄适配）         │
│    │      └─ ComfyUIProvider（生成/修复类，可选）                     │
│    ├─ Stage 4: Validator         结构化输出校验 + 置信度阈值          │
│    └─ Stage 5: ResultStore        结果表 + 内容哈希缓存 + 审计事件    │
│        │                                                            │
│        └────────────► LiteLLM Proxy（可选 sidecar，统一出口/兜底/计费）│
└─────────────────────────────────────────────────────────────────────┘
```

边界原则：

- **业务只认 Port**：`VisionProvider` 不出现任何厂商类型；provider 选择、fallback、预算都在 Port 之后。
- **线协议固定为 OpenAI-compatible**：`POST {baseUrl}/chat/completions`，`messages[].content` 里
  `{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,...","format":"image/jpeg"}}`。
  这是 LiteLLM、OpenRouter、Azure OpenAI、Ollama、vLLM 的公共子集；Anthropic/Gemini 由 LiteLLM 翻译，
  或写 20 行的薄适配器。
- **能力差异显式化**：`supports(capability)` 返回能力矩阵，而不是"都支持"。例如部分模型不支持
  multi-image、structured output、detail 参数、>20MB 输入；路由时按能力过滤。

## 4. 端口与数据结构

```kotlin
// com.hippo.anotherviewer.web.vision

enum class Capability { DESCRIBE, CLASSIFY, TAG, OCR, MODERATE, EMBED, UPSCALE }

data class VisionImage(
    val bytes: ByteArray? = null,      // 本地读取，默认发 base64（不外泄内部 URL）
    val mime: String = "image/jpeg",
    val width: Int, val height: Int,
    val sha256: String,                 // 内容寻址/缓存键
)

data class VisionRequest(
    val task: Capability,
    val images: List<VisionImage>,      // 单图默认；multi-image 需 provider 能力允许
    val promptVersion: String,          // 例如 "desc.v3" / "tag.nsfw.v2"
    val schema: String? = null,         // 期望 JSON schema（结构化输出）
    val maxOutputTokens: Int = 512,
    val temperature: Double = 0.0,
    val budget: CostBudget? = null,     // 单任务上限（复用 TriageBudgetService 思路）
)

data class VisionResult(
    val output: String,                 // 已校验的 JSON 或纯文本
    val parsed: Map<String, Any>? = null,
    val provider: String, val model: String,
    val usage: Usage, val latencyMs: Long,
)

interface VisionProvider {
    val name: String
    fun capabilities(): Set<Capability>
    fun health(): ProviderHealth
    fun invoke(req: VisionRequest): VisionResult   // 抛 VisionException（分类：auth/rate/input/upstream）
}
```

Provider 配置（`application.yml` 或 DB 表 `vision_provider`，推荐 DB 便于热更）：

```yaml
anotherviewer:
  vision:
    enabled: true
    default-route: cheap           # cheap | quality | fastest
    cache-ttl-hours: 720
    providers:
      - name: litellm
        base-url: http://127.0.0.1:4000/v1
        api-key: ${LITELLM_KEY}
        models: { cheap: gpt-4o-mini-vision, quality: claude-sonnet, embed: bge-m3 }
        capabilities: [DESCRIBE, CLASSIFY, TAG, OCR, MODERATE]
      - name: ollama
        base-url: http://127.0.0.1:11434/v1
        models: { cheap: qwen2.5-vl:7b }
        capabilities: [DESCRIBE, CLASSIFY, OCR]
    routes:
      cheap: [litellm, ollama]
      quality: [litellm]
```

## 5. 队列、重试与限流

复用现有异步设施，不新造调度器：

1. **接入点**：下载完成（`download.done` 事件）、手动 API（`POST /ai/vision/jobs`）、订阅规则命中后按需触发。
2. **任务粒度**：`(gid, page, task, promptVersion)` 一行任务；批量任务拆成 N 行，避免单任务超时。
3. **重试**：仅对 429/5xx/超时重试，指数退避 + 抖动（1s→2s→4s，最多 3 次）；401/403/400 不重试，
   记 `vision.provider.auth_failed` 并熔断该 provider 5 分钟。
4. **限流**：每 provider 令牌桶（RPM/并发），全局并发沿用 `processing.concurrency`；下载主链路优先级
   高于视觉任务（视觉任务只在下载空闲槽位跑）。
5. **成本闸门**：任务开始前估算 `图片数 × 单价`，超预算转 `SKIPPED(budget)`，绝不"先扣费再报错"。
6. **失败隔离**：单条图片失败不影响同批其他图片；失败进死信表，AI API 可查询重试。

## 6. 缓存与幂等

- 缓存键 = `sha256(图片字节) + task + model + promptVersion + schemaVersion`；命中直接返回，成本为 0。
  图片字节取自已下载文件，不依赖 URL（URL 会过期/带 passkey）。
- 结果表：

```sql
CREATE TABLE vision_result (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  gid INTEGER, page INTEGER,
  image_sha256 TEXT NOT NULL,
  task TEXT NOT NULL, prompt_version TEXT NOT NULL,
  provider TEXT, model TEXT,
  status TEXT NOT NULL,             -- ok|failed|skipped
  output TEXT, parsed TEXT,
  confidence REAL, cost_micros INTEGER, latency_ms INTEGER,
  created_at INTEGER NOT NULL,
  UNIQUE(image_sha256, task, model, prompt_version)
);
```

- 幂等：同一 `(gid,page,task,promptVersion)` 重复提交返回已有 job/结果，不重复计费。

## 7. 本地预处理（永远在平台内）

- **解码守卫**：限制像素总量（如 ≤ 50MP）与文件大小，防解压炸弹；只接受 JPEG/PNG/WebP/GIF 首帧。
- **EXIF 处理**：按 orientation 旋转后**剥离全部 EXIF**（含 GPS、设备号），再送 provider。
- **尺寸/格式**：长边缩到 1024–1568（按任务：描述/审核 1024，OCR 1568），统一转 JPEG q=85 或 WebP；
  避免超过 provider 的 20MB/8000px 限制。
- **pHash**：算 64-bit 感知哈希，近似重复图直接复用结果（同一画廊重复页、跨画廊转载）。
- **敏感预处理**：可选先跑本地 NSFW 模型（如 NSFWJS/OpenNSFW2），命中后按策略"跳过、模糊后送审、只送
  非敏感区域"——避免把成人内容无必要地送给第三方。

## 8. 安全、隐私与合规

| 风险 | 控制 |
|---|---|
| 内部 URL/passkey 泄露 | 默认发 base64；绝不把带 `?p=` 的图床 URL 交给 provider；如必须 URL，用 5 分钟签名内网地址 |
| 数据留存/训练 | 选支持 ZDR/不训练的端点（OpenRouter 可按 provider 设 ZDR；自建 Ollama/vLLM 完全本地）；配置里标注 `data-policy: zero-retention`，路由时优先 |
| 密钥管理 | 只存环境变量/`security.key` 加密；日志脱敏（见日志设计 §2.2）；AI API 不回显 token |
| 内容合规 | 成人内容只在私有部署使用；对公网 API 默认关闭 `MODERATE` 之外的图像外发，需显式开关 |
| 提示注入 | 图片内文字不进入系统提示；模型输出只按 schema 解析，不执行；OCR 结果做长度/字符集限制 |
| 资源耗尽 | 并发上限、单任务 TTL、单日预算、死信队列 |

## 9. 观测与对 Agent 暴露

沿用 `docs/logging-ai-api-design.md` 的 traceId/audit_event：

- 每个 vision job 一条 `vision.job` 事件（provider/model/task/cost/latency/outcome），`/ai/events` 可查。
- 指标：每 provider 的成功率、p95 延迟、每千图成本、缓存命中率、熔断次数。
- AI API（与日志/下载 API 同 token 体系）：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/ai/vision/jobs` | 提交任务（gid/page/task/promptVersion/dryRun） |
| GET | `/ai/vision/jobs/{id}` | 状态/结果/成本 |
| GET | `/ai/vision/results?gid=&task=` | 查已有结果 |
| GET | `/ai/vision/providers` | 能力矩阵与健康 |
| POST | `/ai/vision/providers/{name}/probe` | 主动探测（admin） |

外部 Agent 可自行决定"先搜图 → 调 vision job → 根据结果决定下载"，平台不内置 LLM 判断逻辑。

## 10. 评测与选型方法（避免拍脑袋）

1. **金标集**：200–500 张覆盖各画风/分辨率/语言，人工标注描述/标签/NSFW 标签。
2. **指标**：标签 F1、描述人工 1–5 分抽样、OCR 字错率（CER）、NSFW 召回（宁可误杀）、单图成本、p95 延迟。
3. **对比**：同一 promptVersion + schema 下，至少 2 家 provider × 2 档模型（cheap/quality）。
4. **回归**：prompt/schema 版本升级必须跑金标集，指标下降 >5% 阻止上线。
5. **在线 A/B**：按 `gid % 100` 分流，记录 `vision_result.provider`，两周后按成本/质量决策。

## 11. 部署形态（针对 141 单机）

```yaml
# docker-compose.litellm.yml（可选，不启用则直连任何 OpenAI 兼容端点）
services:
  litellm:
    image: ghcr.io/berriai/litellm:main-stable
    ports: ["127.0.0.1:4000:4000"]
    volumes: ["./litellm-config.yaml:/app/config.yaml:ro"]
    command: ["--config", "/app/config.yaml", "--port", "4000"]
    environment:
      OPENAI_API_KEY: ${OPENAI_API_KEY}
      ANTHROPIC_API_KEY: ${ANTHROPIC_API_KEY}
      LITELLM_MASTER_KEY: ${LITELLM_MASTER_KEY}
```

- 只监听 `127.0.0.1:4000`，由 `anotherviewer-web` 内网调用；不暴露公网。
- 离线/无外网时可完全切到 Ollama/vLLM（同一 OpenAI 兼容线协议），管线代码零改动。
- 资源：LiteLLM 约 200–400MB 内存；Ollama 7B 视觉模型需 6–8GB 显存/内存，按机器能力选。

## 12. 路线图

| 阶段 | 内容 | 验收 |
|---|---|---|
| V0（1 天） | 本地预处理（解码守卫/EXIF/缩放/pHash）+ 结果表 + 缓存 | 同一图片二次处理 0 成本；EXIF 不残留 |
| V1（2 天） | `VisionProvider` + OpenAI-compatible 适配器 + 配置化 provider + 单 provider 打通 | 换 base-url/key 即换 provider |
| V2（2 天） | JobService 接入（异步/重试/限流/预算）+ `vision.*` 审计事件 + `/ai/vision/*` | 429/5xx 自动退避；预算超限 SKIPPED |
| V3（2 天） | LiteLLM sidecar + fallback + 成本统计 + 金标集评测 + 在线 A/B | 金标集报告；fallback 演练通过 |

## 13. 风险与备选

| 风险 | 缓解 |
|---|---|
| LiteLLM 版本滞后新模型 | 保留直连适配器；任何 OpenAI 兼容端点可替换 |
| provider 能力差异（multi-image、structured output） | 能力矩阵 + 路由过滤 + 单图默认 |
| 成人内容外发争议 | 默认 base64 + 本地 NSFW 预筛 + 优先 ZDR/自建 |
| 成本失控 | 预算闸门 + 缓存 + 缩图 + 金标集选便宜模型 |
| SQLite 结果表膨胀 | 按 `created_at` 90 天清理；大图结果只存 parsed JSON 不存原图 |

## 14. 附录：示例调用

```bash
# 提交一个"描述"任务（dryRun 只估算成本）
curl -s -X POST http://127.0.0.1:8081/api/v1/ai/vision/jobs \
  -H 'Authorization: Bearer avai_...' -H 'Content-Type: application/json' \
  -d '{"gid":3616168,"page":1,"task":"DESCRIBE","promptVersion":"desc.v1","dryRun":true}'

# 查询结果
curl -s http://127.0.0.1:8081/api/v1/ai/vision/jobs/42 -H 'Authorization: Bearer avai_...'
```

```json
{
  "ok": true,
  "data": {
    "jobId": 42, "status": "ok",
    "provider": "litellm", "model": "gpt-4o-mini-vision",
    "parsed": {"scene": "indoor", "characters": 2, "nsfw": false},
    "costMicros": 1200, "latencyMs": 1830, "cached": false
  }
}
```
