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
 */
@Service
class EhAvailabilityService(
    private val webProxyManager: WebProxyManager,
    @Value("\${anotherviewer.availability.probe-url:https://e-hentai.org}")
    private val probeUrl: String,
    @Value("\${anotherviewer.availability.probe-timeout-ms:12000}")
    private val probeTimeoutMs: Long,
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

    fun isBlocked(): Boolean {
        val now = System.currentTimeMillis()
        // 封禁到期时把 recordBan 置的 DOWN 一并放行；否则恢复调度会每 15s 重排自己。
        // 真探活失败造成的 DOWN（lastReason 不是封禁文本）不受影响。
        if (bannedUntil in 1L..now) {
            expireBanIfDue(now)
        }
        return bannedUntil > now || state == State.DOWN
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
     * counts as reachable; 4xx/5xx/exceptions count as DOWN. On failure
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
                    if (isBanMessage(bodyText)) {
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
