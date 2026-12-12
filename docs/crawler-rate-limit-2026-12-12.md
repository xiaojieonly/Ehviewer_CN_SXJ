# 抓取速率治理与本地审计流水（2026-12-12）

> 目标：让 EH 抓取尽可能贴近真人浏览节奏，降低 IP 风控/封禁概率；每次抓取
> 都落本地 JSONL 审计流水，事后可 review「何时、抓了什么、节奏多快、结果」。

## 1. 为什么需要总闸

2026-12-10/11 两次 IP 封禁的复盘结论：

- 单靠「每任务并发上限」（3 画廊 × 3 图片页）挡不住**跨任务叠加**：下载、
  订阅刷新、历史追补同时跑时会叠出远超真人的页面请求频率。
- EH 的限流按来源 IP 的频率判定，**持续高频 = 封禁**；固定周期也不行，真人
  的请求间隔有随机性。

因此新增**进程级共享**的速率总闸 `EhTrafficGovernor`：所有发往 EH 文档页
（列表页/详情页/页预览页）的请求统一排队放行，跨任务、跨订阅、跨接口。

## 2. 三级节奏

| 级别 | 覆盖请求 | 默认间隔 | 抖动 |
| --- | --- | --- | --- |
| 页面级 | 列表页、详情页、页预览页（EH 文档页 HTML） | 3s | 0–2s 随机 |
| 画廊级 | 「开始下载下一个画廊」（批量下载摊平） | 30s | 0–10s 随机 |
| 图片级 | 每张图片字节流（EH 图床 CDN） | 10s | 固定，无抖动 |

- 页面级实际间隔 3–5s；画廊级实际 30–40s。用户明确「一分钟一个都能接受」，
  这里取更积极的 25–33 画廊/小时，同时保留真人随机性。
- 图片级是 2026-12-12 风控升级后的追加约束：用户要求「下载先锁成 10 秒一张
  图片」，总闸按固定 10s/张放行（无抖动），下载吞吐固定约 6 张/分钟；与既有
  3 并发相互独立——并发池再大也受这张闸限制。
- 所有参数都可在 `application.yml`（或 `--anotherviewer.crawler.*`）调整，
  无需改代码。

## 3. 接入点

- `GalleryLookupService`：详情（含详情缓存 miss、强制刷新、`bestEffortDetail`）、
  页预览 URL（首页 `previewSet` 与多页画廊 `?p=N` 分支）、页面 URL 抓取。
- `SubscriptionRefreshService`：订阅列表逐页。
- `SubscriptionBackfillService`：历史追补逐页（另保留原有 5s/页 的额外慢速
  节拍，两者叠加更保守）。
- `DownloadService`：开始新画廊前过画廊级闸；页数/页 URL 抓取经
  `GalleryLookupService` 自动过页面级闸；每张图片字节流下载前过图片级闸
  （含 3 次重试的每一次）。

## 4. 审计流水

- 位置：`${anotherviewer.data-dir}/logs/crawl-audit-yyyy-MM-dd.jsonl`
  （默认 `/srv/anotherviewer/data/logs/`）。
- 格式：每行一个 JSON 对象，`ts`（ISO-8601 UTC）与 `event` 必有，其余按
  事件类型带字段；写失败只告警，绝不影响抓取主链路。
- 事件：

| event | 含义 | 关键字段 |
| --- | --- | --- |
| `page_request` | 放行一次 EH 页面请求 | kind(list/detail/preview/page/backfill_list/page_count/page_url)、gid、url、waitMs、intervalMs |
| `page_wait_interrupted` / `gallery_wait_interrupted` | 等待节流时被中断（停机/取消） | kind/gid |
| `gallery_start` | 开始一个画廊下载 | gid、waitMs、intervalMs |
| `gallery_download_start` / `gallery_download_end` | 下载任务生命周期 | gid、taskId |
| `image_request` | 放行一次图片字节流请求 | gid、url、waitMs、intervalMs |
| `image_wait_interrupted` | 图片节流等待被中断 | gid、url |
| `list_page` | 列表页抓取结果 | ruleId、url、items、gids[]、backfill |
| `list_item` | 列表页每条候选的完整元数据快照（筛选前记录） | ruleId、gid、token、title、titleJpn、category、posted、uploader、rating、pages、language、tags[]、url |
| `gallery_detail` | 详情页解析结果快照 | gid、title、tags[]（ns:tag）、size、favoriteCount、torrentCount、pages、url |
| `raw_page` | 原始 HTML 归档 | kind(detail/list/page/preview)、gid、url、path、bytes |

- Review 示例：

```bash
LOG=/srv/anotherviewer/data/logs/crawl-audit-$(date +%F).jsonl
# 今天抓了多少页、按 kind 统计
jq -r 'select(.event=="page_request") | .kind' "$LOG" | sort | uniq -c
# 每次页面请求的实际间隔（秒），看是否真按节奏来
jq -r 'select(.event=="page_request") | [.ts,.kind,.gid,.waitMs] | @tsv' "$LOG" | head -50
# 某个画廊的完整抓取轨迹
jq -c 'select(.gid==1234567)' "$LOG"
# 抓了哪些列表页、结果数量
jq -c 'select(.event=="list_page") | {ts,ruleId,items,url}' "$LOG"
```

### 4.1 完整内容快照与原始 HTML 归档

- 列表页每条候选在**筛选前**落一条 `list_item`（含 simpleTags/标题/页数等），
  之后即使被规则拒掉也能在本地复盘中看到，换规则重筛不必再拉列表。
- 详情页解析成功落一条 `gallery_detail`（含标签组、收藏数、大小等）。
- 原始 HTML 归档：`${anotherviewer.data-dir}/logs/crawl-raw/yyyy-MM-dd/<epochMs>-<kind>-<gid>.html`，
  只归档 e-hentai/exhentai 的 GET text/html 响应（列表/详情/页预览），单页上限 8MB。
- 开关（`application.yml`）：

```yaml
anotherviewer:
  crawler:
    raw-html: true          # 原始 HTML 归档；false 关闭
    raw-dir: ${anotherviewer.data-dir}/logs/crawl-raw
```

- 体积参考：列表页 60–120KB、详情页 80–200KB、页预览 ~60KB/页；按 3–5s/页的节奏，
  满负荷约 1–2GB/天，NVMe 上可按周归档。关闭 `raw-html` 后仅保留 JSONL 快照
  （单条约 1–3KB）。
- 复盘示例：

```bash
LOG=/srv/anotherviewer/data/logs/crawl-audit-$(date +%F).jsonl
# 某规则今天抓到的候选（标题 + 标签 + 页数）
jq -r 'select(.event=="list_item" and .ruleId==7) | [.gid,.title,(.tags|join(","))] | @tsv' "$LOG" | head
# 详情快照
jq -c 'select(.event=="gallery_detail") | {gid,title,size,favoriteCount,tags}' "$LOG" | head -3
# 原始 HTML 归档清单（按天）
find /srv/anotherviewer/data/logs/crawl-raw -name '*.html' | tail
```

### 4.2 日志按自然天分文件（便于 LLM/人工按天审查）

四类日志全部按自然天切分，命名统一带日期，取某一天直接按后缀找文件：

| 日志 | 路径 | 切分方式 |
| --- | --- | --- |
| 应用日志 | `${anotherviewer.data-dir}/logs/server-yyyy-MM-dd.log` | `logback-spring.xml` 日滚动，不压缩 |
| 抓取审计 | `${anotherviewer.data-dir}/logs/crawl-audit-yyyy-MM-dd.jsonl` | 写日志时按 `LocalDate.now()` 换文件 |
| 原始 HTML | `${anotherviewer.data-dir}/logs/crawl-raw/yyyy-MM-dd/` | 落盘时按日期建目录 |
| 访问日志 | `${anotherviewer.data-dir}/logs/access.yyyy-MM-dd.log` | Tomcat accesslog 日滚动 |

- 统一保留上限 90 天：应用日志由 logback `maxHistory` 清理；访问日志由 Tomcat `max-days` 清理；
  审计 JSONL 与原始 HTML 由 `LogRetentionService` 每天 03:30（及启动时）删除 90 天前的按天产物。
  保留期可通过 `anotherviewer.logs.retention-days` 调整。
- 给 LLM 做单日审查时，把当天三类文件一起给它即可：

```bash
D=2026-12-12
DATA=/srv/anotherviewer/data/logs
cat "$DATA/server-$D.log" "$DATA/crawl-audit-$D.jsonl"   # 文本 + 结构化事件
find "$DATA/crawl-raw/$D" -name '*.html' | wc -l         # 当天归档页数
```

- 零点切换是无损的：应用日志由 logback 在跨天首条日志时切到新文件；审计 JSONL 同理；
  HTML 目录按写入时刻日期建目录，不存在跨天混写。

## 5. 封禁协同

- 总闸不替代 `EhAvailabilityService`：EH 判定 DOWN（含封禁）时调用方照旧
  短路，不发任何请求；下载任务退回 `state=0`，封禁到期自动续跑。
- 封禁页识别、`bannedUntil`、续跑逻辑见 2026-12-10/11 的提交与
  `docs/handoff-2026-12-10.md` 相关段落。

## 6. 调参建议

- 平台侧出现 509/封禁迹象：先加 `gallery-interval-ms`，再加 `page-interval-ms`，
  最后才考虑降 `max-concurrent-galleries`。
- 希望更快：最多把页面间隔降到 ~2s、画廊间隔降到 ~20s，不建议再低；间隔
  低于 2s 时连续几十页就会重新触发风控。
- 审计日志按天分文件、无自动清理：需要长期保留时按 `find -mtime` 定期归档。
