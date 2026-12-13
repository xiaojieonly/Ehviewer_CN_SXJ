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
            bannedUntil = 0L
            if (state == State.DOWN && isBanMessage(lastReason)) {
                state = State.UP
                downAt = null
                lastReason = null
                logger.info("EH ban expired: availability restored to UP")
            }
        }
        return bannedUntil > now || state == State.DOWN
    }

    /** 封禁到期时刻（0 = 当前没有封禁记录）。 */
    fun bannedUntilMs(): Long = bannedUntil

    /** Marks the site DOWN. Called by probe failures and future external observers. */
    fun recordFailure(reason: String) {
        state = State.DOWN
        downAt = System.currentTimeMillis()
        lastReason = reason
        logger.warn("EH availability changed to DOWN: {}", reason)
    }

    /** Marks the site UP; clears downAt/lastReason/封禁记录 (still recorded at the last probe time). */
    fun recordSuccess() {
        state = State.UP
        downAt = null
        lastReason = null
        bannedUntil = 0L
        logger.info("EH availability changed to UP")
    }

    /**
     * 记录一次 EH IP 封禁：从封禁页文本解析剩余时长（解析不到按 12h 兜底），
     * 到期前 [isBlocked] 恒为 true，到期后自动恢复可用（下载/追补按此续跑）。
     */
    fun recordBan(message: String?) {
        val until = System.currentTimeMillis() + parseBanRemainingMs(message)
        if (until > bannedUntil) {
            bannedUntil = until
        }
        state = State.DOWN
        downAt = System.currentTimeMillis()
        lastReason = message?.take(512)?.ifBlank { null } ?: "EH temporarily banned"
        logger.warn(
            "EH temporarily banned: {}; auto-resume after {}",
            lastReason, java.time.Instant.ofEpochMilli(bannedUntil),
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

    fun status(): AvailabilityStatus = AvailabilityStatus(
        state = if (isBlocked()) State.DOWN.name else state.name,
        downAt = downAt,
        lastReason = lastReason,
        lastProbeAt = lastProbeAt.takeIf { it > 0 },
        bannedUntil = bannedUntil.takeIf { it > System.currentTimeMillis() },
    )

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
        /** EH 封禁页特征文本（封禁页本身是 HTTP 200 普通 HTML）。 */
        private val BAN_MARKERS = listOf("temporarily banned", "excessive pageloads", "ban expires in")

        /** 解析不到封禁时长时的兜底（宁可多等，不要提前重试再撞 ban）。 */
        private const val DEFAULT_BAN_MS = 12 * 60 * 60 * 1000L

        private val BAN_PART = Regex("(\\d+)\\s+(day|hour|minute|second)s?", RegexOption.IGNORE_CASE)

        fun isBanMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase()
            return BAN_MARKERS.any { lower.contains(it) }
        }

        /** 从封禁页文本解析剩余时长，如 "The ban expires in 8 hours and 58 minutes". */
        fun parseBanRemainingMs(message: String?): Long {
            if (message.isNullOrBlank()) return DEFAULT_BAN_MS
            val lower = message.lowercase()
            val idx = lower.indexOf("ban expires in")
            if (idx < 0) return DEFAULT_BAN_MS
            val tail = message.substring(idx + "ban expires in".length)
            var ms = 0L
            for (m in BAN_PART.findAll(tail)) {
                val n = m.groupValues[1].toLongOrNull() ?: continue
                ms += when (m.groupValues[2].lowercase()) {
                    "day" -> n * 86_400_000L
                    "hour" -> n * 3_600_000L
                    "minute" -> n * 60_000L
                    else -> n * 1_000L
                }
            }
            return if (ms > 0) ms else DEFAULT_BAN_MS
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
