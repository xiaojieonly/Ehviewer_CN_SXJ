# -*- coding: utf-8 -*-
"""自动追补调度：KV 配置 + 调度器串行 sweep + backfill 每轮页数上限。"""
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[1]
WEB = ROOT / "anotherviewer-web/src/main/java/com/hippo/anotherviewer/web"


def patch(path, old, new, count=1):
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")
    assert text.count(old) >= count, f"anchor missing in {p}: {old[:60]!r}"
    text = text.replace(old, new, count)
    p.write_text(text, encoding="utf-8")
    print("patched", p.name)


def patch_config():
    path = WEB / "service/ServerConfigService.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")
    old = '''        const val KEY_SUBSCRIPTION_AUTOMATION_ENABLED = "subscription.automation_enabled"
'''
    new = '''        const val KEY_SUBSCRIPTION_AUTOMATION_ENABLED = "subscription.automation_enabled"
        // 自动追补（历史扫库）：开启后在每轮订阅刷新之后，按规则顺序断点续跑
        // 早于 target_date 的条目，直到追到目标日期。开关默认关，由用户显式开启。
        const val KEY_SUBSCRIPTION_BACKFILL_ENABLED = "subscription.backfill.enabled"
        // 追补截止日期（yyyy-MM-dd）：只下载该日期（含当天）之后发布的作品。
        const val KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE = "subscription.backfill.target_date"
        // 每轮刷新后每个规则最多追补多少页（≈ 每页 8-10s，含列表节奏与 5s 间歇）。
        const val KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK = "subscription.backfill.pages_per_tick"
        // 追补完成标记前缀（追加 `<ruleId>.<targetDate>`）；改目标日期会重新扫一轮。
        const val KEY_SUBSCRIPTION_BACKFILL_DONE_PREFIX = "subscription.backfill.done."
'''
    assert text.count(old) == 1
    text = text.replace(old, new, 1)

    old_default = '''            KEY_SUBSCRIPTION_AUTOMATION_ENABLED to "false",
'''
    new_default = '''            KEY_SUBSCRIPTION_AUTOMATION_ENABLED to "false",
            // 自动追补默认关、日期留空（留空 = 关闭）、每轮 20 页。
            KEY_SUBSCRIPTION_BACKFILL_ENABLED to "false",
            KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE to "",
            KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK to "20",
'''
    assert text.count(old_default) == 1
    text = text.replace(old_default, new_default, 1)
    p.write_text(text, encoding="utf-8")
    print("patched ServerConfigService")


def patch_backfill():
    path = WEB / "service/SubscriptionBackfillService.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")

    old_sig = '''    fun backfill(
        ruleId: Long,
        postedAfter: String? = null,
        startPage: Int? = null,
        cacheOnly: Boolean = false,
    ): BackfillResult {'''
    new_sig = '''    fun backfill(
        ruleId: Long,
        postedAfter: String? = null,
        startPage: Int? = null,
        cacheOnly: Boolean = false,
        pageLimit: Int? = null,
    ): BackfillResult {'''
    assert text.count(old_sig) == 1
    text = text.replace(old_sig, new_sig, 1)

    old_doc = '''     * @param cacheOnly 只缓存元数据、不做判定。配合 `/meta-cache/evaluate` 就能
     *   先把订阅流抓完（慢、受 EH 频率限制），再离线反复试不同规则（零请求）。'''
    new_doc = '''     * @param cacheOnly 只缓存元数据、不做判定。配合 `/meta-cache/evaluate` 就能
     *   先把订阅流抓完（慢、受 EH 频率限制），再离线反复试不同规则（零请求）。
     * @param pageLimit 本轮最多翻多少页（null = 用全局 backfill-max-pages）；调度器
     *   用它把长追补切成每轮 20 页，剩余部分由持久化断点下一轮续跑。'''
    assert text.count(old_doc) == 1
    text = text.replace(old_doc, new_doc, 1)

    old_loop = '''        while (nextUrl != null && pagesScanned < maxPages) {'''
    new_loop = '''        while (nextUrl != null && pagesScanned < (pageLimit ?: maxPages)) {'''
    assert text.count(old_loop) == 1
    text = text.replace(old_loop, new_loop, 1)
    p.write_text(text, encoding="utf-8")
    print("patched SubscriptionBackfillService")


def patch_scheduler():
    path = WEB / "subscription/SubscriptionScheduler.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")

    old_import = '''import com.hippo.anotherviewer.web.service.SubscriptionBudgetService
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
'''
    new_import = '''import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.service.SubscriptionBackfillService
import com.hippo.anotherviewer.web.service.SubscriptionBudgetService
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
'''
    assert text.count(old_import) == 1
    text = text.replace(old_import, new_import, 1)

    old_ctor = '''    private val budgetService: SubscriptionBudgetService,
    private val jobService: JobService,'''
    new_ctor = '''    private val budgetService: SubscriptionBudgetService,
    private val jobService: JobService,
    private val backfillService: SubscriptionBackfillService,
    private val ruleRepository: SubscriptionRuleRepository,'''
    assert text.count(old_ctor) == 1
    text = text.replace(old_ctor, new_ctor, 1)

    old_run = '''    /** executor 内实际执行（异常吞掉只 WARN，水位已先行写入）。 */
    private fun runRefreshSafely() {
        try {
            val summary = refreshService.refresh()
            logger.info(
                "订阅刷新完成：rules={} new={} accept={} reject={} ambiguous={} downloads={}{}",
                summary.rulesRun, summary.newCandidates, summary.accepted, summary.rejected,
                summary.ambiguous, summary.downloadsStarted,
                summary.skippedReason?.let { " skipped=$it" } ?: "",
            )
        } catch (e: Exception) {
            logger.warn("订阅刷新失败（非致命）：{}", e.message)
        }
    }
'''
    new_run = '''    /** executor 内实际执行（异常吞掉只 WARN，水位已先行写入）。 */
    private fun runRefreshSafely() {
        try {
            val summary = refreshService.refresh()
            logger.info(
                "订阅刷新完成：rules={} new={} accept={} reject={} ambiguous={} downloads={}{}",
                summary.rulesRun, summary.newCandidates, summary.accepted, summary.rejected,
                summary.ambiguous, summary.downloadsStarted,
                summary.skippedReason?.let { " skipped=$it" } ?: "",
            )
        } catch (e: Exception) {
            logger.warn("订阅刷新失败（非致命）：{}", e.message)
        }
        // 刷新之后串行追补历史缺口（同一线程：不与刷新/下载抢上游，且断点天然串行）。
        runBackfillSweepSafely()
    }

    /**
     * 自动追补 sweep：把订阅规则的历史缺口按 `target_date` 逐条补到断点。
     *
     * 门控与刷新同形：KV 开关（默认关）+ EH 熔断 + 限流冷却；每轮每个规则最多
     * `pages_per_tick` 页，剩余由 `SubscriptionBackfillService` 的持久化断点下一轮
     * 续跑。规则追到目标日期（或列表尽头）后写 `subscription.backfill.done.<id>.<date>`
     * 标记，改目标日期会自动重新开一轮。
     */
    private fun runBackfillSweepSafely() {
        try {
            if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_ENABLED, false)) return
            val targetDate = serverConfig
                .get(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE, "")
                .trim()
            if (targetDate.isEmpty()) return
            if (availability.isBlocked()) {
                logger.debug("自动追补跳过：EH 熔断 DOWN")
                return
            }
            if (budgetService.isRateLimited()) {
                logger.debug("自动追补跳过：限流冷却中")
                return
            }
            val pageLimit = serverConfig
                .getLong(ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK, 20L)
                .toInt()
                .coerceIn(1, 200)
            val rules = ruleRepository.findByEnabledTrueAndDeletedFalseOrderByIdAsc()
            if (rules.isEmpty()) return

            logger.info(
                "自动追补开始：targetDate={} pagesPerTick={} rules={}",
                targetDate, pageLimit, rules.joinToString(",") { "${it.id}:${it.label ?: it.name}" },
            )
            for (rule in rules) {
                if (availability.isBlocked()) {
                    logger.info("自动追补中止：EH 熔断 DOWN")
                    return
                }
                val doneKey = ServerConfigService.KEY_SUBSCRIPTION_BACKFILL_DONE_PREFIX + rule.id + "." + targetDate
                if (serverConfig.getBoolean(doneKey, false)) {
                    logger.debug("自动追补 rule={} 已追到 {}，跳过", rule.id, targetDate)
                    continue
                }
                val result = backfillService.backfill(
                    ruleId = rule.id,
                    postedAfter = targetDate,
                    pageLimit = pageLimit,
                )
                logger.info(
                    "自动追补 rule={} 本轮：pages={} new={} accept={} reject={} ambiguous={} downloads={} stop={} nextPage={} finished={}",
                    rule.id, result.pagesScanned, result.newCandidates, result.accepted,
                    result.rejected, result.ambiguous, result.downloadsStarted,
                    result.stoppedReason, result.nextPage, result.finished,
                )
                if (result.finished) {
                    serverConfig.setBoolean(doneKey, true)
                }
                // 封禁/限流/会话失效：本轮立即止步，下一 tick 再说。
                if (result.stoppedReason in UNHEALTHY_STOPS) {
                    logger.info("自动追补中止：rule={} stop={}", rule.id, result.stoppedReason)
                    return
                }
            }
            logger.info("自动追补本轮结束：targetDate={}", targetDate)
        } catch (e: Exception) {
            logger.warn("自动追补失败（非致命）：{}", e.message)
        }
    }

    private companion object {
        /** 需要立即中止整轮 sweep 的停止原因（上游不可用，继续只会放大封禁）。 */
        val UNHEALTHY_STOPS = setOf("BANNED", "RATE_LIMITED", "EH_UNAVAILABLE", "SESSION_INVALID", "INTERRUPTED")
    }
'''
    assert text.count(old_run) == 1
    text = text.replace(old_run, new_run, 1)
    p.write_text(text, encoding="utf-8")
    print("patched SubscriptionScheduler")


if __name__ == "__main__":
    patch_config()
    patch_backfill()
    patch_scheduler()
