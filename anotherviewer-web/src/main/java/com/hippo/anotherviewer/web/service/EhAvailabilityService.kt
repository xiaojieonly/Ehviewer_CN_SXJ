package com.hippo.anotherviewer.web.service

import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Snapshot of the EH availability state machine, served by
 * GET/POST /api/v1/site/availability. `state` is UP | DOWN | UNKNOWN;
 * `downAt` / `lastReason` / `lastProbeAt` are null (or 0-mapped null) until the
 * first probe fails / the first probe ran.
 */
data class AvailabilityStatus(
    val state: String,
    val downAt: Long?,
    val lastReason: String?,
    val lastProbeAt: Long?,
    /** 封禁到期时刻；非封禁期/已解封为 null。 */
    val bannedUntil: Long? = null,
)

/**
 * Process-level EH reachability state machine (UNKNOWN / UP / DOWN) with
 * manual-probe semantics (docs/plan-2026-08-30-eh-circuit-breaker.md §3.1):
 *
 * - `state == DOWN` ([isBlocked]) short-circuits every automatic upstream
 *   EH request at the caller (search/feed/detail-enrich/image fetch/proxy/
 *   prefetch/download start) — see the task table in §3.2 of the plan.
 * - Probes are only issued by an explicit MANUAL trigger (POST
 *   `/api/v1/site/availability`); health polling only reads the snapshot and
 *   never probes. There is no TTL-based auto-recovery and no background
 *   sweeping. On success the state
 *   returns to UP; on failure it stays DOWN (the state never transitions
 *   UNKNOWN → DOWN except through a probe that actually fails).
 * - The probe is a single flight: concurrent [probeNow] callers never issue
 *   more than one real HEAD/HTTP request; losers return the current result.
 *
 * Testability: a [probe] lambda may be injected at construction time to fake
 * network results deterministically (state transitions/blocked short-circuits
 * are then fully testable without a JVM client or the system curl executor).
 *
 * P0-1（2026-12-26 事故应对）：CurlSiteExecutor 经 [reportSiteRequestFailure] /
 * [reportSiteRequestSuccess] 喂入真实请求形态；连续失败 ≥ site-failure-threshold
 * （默认 40）触发 siteDownUntil 冷却（默认 10 分钟），[isBlocked] 立即生效。
 * 冷却到期后 [isBlocked] 惰性触发异步单飞半开探测（专用守护线程，与手动探测
 * 分开）。站点阻断与 ban 语义（state/bannedUntil）完全分离：不触碰、不签名、
 * 不清 cookie。例外：半开探测复用 [probeHttp]，其真实封禁分支（recordBan）
 * 仍会写 bannedUntil/state/lastReason——真实封禁信号应当被尊重；失败分支的
 * lastReason 恢复带 isBanMessage 守卫（见 [runHalfOpenProbe]）。
 */
@Service
class EhAvailabilityService(
    private val webProxyManager: WebProxyManager,
    @Value("\${anotherviewer.availability.probe-url:https://e-hentai.org}")
    private val probeUrl: String,
    @Value("\${anotherviewer.availability.probe-timeout-ms:12000}")
    private val probeTimeoutMs: Long,
    /** P0-1：连续站点失败触发熔断的阈值（可配置，默认 40 次）。 */
    @Value("\${anotherviewer.availability.site-failure-threshold:40}")
    private val siteFailureThreshold: Int = 40,
    /** P0-1：熔断冷却时长（ms，可配置，默认 10 分钟）。 */
    @Value("\${anotherviewer.availability.site-down-cooldown-ms:600000}")
    private val siteDownCooldownMs: Long = 600_000L,
    // probe 保持在最后：Kotlin 尾随 lambda 约定绑定最后一个参数
    // （AutoHarvestFlowTest 等以 `... ) { false }` 尾随 lambda 直构）。
    private val probe: (() -> Boolean)? = null,
) {
    private val logger = LoggerFactory.getLogger(EhAvailabilityService::class.java)

    /**
     * 独占 OkHttp client（探测专用，首次 [probeHttp] 时懒构建）：
     * 复用 [WebProxyManager] 的 selector/authenticator（与站点流量一致的
     * 代理链——SOCKS5 127.0.0.1:20170 等），但**不带** CurlSiteExecutor
     * （系统 curl --max-time 60 与 30s connect 是 60s 元凶）：本 client 固定
     * connect/read/write = probe-timeout-ms（默认 12s），探测只做可达性判定，
     * 无需 cookie/UA 指纹；三超时合围保证死网络不挂动作。
     * 懒构建：纯状态机/注入 probe 的测试不触发网络件（null proxy 不爆炸）。
     */
    @Volatile
    private var probeClient: OkHttpClient? = null

    private fun probeClient(): OkHttpClient =
        probeClient ?: synchronized(this) {
            probeClient ?: OkHttpClient.Builder()
                .proxySelector(webProxyManager.selector())
                .proxyAuthenticator(webProxyManager.authenticator())
                .connectTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
                .also { probeClient = it }
        }

    enum class State { UNKNOWN, UP, DOWN }

    /** 复合状态迁移（封禁/解封/到期清理）的互斥锁；单字段读仍走 @Volatile。 */
    private val stateLock = Any()

    /** Only while DOWN — the whole circuit-breaker contract. */
    @Volatile
    private var state: State = State.UNKNOWN

    @Volatile
    private var downAt: Long? = null

    @Volatile
    private var lastReason: String? = null

    @Volatile
    private var lastProbeAt: Long = 0L

    /** EH 封禁到期时间（epoch ms）：未到期则视同 DOWN（比 state 更早失效）。 */
    @Volatile
    private var bannedUntil: Long = 0L

    /** Single-flight guard for [probeNow]. */
    private val probeInFlight = AtomicBoolean(false)

    /** P0-1 站点熔断：冷却到期时刻（epoch ms；0=未熔断）。与 state/bannedUntil 完全分离。 */
    @Volatile
    private var siteDownUntil: Long = 0L

    /** P0-1 熔断触发时的最后失败形态（日志/排查用）。 */
    @Volatile
    private var siteDownReason: String? = null

    /** P0-1 连续站点失败计数（任何真实投递清零；报告在热路径，@Volatile 快路径）。 */
    @Volatile
    private var consecutiveSiteFailures: Int = 0

    /** P0-1 半开探测单飞守护（冷却到期后只发一次，专用守护线程执行）。 */
    private val siteProbeInFlight = AtomicBoolean(false)

    fun isBlocked(): Boolean {
        val now = System.currentTimeMillis()
        // 封禁到期时把 recordBan 置的 DOWN 一并放行；否则恢复调度会每 15s 重排自己。
        // 真探活失败造成的 DOWN（lastReason 不是封禁文本）不受影响。
        if (bannedUntil in 1L..now) {
            expireBanIfDue(now)
        }
        // P0-1 惰性半开：冷却到期仍视同阻塞，异步触发一次半开探测
        // （isBlocked 在请求热路径上，探测在专用守护线程跑，绝不同步阻塞调用方）。
        if (siteDownUntil in 1L..now) {
            runHalfOpenProbe()
        }
        return bannedUntil > now || state == State.DOWN || siteDownUntil > 0
    }

    /**
     * 到期清理（调用方已观测 bannedUntil ∈ [1, now]）：锁内二次检查后再清。
     * 若不重检，另一线程刚 recordBan 写入的新 bannedUntil 会被旧观测的 0 覆盖、
     * 新封禁连同 state/lastReason 一起被误放行（丢封禁）。
     */
    private fun expireBanIfDue(now: Long) {
        val restored = synchronized(stateLock) {
            if (bannedUntil in 1L..now) {
                bannedUntil = 0L
                if (state == State.DOWN && isBanMessage(lastReason)) {
                    state = State.UP
                    downAt = null
                    lastReason = null
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
        if (restored) logger.info("EH ban expired: availability restored to UP")
    }

    /** 封禁到期时刻（0 = 当前没有封禁记录）。 */
    fun bannedUntilMs(): Long = bannedUntil

    /**
     * P0-1 后续：当前是否处于站点熔断冷却中（[siteDownUntil] 未到期）。
     * 供 DownloadService 的 site-down 自动恢复调度（门控标记/续跑定时器/启动恢复
     * 识别）使用；只读 @Volatile 直读，不触发半开探测（探测仍由 [isBlocked] 惰性驱动）。
     */
    fun isSiteDown(): Boolean = siteDownUntil > System.currentTimeMillis()

    /** P0-1 后续：站点熔断冷却到期时刻（epoch ms；0=未熔断）。供续跑定时器计算延迟。 */
    fun siteDownUntilMs(): Long = siteDownUntil

    /** Marks the site DOWN. Called by probe failures and future external observers. */
    fun recordFailure(reason: String) {
        synchronized(stateLock) {
            state = State.DOWN
            downAt = System.currentTimeMillis()
            lastReason = reason
        }
        logger.warn("EH availability changed to DOWN: {}", reason)
    }

    /** Marks the site UP; clears downAt/lastReason/封禁记录 (still recorded at the last probe time). */
    fun recordSuccess() {
        synchronized(stateLock) {
            state = State.UP
            downAt = null
            lastReason = null
            bannedUntil = 0L
        }
        logger.info("EH availability changed to UP")
    }

    /**
     * 记录一次 EH IP 封禁：从封禁页文本解析剩余时长（解析不到按 [fallbackMs] 兜底，
     * 默认 12h），到期前 [isBlocked] 恒为 true，到期后自动恢复可用（下载/追补按此续跑）。
     * 新算出的到期时刻只延长、不缩短已有 bannedUntil（并发 recordBan 在 [stateLock]
     * 内取最大值，不会丢更长的封禁）。
     */
    fun recordBan(message: String?, fallbackMs: Long = DEFAULT_BAN_MS) {
        val now = System.currentTimeMillis()
        val remaining = parseBanRemainingMs(message, fallbackMs)
        val until = if (remaining > Long.MAX_VALUE - now) Long.MAX_VALUE else now + remaining
        val reason = message?.take(512)?.ifBlank { null } ?: "EH temporarily banned"
        val effectiveUntil = synchronized(stateLock) {
            if (until > bannedUntil) {
                bannedUntil = until
            }
            state = State.DOWN
            downAt = now
            lastReason = reason
            bannedUntil
        }
        logger.warn(
            "EH temporarily banned: {}; auto-resume after {}",
            reason, java.time.Instant.ofEpochMilli(effectiveUntil),
        )
    }

    /** 上游异常文本是封禁页时记录封禁并返回 true。 */
    fun onUpstreamError(message: String?): Boolean {
        if (!isBanMessage(message)) {
            return false
        }
        recordBan(message)
        return true
    }

    /**
     * 下载期（页面/图片 URL 获取）捕获到上游异常文本时的封禁入口：先经 [isBanMessage]
     * 判断，非封禁文本返回 false 且不改任何状态；是封禁文本则记录封禁并返回 true。
     * 文本带 "ban expires in" 时按解析出的到期时间（可能远长于 10 分钟）；解析不到时
     * 按下载期短兜底 [DOWNLOAD_BAN_FALLBACK_MS]（10 分钟），而不是 [DEFAULT_BAN_MS] 的
     * 12 小时，避免把全站停到第二天。与 [recordBan] 一样，只延长不缩短已有 bannedUntil。
     */
    fun onDownloadBan(message: String?): Boolean {
        if (!isBanMessage(message)) {
            return false
        }
        recordBan(message, DOWNLOAD_BAN_FALLBACK_MS)
        return true
    }

    /**
     * P0-1 站点失败喂入（经 CurlSiteExecutor 回调）：连续站点软质形态失败计数；
     * 计数 ≥ siteFailureThreshold 且当前不在冷却中 → 置 siteDownUntil = now + cooldown，
     * [isBlocked] 立即生效（复用 startDownloadInternal / recoverOrphanedDownloads 等既有
     * 短路）。与 ban 语义完全分离：不触碰 bannedUntil/state/lastReason、不签名、不清 cookie。
     */
    fun reportSiteRequestFailure(reason: String) {
        val now = System.currentTimeMillis()
        var tripped = false
        var count = 0
        synchronized(stateLock) {
            consecutiveSiteFailures++
            count = consecutiveSiteFailures
            // P2-8：阈值误配 ≤0 按 1 处理（否则首个失败即熔断）。
            if (count >= siteFailureThreshold.coerceAtLeast(1) && siteDownUntil <= now) {
                siteDownUntil = now + siteDownCooldownMs
                siteDownReason = reason.take(512)
                tripped = true
            }
        }
        if (tripped) {
            logger.warn(
                "Site consecutive failures {} >= threshold {}: circuit breaker tripped, cooling down {} min (last failure morphology: {})",
                count, siteFailureThreshold, siteDownCooldownMs / 60_000, siteDownReason,
            )
        }
    }

    /** P0-1 成功喂入：任何真实的上游投递清零连续失败计数（热路径，计数为 0 时直接返回）。 */
    fun reportSiteRequestSuccess() {
        if (consecutiveSiteFailures == 0) return
        synchronized(stateLock) { consecutiveSiteFailures = 0 }
        logger.debug("Site consecutive failure counter reset (upstream delivered real content)")
    }

    /**
     * P0-1 半开探测（惰性触发、单飞、守护线程）：冷却到期后由 [isBlocked] 触发。
     * 成功：清 siteDownUntil + 计数清零 + 恢复流量；失败：再冷却一个周期。
     * 探测失败时恢复 lastReason——[expireBanIfDue] 靠 isBanMessage(lastReason) 判定
     * 封禁到期能否恢复 UP，探测形态文本（如 "probe 2xx empty body"）会毁掉 ban 判据。
     * 恢复带 isBanMessage 守卫（P1-1 审查修正）：探测期间 probeHttp 封禁分支
     * （recordBan）写入的真实封禁文本绝不覆盖；守卫与再冷却在同一 stateLock 块内原子完成。
     */
    private fun runHalfOpenProbe() {
        if (!siteProbeInFlight.compareAndSet(false, true)) return
        val t = Thread({
            try {
                val savedReason = lastReason
                val ok = try {
                    probe?.invoke() ?: probeHttp()
                } catch (e: Exception) {
                    false
                }
                if (ok) {
                    synchronized(stateLock) {
                        siteDownUntil = 0L
                        siteDownReason = null
                        consecutiveSiteFailures = 0
                    }
                    logger.info("Site circuit half-open probe succeeded: circuit closed, resuming traffic")
                } else {
                    synchronized(stateLock) {
                        // P1-1：probeHttp 的封禁分支（recordBan）可能在探测窗口内写入
                        // 真实封禁原因——isBanMessage(lastReason) 命中的封禁文本绝不
                        // 覆盖（expireBanIfDue 判封禁到期能否恢复 UP 的判据依赖它）；
                        // 探测形态文本（"probe 2xx empty body" 等，不含 BAN_MARKERS）
                        // 才照常恢复。恢复与再冷却同一锁块内原子完成。
                        if (lastReason != savedReason && !isBanMessage(lastReason)) lastReason = savedReason
                        siteDownUntil = System.currentTimeMillis() + siteDownCooldownMs
                    }
                    logger.warn(
                        "Site circuit half-open probe still failing: re-cooling {} min",
                        siteDownCooldownMs / 60_000,
                    )
                }
            } catch (e: Exception) {
                logger.warn("Site circuit half-open probe thread error: {}", e.message)
            } finally {
                siteProbeInFlight.set(false)
            }
        }, "eh-site-down-probe")
        t.isDaemon = true
        // P2-2：线程创建失败（罕见 OOM）不得泄入 isBlocked 热路径；复位单飞
        // 标志，避免后续半开探测被永跳。
        runCatching { t.start() }.onFailure {
            siteProbeInFlight.set(false)
            logger.warn("Site circuit half-open probe thread failed to start: {}", it.message)
        }
    }

    /**
     * Manual probe: one real upstream request, single-flighted.
     *
     * Returns `true` when the site is reachable (UP) and `false` when it is
     * DOWN after this probe. Concurrent callers while a probe is in flight do
     * NOT issue a second request: they return `!isBlocked()` — the current
     * result — and leave `lastProbeAt` untouched (no new probe happened).
     */
    fun probeNow(): Boolean {
        if (!probeInFlight.compareAndSet(false, true)) {
            // Another probe is already in flight; never stack HEAD requests.
            // Return the current state (the result of the in-flight probe is
            // not awaited — callers can retry after it lands).
            logger.debug("EH availability probe already in flight; returning current result")
            return !isBlocked()
        }
        return try {
            val ok = probe?.invoke() ?: probeHttp()
            if (ok) {
                recordSuccess()
            } else {
                recordFailure(lastReason ?: "probe failed")
            }
            lastProbeAt = System.currentTimeMillis()
            ok
        } catch (e: Exception) {
            recordFailure(e.message ?: "probe failed")
            lastProbeAt = System.currentTimeMillis()
            false
        } finally {
            probeInFlight.set(false)
        }
    }

    fun status(): AvailabilityStatus = synchronized(stateLock) {
        // isBlocked() 可能触发到期清理（同锁重入）；状态快照在锁内读取，避免
        // state=DOWN 却已无 bannedUntil 之类的半新半旧组合。
        val blocked = isBlocked()
        AvailabilityStatus(
            state = if (blocked) State.DOWN.name else state.name,
            downAt = downAt,
            lastReason = lastReason,
            lastProbeAt = lastProbeAt.takeIf { it > 0 },
            bannedUntil = bannedUntil.takeIf { it > System.currentTimeMillis() },
        )
    }

    /**
     * The real probe: HEAD [probeUrl] (default https://e-hentai.org) through the
     * dedicated [probeClient] (proxy-chain aware), bounded by
     * anotherviewer.availability.probe-timeout-ms (default 12000). Any 2xx/3xx
     * counts as reachable (P0-1 例外：2xx 且 body 为空按软质失败计，见 [isSoftDownBody]);
     * 4xx/5xx/exceptions count as DOWN. On failure
     * [lastReason] is set so [probeNow] records the actual cause.
     *
     * Standalone client (not the shared session client): the latter carries
     * CurlSiteExecutor (system curl, --max-time 60) and 30s timeouts — a dead
     * or slow proxy would pin a manual probe for up to 60s (observed on the
     * deployed box 2026-08-30). This client reuses only the proxy config.
     */
    companion object {
        /**
         * EH 封禁页特征文本（封禁页本身是 HTTP 200 普通 HTML）。
         * 与 core 侧 SiteEngine.throwIfBanned 的识别口径保持超集：SiteEngine 认
         * `temporarily banned` / `excessive pageloads` / `excessive request rate` /
         * `ban expires in`，web 侧 probeHttp 对原始响应正文、以及 onUpstreamError /
         * onDownloadBan 对异常文本都按此表判定，缺一项会把「excessive request rate」
         * 误当健康响应。
         */
        private val BAN_MARKERS = listOf(
            "temporarily banned",
            "excessive pageloads",
            "excessive request rate",
            "ban expires in",
        )

        /** 解析不到封禁时长时的兜底（宁可多等，不要提前重试再撞 ban）。 */
        private const val DEFAULT_BAN_MS = 12 * 60 * 60 * 1000L

        /**
         * 下载期封禁（页面/图片 URL 获取）解析不到 "ban expires in" 时的短兜底：10 分钟。
         * 下载路径捕获的 SiteException 文本可能只有 "temporarily banned" 之类的标记而无
         * TTL；实测这类封禁约 5 分钟即解，10 分钟在其上留出约 2 倍余量，到点自动恢复，
         * 避免沿用 [DEFAULT_BAN_MS] 的 12 小时把全站停掉。能解析出 TTL 时仍以解析值为准。
         */
        const val DOWNLOAD_BAN_FALLBACK_MS = 10 * 60 * 1000L

        private const val BAN_EXPIRES_IN = "ban expires in"

        /**
         * 解析只在 "ban expires in" 之后最近 [BAN_TAIL_MAX_CHARS] 字符内找时长片段：
         * SiteEngine 拼进异常消息的片段上限 80 字符；raw 封禁页正文解析时限长可避免
         * 把页面远处无关数字（如帖子时间）误当封禁时长累加。
         */
        private const val BAN_TAIL_MAX_CHARS = 120

        private val BAN_PART = Regex("(\\d+)\\s+(day|hour|minute|second)s?", RegexOption.IGNORE_CASE)

        fun isBanMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase()
            return BAN_MARKERS.any { lower.contains(it) }
        }

        /**
         * P0-1 探测新规则：2xx 且 body 为空（纯空白也算空）＝软质失败形态
         * （2026-12-26 生产事故：请求返回 HTTP 200 + 空 body、curl 退出码 0）。
         * 3xx 空 body 属合法重定向，不在规则内。
         */
        internal fun isSoftDownBody(code: Int, bodyText: String): Boolean =
            code in 200..299 && bodyText.isBlank()

        /**
         * 从封禁页文本解析剩余时长，如 "The ban expires in 8 hours and 58 minutes"；
         * 文本为空、没有 "ban expires in" 或解析不出正时长时返回 [fallbackMs]（默认 12h）。
         *
         * 统一在小写化后的文本里定位并截取（不混用原文索引：某些字符 lowercase 后
         * 长度会变，例如 "İ" → 2 个 code point，会用错偏移量）；数值与单位乘法
         * 走 Long 溢出保护，溢出片段忽略。
         */
        fun parseBanRemainingMs(message: String?, fallbackMs: Long = DEFAULT_BAN_MS): Long {
            if (message.isNullOrBlank()) return fallbackMs
            val lower = message.lowercase()
            val idx = lower.indexOf(BAN_EXPIRES_IN)
            if (idx < 0) return fallbackMs
            val tail = lower.substring(idx + BAN_EXPIRES_IN.length).take(BAN_TAIL_MAX_CHARS)
            var ms = 0L
            for (m in BAN_PART.findAll(tail)) {
                val n = m.groupValues[1].toLongOrNull() ?: continue
                if (n <= 0) continue
                val unitMs = when (m.groupValues[2].lowercase()) {
                    "day" -> 86_400_000L
                    "hour" -> 3_600_000L
                    "minute" -> 60_000L
                    else -> 1_000L
                }
                if (n > Long.MAX_VALUE / unitMs) continue
                val part = n * unitMs
                if (ms > Long.MAX_VALUE - part) continue
                ms += part
            }
            return if (ms > 0) ms else fallbackMs
        }
    }

    internal fun probeHttp(): Boolean {
        return try {
            val request = Request.Builder()
                .url(probeUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/118.0.0.0 Safari/537.36"
                )
                .get()
                .build()
            probeClient().newCall(request).execute().use { response: Response ->
                if (response.code in 200..399) {
                    // HEAD 看不到封禁页内容（封禁页也是 200），GET 读正文才能识别 ban。
                    val bodyText = response.body?.use { it.string() }.orEmpty()
                    if (isSoftDownBody(response.code, bodyText)) {
                        // P0-1 新规则：2xx + 空 body ＝软质失败（3xx 空 body 属合法重定向）。
                        lastReason = "probe 2xx empty body"
                        false
                    } else if (isBanMessage(bodyText)) {
                        lastReason = "EH temporarily banned"
                        recordBan(bodyText)
                        false
                    } else {
                        logger.debug("EH availability probe OK (HTTP {})", response.code)
                        true
                    }
                } else {
                    lastReason = "probe HTTP ${response.code}"
                    false
                }
            }
        } catch (e: Exception) {
            lastReason = e.message?.takeIf { it.isNotBlank() } ?: "probe failed"
            false
        }
    }
}
