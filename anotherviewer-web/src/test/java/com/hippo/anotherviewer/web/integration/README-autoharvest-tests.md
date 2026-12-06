# 功能①自动收割 — 测试说明（r2-tests）

范围：只覆盖 docs/plan-2026-11-29-autoharvest-llm-triage.md 的**功能①**
（订阅规则 + 自动候选 + 预算闸门），功能②LLM 分诊、③反馈回落由其他 agent 负责，
本目录不引用它们的符号。

附带修复（非本目录、属功能③）：`feedback/FeedbackServiceTest.kt` 由 agent-tests
写就后 11 例全红，4 例是测试自身的 Mockito 用法问题（`getLong` 的 Java `long`
形参传了泛型 `any()`、`verify(never()).findByRuleIdAndGidAndActionType(any(), any(), any())`
对非空形参用泛型 `any()`、`recordOutcome` 用两次 `verify` 累加而不是 `times(2)`），
已改成 `anyLong()` / `captureK` 并通过；被测实现未动。

| 文件 | 覆盖内容 |
| --- | --- |
| `service/SubscriptionBudgetServiceTest.kt` | 配额窗口状态机：小时取数上限、日自动下载上限、`noteRateLimited()` 冷却（`canFetch()` 置 false、`isRateLimited()` 为 true、冷却到期后放行）、窗口滚动重置计数、KV 往返（字面 key）、默认值/坏值回落、冷却分钟数的可配置下限。15 个用例。 |
| `integration/AutoHarvestFlowTest.kt` | 刷新编排链路（`SubscriptionRefreshService.refresh()`）。19 个用例：新 gid 进候选；ACCEPT → `addDownload`+`startDownload` 各一次且判定行 `actedOn` 指向下载行；REJECT → 落 `REJECT` 判定行、不下载、第二轮不重判不重写；判定缓存（清掉水位后同 gid 也不重记）；已见 gid 第二轮跳过；gid 已有判定行时抑制重记；`availability.isBlocked()` → 整轮静默跳过（`skippedReason=EH_UNAVAILABLE`）且零上游请求、不动规则水位；取数预算耗尽 → `BUDGET_FETCH`；日下载预算耗尽 → 仍记 ACCEPT 但不启动下载；翻页上限、空首屏、禁用规则、ruleId 过滤、509 开冷却、非限流错误不开冷却、`lastResult` 计数器埋点。 |

运行（`JAVA_HOME` 按本机 JDK 21+ 实际位置设置，不要写死个人路径）：

```bash
export JAVA_HOME=/path/to/jdk-21
./gradlew :anotherviewer-web:test --tests 'com.hippo.anotherviewer.web.service.SubscriptionBudgetServiceTest' --console=plain
./gradlew :anotherviewer-web:test --tests 'com.hippo.anotherviewer.web.integration.AutoHarvestFlowTest' --console=plain
```

判定看 `anotherviewer-web/build/test-results/test/TEST-*.xml` 的
`tests/failures/errors`；`pwsh` 因 JVM 的 "Sharing is only supported" stderr
警告会报 exit 1，`BUILD SUCCESSFUL` 时以 XML 为准。

## 假设的兄弟件契约

**A. 仓库层（`repository/SubscriptionRuleRepository`、`SubscriptionSeenRepository`、
`TriageDecisionRepository`、`DownloadInfoRepository`）**
`AutoHarvestFakes.kt` 直接实现这些 Spring Data 接口，因此接口一旦加派生查询，
替身需要同步补齐（编译器会点名缺失成员）。替身刻意只用内存列表实现刷新路径真正
调到的查询，`InMemoryStore` 只负责自增 id 和按 id 覆盖写；`save` 有二义性所以带
`as S` 强转。若兄弟件给接口加 `@Modifying` 派生删除或原生 `@Query`，替身需要跟着
加实现，否则编译失败——这是有意的信号，不要用 `TODO()` 糊过去。

**B. 分诊判定写入**
`TriageDecisionEntity` 假定字段 `gid/verdict/source/confidence/rationale/createdAt/
actedOn/subscriptionId/username/lastModified/deleted`，且 `verdict` 用大写字符串
（`ACCEPT`/`REJECT`/`PENDING`）、`source="rule"`。若兄弟件改成枚举列或改名，
`AutoHarvestFlowTest` 的判定断言先红。

**C. 下载服务**
`FakeDownloadService` 继承真实 `DownloadService` 并覆写 `addDownload`/`startDownload`，
其余 12 个构造参数用 Mockito mock 占位。真实 `DownloadService` 构造器参数顺序/名称
变化会直接编译失败。替身语义是 gid 幂等（同 gid 已有活行返回 false），与生产实现的
复活语义对齐；`addResult`/`startResult` 可预置失败。

**D. 上游拉取缝**
用 `mockStatic(SiteEngine::class.java)` 打桩 `getGalleryList(any(), any(), any<String>(), anyInt())`，
返回 `GalleryListParser.Result`（`pages` + `galleryInfoList`）。这是服务与 core 之间
唯一的缝：URL 与 mode 仍由真实 `ListUrlBuilder` 生成，测试只喂回结果。若服务改为
注入 fetcher 接口，替换 `stubEngine` 即可，用例体不用动。

**E. 预算与可用性**
真实 `SubscriptionBudgetService` 配 map 背书的 `ServerConfigService` mock（断言用
字面 key）；`EhAvailabilityService` 用 probe 注入 `{ false }` 构造，从不发真探针。

**F. 会话**
`SiteSessionManager` 是 mock，`requireValidSession()` 默认即视为已登录，
`okHttpClient` 显式返回真实 `OkHttpClient()`；测试不建连接。
