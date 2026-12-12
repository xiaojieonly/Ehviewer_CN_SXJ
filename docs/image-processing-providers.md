# 图片处理 Provider：配置驱动接入与运维手册

> 适用版本：`anotherviewer-web`（Spring Boot 3.4.5 / Kotlin）。
> 契约与实现位置：
> - 配置与数据类：`anotherviewer-web/src/main/java/com/hippo/anotherviewer/web/processing/providers/ProcessingProviders.kt`
> - 目录实现：同包的 `ProcessingProviderRegistry`（装配期由 Spring 注入的 `ProcessingProviderCatalog`）
> - 消费方：`processing/ImageProcessingService.kt`、管理 API `api/ProcessingProviderController.kt`

## 1. 为什么做成配置驱动

图片增强/抠图的外部长跑应用（自部署 waifu2x-ncnn-vulkan、Real-ESRGAN、rembg 等）有两类变化：

1. **部署变化**：换机器、换端口、加一台 GPU 机，或者同一能力想挂多个实例做优先级/兜底；
2. **协议变化**：有的服务是 `multipart/form-data` 进、图片字节出；有的是 JSON + base64 进、
   JSON 里给 base64 或下载 URL。

如果每接一个应用都写一个 `ImageProcessor` 子类并改 Spring 装配，业务代码会被这些变化反复穿透。
本方案把"应用怎么调"降级成**配置**：业务侧只认 `ProcessingProviderCatalog` 接口
（`processors()` / `infos()` / `probe(id)`），能力路由仍由 `ImageProcessingService` 负责；
新增一个外部应用 = 在 YAML 加一段 `providers` + 重启，不改 Kotlin 代码。

设计边界：

- 配置在**装配期**读入并缓存（`ProcessingProvidersProperties` 绑定
  `anotherviewer.processing.providers`），**改配置必须重启**，不做热更新；
- `capabilities` 决定路由可见性，**空列表 = 不参与路由**（显式声明优先，避免误用）；
- 同能力多 provider 按 `priority` 升序（小者优先），由 registry 统一排序后交给
  `ImageProcessingService`；
- 外部应用的鉴权、超时、响应形态都在 provider 条目内声明，不散落在业务代码里。

## 2. YAML 配置示例

配置挂载在现有 `anotherviewer.processing` 前缀下（与 `concurrency` / `task-ttl-ms` 同级）。
Spring Boot 宽松绑定：字段用 kebab-case 书写。

```yaml
anotherviewer:
  processing:
    # ... 现有 concurrency / task-ttl-ms / max-tasks / automation 不变 ...
    providers:
      # 1) 自部署 waifu2x-ncnn-vulkan 的 HTTP 封装：
      #    multipart 上传图片，响应体直接是处理后的图片字节。
      - id: waifu2x-141
        kind: WAIFU2X
        base-url: http://192.0.2.10:9000/api/upscale
        capabilities: [UPSCALE_2X, UPSCALE_4X, DENOISE_UPSCALE]
        priority: 10
        timeout-ms: 120000
        health-url: http://192.0.2.10:9000/health
        request:
          method: POST
          encoding: multipart
          image-field: file
          fields:
            model: models-cunet
            format: png
            tile_size: "0"
          scale-field: scale        # 任务类型 → 2（UPSCALE_2X）或 4（UPSCALE_4X）
          noise-field: noise        # UPSCALE_* → 0；DENOISE* → 3
          response: bytes

      # 2) 通用 JSON（rembg / remove.bg 风格）：
      #    base64 放进 JSON 字段，结果 base64 也在 JSON 里，用 response-path 取值。
      - id: rembg
        kind: GENERIC_JSON
        base-url: http://192.0.2.10:7000/api/remove
        capabilities: [REMOVE_BG]
        priority: 50
        timeout-ms: 60000
        request:
          encoding: base64-json
          image-field: image
          fields:
            model: isnet-general-use
            return_mask: "false"
          response: json-base64
          response-path: data.image
          headers:
            X-Api-Key: ${REMBG_API_KEY:}
```

> 外部化配置可用 `--spring.config.additional-location=file:./providers.yml` 单独放；
> 环境变量覆盖示例：`ANOTHERVIEWER_PROCESSING_PROVIDERS_0_BASE_URL=http://...`。
> **不要把 EntryPoint 凭据写进这里**（见 §6）。

## 3. 字段表

### 3.1 Provider 顶层

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `id` | string | 必填 | 唯一 id（小写字母/数字/中划线），如 `waifu2x-141`；API 与 `probe` 用它定位 |
| `kind` | enum | `GENERIC_JSON` | 调用协议：`WAIFU2X`（waifu2x HTTP 封装）或 `GENERIC_JSON`（模板化 JSON/表单） |
| `base-url` | string | 必填 | 应用根地址或完整提交地址，如 `http://host:9000/` 或 `.../api/upscale` |
| `capabilities` | enum 列表 | `[]` | 支持的 `ProcessingType`；**空 = 不路由** |
| `priority` | int | `100` | 同能力排序，小者优先 |
| `timeout-ms` | long | `120000` | 单页业务超时；页级超时按失败计入 `failedPages` |
| `health-url` | string? | `null` | `probe` 的 GET 地址；空 = 用 `base-url` 根路径探测 |
| `request` | object | 见下 | 请求/响应模板 |

### 3.2 `request.*`

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `method` | string | `POST` | 提交方法 |
| `encoding` | string | `multipart` | `multipart`（`multipart/form-data`，图片字段 `image-field`）或 `base64-json`（`application/json`，base64 放 `image-field`） |
| `image-field` | string | `file` | 图片字段名（multipart 的 file part / JSON 的 base64 字段） |
| `fields` | map | `{}` | 附加静态字段（表单值或 JSON 标量），如 `{"model":"x4plus"}` |
| `scale-field` | string? | `null` | 非空时按任务类型写 `2`/`4` |
| `noise-field` | string? | `null` | 非空时 `UPSCALE*` 写 `0`、`DENOISE*` 写 `3` |
| `response` | string | `bytes` | 响应形态：`bytes`（图片二进制）、`json-base64`（JSON 里 base64 字符串）、`json-url`（JSON 里可下载 URL，需跟随 302） |
| `response-path` | string | `image` | JSON 取值的点号路径，如 `data.image`；`json-base64`/`json-url` 必填 |
| `headers` | map | `{}` | 额外请求头（鉴权等） |
| `timeout-ms` | long | `0` | 单次请求超时；`0` = 用 provider 级 `timeout-ms` |

## 4. `ProcessingType` ↔ capability 映射

`capabilities` 里写的是 `ProcessingType` 枚举名（建议全大写；Boot 宽松绑定也接受 kebab-case）。
路由只按枚举，不按字符串猜语义：

| capability（枚举） | 语义 | 典型对外能力 |
|---|---|---|
| `UPSCALE_2X` | 2 倍超分 | waifu2x/Real-ESRGAN 2x |
| `UPSCALE_4X` | 4 倍超分 | 4x 模型；不支持就不要声明 |
| `DENOISE` | 仅降噪 | 降噪档位一般走 `noise-field` |
| `DENOISE_UPSCALE` | 降噪 + 超分 | 一条请求内完成 |
| `REMOVE_BG` | 去背景 | rembg / remove.bg 类服务 |

路由规则（`ImageProcessingService.selectProcessor`）：

1. 取 registry 返回的处理器列表（按 `priority` 升序）；
2. 选第一个 `isAvailable() == true` 且 `type in capabilities` 的处理器；
3. 内置 `noop` 声明支持全部类型并恒可用，因此**只要目录正常装配，就不会出现无处理器**；
4. 找不到 → 提交阶段抛 `IllegalStateException("No available processor for type ...")`，
   控制器映射为 HTTP 503 + `PROCESSOR_UNAVAILABLE`（见 §7）。

## 5. API 与 curl

服务默认 `http://127.0.0.1:8080`。若开启了登录（`require_auth=true`），所有请求带
`Authorization: Bearer <token>`；token 从 `POST /api/v1/auth/login` 获取：

```bash
BASE=http://127.0.0.1:8080
TOKEN=$(curl -s -X POST $BASE/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"***"}' | jq -r .token)
AUTH="Authorization: Bearer $TOKEN"
```

### 5.1 列出 provider

```bash
curl -s $BASE/api/v1/process/providers -H "$AUTH" | jq
```

响应（统一 `{ok,data}` 信封；`data` 含内置 `entrypoint`/`noop` 与配置生成的外部 provider）：

```json
{
  "ok": true,
  "data": [
    {
      "id": "waifu2x-141",
      "kind": "WAIFU2X",
      "baseUrl": "http://192.0.2.10:9000/api/upscale",
      "capabilities": ["UPSCALE_2X", "UPSCALE_4X", "DENOISE_UPSCALE"],
      "priority": 10,
      "available": true,
      "lastError": null
    }
  ]
}
```

### 5.2 主动探测一个 provider

```bash
curl -s -X POST $BASE/api/v1/process/providers/waifu2x-141/probe -H "$AUTH" | jq
```

```json
{"ok": true, "data": {"id": "waifu2x-141", "ok": true, "latencyMs": 42, "statusCode": 200, "message": null}}
```

**未知 id 的选择（已由测试固化）**：HTTP **200** + 顶层 `ok=false` + `data.ok=false`，
不返回 404。原因：契约把"id 不存在"和"provider 存在但连不通"都表达为 `ProbeResult.ok=false`，
用 200 统一表达"探测完成但失败"，避免把网络故障误报成路由错误；`data.message` 由 registry 给出。

```json
{"ok": false, "data": {"id": "no-such-provider", "ok": false, "latencyMs": 0, "statusCode": null, "message": "unknown provider"}}
```

### 5.3 触发一次处理（现有入口）

```bash
curl -s -X POST $BASE/api/v1/process/gallery/123 -H "$AUTH" \
  -H 'Content-Type: application/json' \
  -d '{"type":"UPSCALE_2X","outputFormat":"png","quality":90}' | jq
```

```json
{"taskId": "proc-1a2b3c4d", "galleryId": 123, "totalPages": 12, "state": "PENDING"}
```

`type` 必须是 `ProcessingType` 枚举名；`outputFormat` 限定 `png/jpg/jpeg/webp`；`quality` 1–100。
处理产物写到 `{cachePath}/enhanced/{galleryId}/{page}.{outputFormat}`，
可通过图片代理的 `?enhanced=1` 读取。

进度/历史：

```bash
curl -s $BASE/api/v1/process/status/<taskId> -H "$AUTH" | jq
curl -s "$BASE/api/v1/process/history?page=0&size=20&state=FAILED" -H "$AUTH" | jq
```

## 6. 与内置 EntryPoint / Noop 的关系

| | 内置 EntryPoint | 配置生成的 provider |
|---|---|---|
| 位置 | 代码里的 `EntryPointProcessor`（`@Component`，id=`entrypoint`） | YAML `anotherviewer.processing.providers[]` |
| 凭据 | `ServerConfig` 表：`processing.entrypoint_url` / `processing.entrypoint_token`（`ServerConfigService.KEY_ENTRYPOINT_URL/TOKEN`），可在设置页/设置 API 配，token 服务端加密落盘 | 各 provider 的 `base-url` / `request.headers` |
| 能力 | `processing.type_mapping`（JSON）叠加内置默认表；无映射的类型对它不可见 | 显式 `capabilities` |
| 可用性 | 配置了 URL 即视为可用（不做网络探测），可达性在页级报 `EP_UNREACHABLE` | registry 汇总的 `available` / `lastError`；可用 `POST .../probe` 主动验证 |
| 管理 API | 出现在 `GET /api/v1/process/providers` 的 `infos()` 里 | 同左 |

要点：

- **EntryPoint 凭据不在这份列表里**，也不应写进 `providers` YAML；两者是并列的处理器来源，
  registry 的 `processors()` 会把 Spring 注入的内置实现与配置实现合并排序；
- `noop` 恒可用、支持全部类型，用于未接外部服务时的占位（产物=原图复制），不应删除；
- `probe` 只验证 provider 的 HTTP 可达性，不消耗图片、不触发任务。

## 7. 排障

### 7.1 `503 PROCESSOR_UNAVAILABLE`

```json
{"error":{"code":"PROCESSOR_UNAVAILABLE","message":"No available processor for type UPSCALE_2X","status":503,"traceId":"..."}}
```

含义：提交时 `selectProcessor(type)` 返回 null。按序检查：

1. `GET /api/v1/process/providers` 是否包含你配的 provider；没有 → YAML 前缀/缩进错
   （必须是 `anotherviewer.processing.providers`）、或**没重启**；
2. 对应 provider 的 `available` 是否 false，`lastError` 是否有值；用 `POST .../probe` 复测；
3. `capabilities` 是否包含请求的 `type`（空列表 = 不路由；`UPSCALE_2X` ≠ `UPSCALE_4X`）；
4. 连内置 `noop` 都不在列表里 → registry 装配异常，查启动日志里
   `ProcessingProviderCatalog` / 配置绑定相关报错。

### 7.2 `409 CONFLICT`

```json
{"error":{"code":"CONFLICT","message":"No pages to process for gallery 123: all 12 page(s) already processed","status":409,"traceId":"..."}}
```

含义：请求与服务端当前状态冲突（不是能力缺失）。常见两类：

- **D8 页级去重**后无剩余页：历史已完成页 ∪ 已有 `enhanced/{galleryId}/{page}.{format}` 产物；
  换 `type`/`outputFormat`，或清掉对应产物后重试；
- `POST /api/v1/process/retry/{taskId}` 重试一个非 `FAILED` 的任务。

### 7.3 `probe` 返回 `ok=false`（HTTP 200）

- `message`/`statusCode` 看是"未知 id"还是上游报错；
- 未知 id：拼写、是否重启、是否配在正确前缀下；
- 连不通：`base-url` 主机/端口/路径、`health-url` 是否指错、防火墙/反向代理、
  容器内 `127.0.0.1` 指向容器自身（要用宿主机 IP 或 compose 服务名）；
- `statusCode=401/403`：`request.headers` 里的鉴权头缺失或过期。

### 7.4 任务提交成功但页级失败

任务终态为 `FAILED`，`GET /api/v1/process/status/{taskId}` 的 `error` 与
`GET /api/v1/process/history` 的 `errorCode` 给首个失败原因：

| 机读码 | 来源 | 处理 |
|---|---|---|
| `EP_PROCESS_ERROR` | 输入图找不到（`Input image not found: gallery=... page=...`）或非 EntryPoint 异常 | 确认图已下载（下载目录索引 D18 / 缓存目录）、外部服务日志 |
| `EP_UNREACHABLE` | EntryPoint URL 未配置/连不上 | 检查 `processing.entrypoint_url` 与网络 |
| `EP_UNMAPPED` | 该类型没有 EntryPoint 映射 | 配 `processing.type_mapping`，或给外部 provider 声明该 capability |
| `EP_TIMEOUT` / `EP_FAILED` | EntryPoint 超时/终态失败 | 查上游任务；必要时调大 provider `timeout-ms` |
| `EP_CANCELLED` | 任务被取消 | 正常取消，不是故障 |

单页失败不影响同任务其他页；`processedPages` / `failedPages` 分别计数，
`POST /api/v1/process/retry/{taskId}` 只重跑失败页。

### 7.5 改了配置但行为没变

registry 在装配期缓存配置，**不支持热更新**：改 YAML 后必须重启进程。
另外确认 provider `id` 唯一（重复 id 的排序/探测行为未定义），
`request.fields` 的值需要字符串（数字也建议加引号）。

## 8. 未覆盖 / 后续

- 配置热更新、多实例健康加权、每 provider 并发/限流：当前不做，均由 registry/调度层后续扩展；
- `probe` 只做可达性，不做"上传一张图跑一次推理"的功能级自检；
- 管理 API 只读（列出/探测），新增/删除 provider 仍走配置文件 + 重启。
