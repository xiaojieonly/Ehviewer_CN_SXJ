# 自动追补（历史扫库 → 目标日期前批量下载）

> 2026-12-13。解决「规则生效前的历史缺口永远不会被常规刷新看到」的问题：订阅
> 刷新只看列表前几页，更早的作品必须靠追补从第 1 页往后翻，到目标日期为止。
>
> **定位：一次性补缺口，不进入日常维护。** 日常只有「刷新 + 下载」；target_date
> 是给特殊场景（例如长时间未刷新、恢复后要补一段历史）的一次性配置，跑完即结
> 束。以后再出现长间隔时，把 target_date 改成需要补到的日期、清掉该规则的 done
> 标记即可复用同一机制，不需要把日期写死进日常部署。

## 行为

- 调度器在**独立线程**（`subscription-backfill`）按自己的水位
  `subscription.backfill.sweep_interval_minutes`（默认 60 分钟）跑 sweep；与刷新
  解耦，避免刷新缩到 5 分钟时 sweep 首尾相接变成不间断抓取。
- sweep 遍历所有启用规则（id 升序），对每条规则调用
  `SubscriptionBackfillService.backfill(ruleId, postedAfter=target_date, pageLimit=N)`：
  - 从持久化断点（EH `next` 链接）续跑；第一次从第 0 页开始。
  - 列表按发布时间倒序；遇到早于 `target_date` 的条目即 `CUTOFF_REACHED` 收尾。
  - 新候选走同一套规则引擎；ACCEPT 进下载队列（幂等：已有下载行不重复入队）。
  - 每轮每规则最多 `pages_per_tick` 页，剩余部分留到下一 tick，断点持久化。
- 追到目标日期（或列表尽头）后，写完成标记
  `subscription.backfill.done.<ruleId>.<target_date>`，之后跳过该规则；改目标日期会
  自然开启新一轮（已 `seen`/已下载的 gid 不会重复下载）。
- 门控：KV 开关（默认关）+ EH 熔断 DOWN 跳过 + 限流冷却跳过；遇 `BANNED` /
  `RATE_LIMITED` / `EH_UNAVAILABLE` / `SESSION_INVALID` / `INTERRUPTED` 立即中止整轮。

## 配置（server_config KV，60s 缓存）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `subscription.backfill.enabled` | `false` | 自动追补总开关 |
| `subscription.backfill.target_date` | `""` | 截止日期 `yyyy-MM-dd`（含当天）；空 = 关闭 |
| `subscription.backfill.pages_per_tick` | `20` | 每轮每规则最多翻页数（1–200） |
| `subscription.backfill.sweep_interval_minutes` | `60` | sweep 自身节奏（与刷新解耦，下限 5） |
| `subscription.backfill.last_sweep` | `0` | sweep 上次运行水位（毫秒） |

初始启动会把上面三个键写进 DB（若不存在）。运行中改值最多 60s 生效，不需要重启。

## 节奏与量级

- 列表页：`crawler.page-interval-ms=3000` + 抖动 2000ms，另加追补自身
  `backfill-page-delay-ms=5000`；即每页约 8–10s。
- 每 tick（默认 60 分钟）每规则 20 页 ≈ 3–4 分钟；3 条规则约 10 分钟。
- 下载侧：图片固定 10s/张、画廊开始 30–40s 抖动，完全串行；追补只负责把候选塞进
  下载队列，不会并发打图片 CDN。

## 验证

```bash
# 看下一轮 tick（journald）
journalctl -u anotherviewer-web -f | grep -E '自动追补|订阅刷新完成'
# 期望每轮：自动追补开始 → 每条规则一行「本轮 … finished=…」→ 自动追补本轮结束

# 断点/完成标记
sqlite3 /srv/anotherviewer/data/anotherviewer.db \
  "select key,value from server_config where key like 'subscription.backfill%';"
```

## 附带修复：Tag 规则的语言标签泄漏

问题：两条 Tag 规则，之前用 `expr`（标签表达式）配置。
引擎里 `expr` 存在时会**跳过**全部扁平谓词（category / excludeTags / language），
expr 只验证 标签表达式本身，于是本来应该只收原画集、
CG 包的两条规则把英文 / 日文 / 意法等带 `language:` 标签的翻译漫画也收了。

修复（`SubscriptionRuleParams` 新增 `excludeTagPrefixes`）：

- 引擎在 block filter 之后、`expr` 求值之前，先看候选**列表页上的可见标签**；
  任一标签以排除前缀开头（忽略大小写）就直接 `REJECT`，理由
  `excluded tag prefix present: 'language:xxx'`。
- 两条规则预设：`excludeTagPrefixes=["language:"]`、`category=966`
  （只保留 MISC / ARTIST_CG / GAME_CG / IMAGE_SET，即画集、CG 包、同人 CG，
  排除 doujinshi / manga / cosplay / asian / non-h / western）。
- 中文规则不动：关键词就是语言标签，本来就是语言维度筛选。

预设参数（`excludeTagPrefixes=["language:"]`、`category=966`）只在部署机执行
一次，不进仓库。部署后实测：追补 URL 已带 `f_cats=966`；首轮扫到的
语言标签候选全部按 `excluded tag prefix present` REJECT。

注意：列表页 minimal 模式下不一定显示 `language:` 标签；这类条目只能靠下载后
元数据（detail 页）判断。预设的第一步是「列表可见标签」过滤，覆盖绝大多数条目。
