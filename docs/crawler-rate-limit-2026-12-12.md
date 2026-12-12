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

## 2. 两级节奏

| 级别 | 覆盖请求 | 默认间隔 | 抖动 |
| --- | --- | --- | --- |
| 页面级 | 列表页、详情页、页预览页（EH 文档页 HTML） | 3s | 0–2s 随机 |
| 画廊级 | 「开始下载下一个画廊」（批量下载摊平） | 30s | 0–10s 随机 |

- 页面级实际间隔 3–5s；画廊级实际 30–40s。用户明确「一分钟一个都能接受」，
  这里取更积极的 25–33 画廊/小时，同时保留真人随机性。
- 图片 CDN 字节流不在总闸内：浏览器并发加载图片本就是正常行为，且 CDN
  域的风控独立；图片下载仍受既有的 3 并发 + 失败退避约束。
- 所有参数都可在 `application.yml`（或 `--anotherviewer.crawler.*`）调整，
  无需改代码。

## 3. 接入点

- `GalleryLookupService`：详情（含详情缓存 miss、强制刷新、`bestEffortDetail`）、
  页预览 URL（首页 `previewSet` 与多页画廊 `?p=N` 分支）、页面 URL 抓取。
- `SubscriptionRefreshService`：订阅列表逐页。
- `SubscriptionBackfillService`：历史追补逐页（另保留原有 5s/页 的额外慢速
  节拍，两者叠加更保守）。
- `DownloadService`：开始新画廊前过画廊级闸；页数/页 URL 抓取经
  `GalleryLookupService` 自动过页面级闸。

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
| `list_page` | 列表页抓取结果 | ruleId、url、items、gids[]、backfill |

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
