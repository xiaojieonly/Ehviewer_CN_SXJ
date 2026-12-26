package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hippo.anotherviewer.Settings
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteRequestBuilder
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.exception.SiteException
import com.hippo.anotherviewer.network.SiteCookieStore
import com.hippo.network.StatusCodeException
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.SyncEhSessionCookieDto
import com.hippo.anotherviewer.web.dto.SyncEhSessionDto
import com.hippo.anotherviewer.web.entity.EhSessionEntity
import com.hippo.anotherviewer.web.repository.EhSessionRepository
import jakarta.annotation.PostConstruct
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified Gallery Site cookie / session manager shared between the web backend and
 * anotherviewer-core's HTTP client.
 *
 * It owns a single [SiteCookieStore] (the in-memory [okhttp3.CookieJar] from
 * anotherviewer-core) and an [OkHttpClient] wired to that store. Any code that needs
 * to talk to Gallery Site — web services or core [SiteEngine] calls — should use
 * [okHttpClient] so that login cookies are shared across the whole process.
 *
 * Beyond sharing the store, this component is responsible for:
 *  - establishing / tearing down the Gallery Site session ([signIn] / [signOut]);
 *  - detecting when the login cookies have expired ([isExpired] / [getStatus]);
 *  - periodically re-checking session health ([healthCheck]);
 *  - persisting the session across restarts (ADR-0004): the full cookie set is
 *    saved as an encrypted JSON blob (enc:v1: + security.key) in [EhSessionEntity]
 *    on login / cookie import, restored at startup, and exposed to sync
 *    ([loadSyncEhSession] / [applySyncEhSession]).
 */
@Component
class SiteSessionManager(
    private val proxyManager: WebProxyManager,
    private val serverConfig: ServerConfigService,
    private val ehSessionRepository: EhSessionRepository,
    private val encryptionService: EncryptionService,
    private val config: SiteCoreConfigProperties,
    // v4（WP2）：ehSession 行同样服务器统一打戳（saveSessionSnapshot/墓碑/LWW 胜/登出）。
    // 可空缺省仅为既有直构测试的源兼容保留——null 时回退墙钟（System.currentTimeMillis()）。
    private val syncClock: SyncClock? = null,
    /** 抓取审计流水与原始 HTML 归档（可空：测试直构时保持默认关闭）。 */
    private val audit: com.hippo.anotherviewer.web.crawler.CrawlAuditLogger? = null,
    private val rawArchive: com.hippo.anotherviewer.web.crawler.CrawlRawArchive? = null,
    /** P0-1 熔断喂入：EhAvailabilityService（可空：测试直构保持源兼容；null=不喂熔断）。 */
    private val availability: EhAvailabilityService? = null,
) {

    /** v4 打戳助手：有 SyncClock 走服务器单调时钟，直构测试场景回落墙钟。 */
    private fun stamp(): Long = syncClock?.next() ?: System.currentTimeMillis()

    private val logger = LoggerFactory.getLogger(SiteSessionManager::class.java)

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    /** The single cookie store shared with anotherviewer-core. */
    val cookieStore: SiteCookieStore = SiteCookieStore()

    /**
     * OkHttp client whose cookie jar is [cookieStore]; use for all Gallery Site traffic.
     * The proxy selector/authenticator are consulted per connection, so the admin
     * proxy settings ([WebProxyManager]) take effect immediately without a rebuild.
     */
    val okHttpClient: OkHttpClient = run {
        OkHttpClient.Builder()
            .cookieJar(cookieStore)
            .proxySelector(proxyManager.selector())
            .proxyAuthenticator(proxyManager.authenticator())
            // Site traffic runs through the system curl binary: Cloudflare
            // fingerprints the TLS ClientHello (JA3) and rejects the Java
            // handshake on the strict exhentai paths, while the system curl
            // fingerprint is admitted (see CurlSiteExecutor). Application
            // interceptor: it manages cookies itself, so it must sit before
            // OkHttp's BridgeInterceptor (which would otherwise override them).
            // 原始 HTML 归档必须在 CurlSiteExecutor 外层（先注册）：站点流量由 curl
            // 合成响应，只有外层拦截器才看得到最终 body。
            .addInterceptor(com.hippo.anotherviewer.web.crawler.CrawlRawCaptureInterceptor(rawArchive))
            // P0-1：站点流量在 CurlSiteExecutor 内被 curl 短路（chain.proceed 到不了
            // OkHttp 内建持久化），响应里的 Set-Cookie 此前无人入库——已实证。本拦截器
            // 把 Set-Cookie 写回共享 cookieStore，并照 app CookieSignInScene.storeCookie
            // 先例做三域扇出。注册位置：CrawlRawCapture 之内（须保持最外）、
            // CurlSiteExecutor 之外。
            .addInterceptor(SiteCookiePersistInterceptor(cookieStore))
            // remoteapi.php 会话挑战 → signOut()（清共享 cookie + 落 tombstone），
            // 让既有重登录机制接管；CurlSiteExecutor 自身只持有 CookieJar，故经回调注入。
            .addInterceptor(CurlSiteExecutor(
                cookieStore,
                proxy = { proxyManager.activeProxy() },
                onSessionChallenge = {
                    runCatching { signOut() }.onFailure {
                        logger.warn("Session challenge sign-out failed: {}", it.message)
                    }
                },
                // P0-1 熔断喂入：站点软质形态失败/成功投递进 EhAvailabilityService 的
                // 独立触发源（与 ban 语义完全分离，见 reportSiteRequestFailure KDoc）。
                onSiteRequestFailure = { reason -> availability?.reportSiteRequestFailure(reason) },
                onSiteRequestSuccess = { availability?.reportSiteRequestSuccess() },
            ))
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val lastValidatedAt = AtomicLong(0L)
    private val lastState = AtomicReference(SessionState.SIGNED_OUT)

    /**
     * Restore the persisted Gallery Site selection ([ServerConfigService.KEY_SITE_GALLERY])
     * into anotherviewer-core's [Settings] so [com.hippo.anotherviewer.client.SiteUrl]
     * picks the configured host across restarts, then restore the persisted session
     * (ADR-0004 D4) into the shared cookie store. Safe to call repeatedly.
     */
    @PostConstruct
    fun initGallerySite() {
        loadGallerySite()
        restorePersistedSession()
    }

    internal fun loadGallerySite() {
        val stored = serverConfig.get(ServerConfigService.KEY_SITE_GALLERY, Settings.SITE_E.toString())
            .toIntOrNull() ?: Settings.SITE_E
        Settings.setGallerySite(if (stored == Settings.SITE_EX) Settings.SITE_EX else Settings.SITE_E)
    }

    /** The currently selected Gallery Site, as consumed by SiteUrl host picking. */
    fun getGallerySite(): Int = Settings.getGallerySite()

    /**
     * Switch the Gallery Site (0 = e-hentai, 1 = exhentai): persists the choice and
     * applies it to core's [Settings] immediately. Returns false for invalid values.
     */
    fun setGallerySite(site: Int): Boolean {
        if (site != Settings.SITE_E && site != Settings.SITE_EX) return false
        serverConfig.set(ServerConfigService.KEY_SITE_GALLERY, site.toString())
        Settings.setGallerySite(site)
        logger.info("Gallery Site switched to {}", site)
        return true
    }

    /** Coarse lifecycle state of the Gallery Site session. */
    enum class SessionState { SIGNED_OUT, VALID, EXPIRED }

    /** Snapshot of the current Gallery Site session state. */
    data class SessionStatus(
        val state: SessionState,
        val signedIn: Boolean,
        val expired: Boolean,
        val lastValidatedAt: Long,
    )

    /**
     * Sign in to Gallery Site using [username] / [password].
     *
     * 流程（P0-1）：POST 凭据（[SiteEngine.signIn] 对响应分类，异常形态抛
     * [SiteEngine.LoginResponseException]），随后 GET 画廊主机 home.php 做
     * bootstrap/验证——论坛登录的裸 200 不保证画廊主机接受 cookie，且主机级
     * cookie（igneous 等）正是在首个已认证 GET 的响应里下发（Set-Cookie 由
     * [SiteCookiePersistInterceptor] 持久化）。
     *
     * 任何失败都以带具体 [EhLoginErrorCode] 的 [EhLoginException] 浮出（P0-3），
     * 且 cookie 存储回滚到登录前快照，失败尝试不留半截会话。
     */
    fun signIn(username: String, password: String): Result<String> = runCatching {
        val prior = snapshotCookies()
        try {
            val displayName = SiteEngine.signIn(null, okHttpClient, username, password)
            verifyBootstrapSession()
            lastValidatedAt.set(System.currentTimeMillis())
            lastState.set(SessionState.VALID)
            syncLoginFlag(SessionState.VALID)
            logger.info("Gallery Site sign-in succeeded")
            saveSessionSnapshot(displayName)
            displayName
        } catch (e: Exception) {
            restoreCookies(prior)
            throw mapSignInFailure(e)
        }
    }.onFailure {
        logger.warn("Gallery Site sign-in failed: {}", it.message)
    }

    /**
     * 登录后 bootstrap/验证（P0-1）：经 [okHttpClient] GET 画廊主机 home.php
     * （共享 cookie 生效；Set-Cookie 由 [SiteCookiePersistInterceptor] 持久化）。
     * home.php 是已认证区探针——站点把未登录用户 302 到登录表单（见 app 版
     * SiteUrl 注释），故此处回显登录表单即代表 cookie 未生效。
     */
    private fun verifyBootstrapSession() {
        val url = SiteUrl.getHost() + "home.php"
        val request = SiteRequestBuilder(url).get().build()
        okHttpClient.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            classifyBootstrapResponse(resp.code, body)?.let { throw it }
        }
    }

    /** 把 bootstrap（home.php）响应映射为 [EhLoginException]；null = 会话正常。 */
    internal fun classifyBootstrapResponse(code: Int, body: String): EhLoginException? {
        val kind = SiteEngine.classifyLoginResponse(code, body)
        return when {
            kind == SiteEngine.LoginResponseKind.CLOUDFLARE ||
                kind == SiteEngine.LoginResponseKind.EMPTY_NON_HTML ->
                EhLoginException(
                    EhLoginErrorCode.CF_CHALLENGE,
                    "Gallery Site home page returned a Cloudflare challenge or an empty/non-HTML page (HTTP $code): " +
                        "the server cannot complete a JS challenge; use the cookie-paste fallback instead"
                )
            kind == SiteEngine.LoginResponseKind.FORM_ECHO ->
                EhLoginException(
                    EhLoginErrorCode.SESSION_NOT_ESTABLISHED,
                    "Gallery Site home page echoed a login form (HTTP $code): the session cookies were not accepted"
                )
            code >= 400 ->
                EhLoginException(
                    EhLoginErrorCode.UPSTREAM_ERROR,
                    "Gallery Site home page returned HTTP $code"
                )
            else -> null
        }
    }

    /** 把 signIn 的任意失败映射为带可区分错误码的 [EhLoginException]（P0-3）。 */
    internal fun mapSignInFailure(e: Throwable): EhLoginException = when (e) {
        is EhLoginException -> e
        is SiteEngine.LoginResponseException -> when (e.kind) {
            SiteEngine.LoginResponseKind.CLOUDFLARE,
            SiteEngine.LoginResponseKind.EMPTY_NON_HTML ->
                EhLoginException(
                    EhLoginErrorCode.CF_CHALLENGE,
                    "Gallery Site returned a Cloudflare challenge or an empty/non-HTML page instead of the sign-in result: " +
                        "the server cannot complete a JS challenge; use the cookie-paste fallback instead"
                )
            SiteEngine.LoginResponseKind.FORM_ECHO ->
                EhLoginException(
                    EhLoginErrorCode.LOGIN_FORM_ECHO,
                    "Gallery Site echoed the login form back: the credentials were not accepted"
                )
        }
        is SiteException -> {
            // EH 明确报了账号级问题（错误凭据回显、kokomade 等）：message 即站点
            // 文本。Sad Panda / 解析失败 / 站点限流页不是「凭据错误」也不是 CF
            // 挑战，归入通用失败，别误导用户改密码。
            val msg = e.message
            if (msg != null && msg != "Sad Panda") {
                EhLoginException(EhLoginErrorCode.BAD_CREDENTIALS, msg)
            } else {
                EhLoginException(EhLoginErrorCode.LOGIN_FAILED, msg ?: "Gallery Site rejected the sign-in")
            }
        }
        is StatusCodeException ->
            if (e.code == 403) {
                EhLoginException(EhLoginErrorCode.CF_CHALLENGE, "Gallery Site returned HTTP 403 (blocked)")
            } else {
                EhLoginException(EhLoginErrorCode.UPSTREAM_ERROR, "Gallery Site returned HTTP ${e.code}")
            }
        is IOException ->
            EhLoginException(EhLoginErrorCode.UPSTREAM_ERROR, "Gallery Site request failed: ${e.message}")
        else ->
            EhLoginException(EhLoginErrorCode.LOGIN_FAILED, e.message ?: "Gallery Site sign-in failed")
    }

    /** 登录失败回滚用：当前 cookie 存储快照。 */
    private fun snapshotCookies(): Map<String, List<Cookie>> =
        cookieStore.getAll().mapValues { (_, cookies) -> cookies.toList() }

    /** 恢复 [snapshotCookies] 快照：清空后逐条重加（失败尝试不留半截会话）。 */
    private fun restoreCookies(snapshot: Map<String, List<Cookie>>) {
        cookieStore.clear()
        snapshot.values.flatten().forEach { cookie ->
            runCatching { cookieStore.addCookie(cookie) }
        }
    }

    /**
     * Clear all shared cookies, signing out of Gallery Site. When a session was
     * active, writes a tombstone row (deleted=true + bumped lastModified) so the
     * logout propagates to synced devices (ADR-0004 D3).
     */
    fun signOut() {
        val hadSession = hasSignedIn() || ehSessionRepository.findByUsername(EH_SESSION_OWNER)?.deleted == false
        cookieStore.clear()
        lastValidatedAt.set(0L)
        lastState.set(SessionState.SIGNED_OUT)
        syncLoginFlag(SessionState.SIGNED_OUT)
        if (hadSession) writeTombstone()
        logger.info("Gallery Site session cleared")
    }

    /**
     * 按名字跨站点域清除 cookie（与 [restoreCookies] 同语义：清空后重加其余）。
     * 返回被清除的条数；0 表示存储里本就没有该名字。
     */
    fun purgeCookiesByName(names: Set<String>): Int {
        val all = cookieStore.getAll()
        var removed = 0
        all.values.forEach { list -> removed += list.count { it.name in names } }
        if (removed == 0) return 0
        cookieStore.clear()
        all.values.flatten().filterNot { it.name in names }.forEach { cookie ->
            runCatching { cookieStore.addCookie(cookie) }
        }
        return removed
    }

    /**
     * 软阻断自愈（cookie-diagnosis 正典：stale igneous 令 exhentai 回 HTTP 200 +
     * 空 body；而 igneous 缺失时首个已认证 GET 会以 Set-Cookie 补发新值——见
     * [signIn] bootstrap 注释）。调用方异常带软阻断签名时一次性清除 igneous 并
     * 持久化快照（防重启复活 stale 值）；下一次重试即身份-only 请求，可完成 bootstrap。
     *
     * @return true 当且仅当本次确实清除了至少一条 igneous。
     */
    fun purgeIgneousOnSoftBlock(errorMessage: String?): Boolean {
        val msg = errorMessage ?: return false
        if (!msg.contains("non-HTML body") || !msg.contains("(empty)")) return false
        val removed = purgeCookiesByName(setOf(KEY_IGNEOUS))
        if (removed == 0) return false
        runCatching { saveSessionSnapshot() }
        logger.warn(
            "Soft-block self-heal: purged {} stale igneous cookie(s); next attempt bootstraps identity-only",
            removed,
        )
        return true
    }

    // ---------------------------------------------------------------------
    // ADR-0004: persisted-session bridge (encrypted at rest + sync accessors)
    // ---------------------------------------------------------------------

    /**
     * Persist the current [cookieStore] contents (site-domain cookies only) as the
     * ehSession snapshot: cookies JSON is encrypted with enc:v1: + security.key and
     * written to the fixed singleton row ([EH_SESSION_OWNER]). Called after a
     * successful sign-in and after cookie import. Cookie values never hit the log.
     */
    fun saveSessionSnapshot(displayName: String? = null) {
        val records = cookieStore.getAll().values.flatten()
            .filter { isSiteDomain(it.domain) }
            .map { it.toCookieRecord() }
        val entity = ehSessionRepository.findByUsername(EH_SESSION_OWNER) ?: EhSessionEntity()
        entity.apply {
            username = EH_SESSION_OWNER
            cookies = encryptCookies(records)
            this.displayName = displayName ?: this.displayName
            gallerySite = getGallerySite()
            // v4（WP2）：服务器统一打戳。
            lastModified = stamp()
            deleted = false
            updatedBy = SERVER_DEVICE_ID
        }
        ehSessionRepository.save(entity)
        logger.info("Persisted Gallery Site session snapshot ({} cookies)", records.size)
        // Cookie import lands here without a signIn(); re-derive the flag from what
        // is actually in the store rather than assuming success.
        syncLoginFlag(getStatus().state)
    }

    /**
     * Startup restore (ADR-0004 D4): load the live persisted session, decrypt and
     * rehydrate the in-memory cookie store. Bad / undecryptable rows are skipped
     * rather than failing startup.
     *
     * Invoked exactly once per boot from [initGallerySite] — the single
     * @PostConstruct entry point of this component. This method used to carry
     * its own @PostConstruct as well, which made Spring run the restore twice
     * on every startup (duplicate "Restored persisted Gallery Site session"
     * log lines observed in production). Do not re-add the annotation.
     */
    fun restorePersistedSession() {
        val entity = ehSessionRepository.findByUsername(EH_SESSION_OWNER) ?: return
        if (entity.deleted) return
        val records = decryptCookies(entity.cookies)
            .filterNot { isCloudflareClearance(it.name) }
        records.forEach { rec ->
            rec.toOkHttpCookie()?.let { cookieStore.addCookie(it) }
        }
        if (records.isNotEmpty()) {
            lastValidatedAt.set(System.currentTimeMillis())
            // Startup restore is a login without a signIn() call: the flag must be on
            // before the first request, otherwise core's watched-tag methods bail.
            syncLoginFlag(getStatus().state)
            logger.info("Restored persisted Gallery Site session ({} cookie records)", records.size)
        }
    }

    /**
     * Current persisted session as a sync DTO (decrypted cookie values on the wire),
     * or null when no row exists. A tombstone row is returned as-is so pull can
     * propagate the logout to other devices.
     */
    fun loadSyncEhSession(): SyncEhSessionDto? {
        val entity = ehSessionRepository.findByUsername(EH_SESSION_OWNER) ?: return null
        return entity.toSyncEhSessionDto()
    }

    /**
     * Apply an incoming sync ehSession (ADR-0004): LWW merge (±5s skew, independent
     * of the sync conflict strategy), tombstone propagation for deleted=true, then
     * materialize the winning session into the in-memory cookie store. Returns true
     * when the incoming record resolved an existing row (conflict counter).
     */
    fun applySyncEhSession(incoming: SyncEhSessionDto, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val existing = ehSessionRepository.findByUsername(EH_SESSION_OWNER)

        if (incoming.deleted) {
            // D3: tombstone 无条件传播（对齐 §3.8 history/bookmark），bump lastModified 供增量 pull。
            // v4（WP2）：bump 改为服务器打戳（不再 maxOf 客户端值）。
            if (existing != null) {
                existing.deleted = true
                existing.lastModified = stamp()
                existing.updatedBy = incomingDevice
                ehSessionRepository.save(existing)
            } else {
                ehSessionRepository.save(EhSessionEntity().apply {
                    username = EH_SESSION_OWNER
                    lastModified = stamp()
                    deleted = true
                    updatedBy = incomingDevice
                })
            }
            cookieStore.clear()
            syncLoginFlag(SessionState.SIGNED_OUT)
            return false
        }

        // D2: LWW，v4（WP2）判据：existing.lastModified > incoming.lastModified → 丢弃
        //（== 后到胜；服务器打戳下 A/C 平台序不适用）。
        if (existing != null && existing.lastModified > incoming.lastModified) return false

        val entity = existing ?: EhSessionEntity()
        entity.apply {
            username = EH_SESSION_OWNER
            cookies = encryptCookies(incoming.cookies.orEmpty().map { it.toCookieRecord() })
            displayName = incoming.displayName
            avatar = incoming.avatar
            // 同步回显与站点生效都需落地：entity 字段供 pull 回显，setGallerySite 持久化 KV + 生效到 Settings。
            incoming.gallerySite?.takeIf { it == Settings.SITE_E || it == Settings.SITE_EX }?.let {
                gallerySite = it
                setGallerySite(it)
            }
            // v4（WP2）：LWW 胜出的行由服务器统一打戳（客户端上送值不落库）。
            lastModified = stamp()
            deleted = false
            updatedBy = incomingDevice
        }
        ehSessionRepository.save(entity)
        materializeCookies(incoming)
        // 同步会话落地后重算标志位：incoming 的 identity cookie 才是判据。
        syncLoginFlag(getStatus().state)
        return existing != null
    }

    private fun materializeCookies(session: SyncEhSessionDto) {
        cookieStore.clear()
        session.cookies.orEmpty()
            .filter { isSiteDomain(it.domain) }
            // cf_clearance binds to the UA + IP that solved the challenge. On
            // the server that UA/IP combination never matches (the app's
            // WebView solved it), and Cloudflare rejects requests carrying an
            // invalid cf_clearance — worse than not carrying one at all, since
            // a clean proxy egress (or direct IP) is otherwise admitted.
            // The server's own browser-fingerprint + egress handles any
            // challenge-free traffic, so drop the cookie entirely here.
            .filterNot { isCloudflareClearance(it.name) }
            .mapNotNull { it.toCookieRecord().toOkHttpCookie() }
            .forEach { cookieStore.addCookie(it) }
    }

    /** Whether this persisted cookie record is a Cloudflare clearance cookie. */
    private fun isCloudflareClearance(name: String): Boolean =
        name.equals(CF_CLEARANCE_NAME, ignoreCase = true)

    private fun writeTombstone() {
        val entity = ehSessionRepository.findByUsername(EH_SESSION_OWNER) ?: EhSessionEntity()
        entity.apply {
            username = EH_SESSION_OWNER
            deleted = true
            // v4（WP2）：登出墓碑同样走服务器打戳。
            lastModified = stamp()
            updatedBy = SERVER_DEVICE_ID
        }
        ehSessionRepository.save(entity)
    }

    private fun EhSessionEntity.toSyncEhSessionDto(): SyncEhSessionDto {
        val records = if (deleted) emptyList() else decryptCookies(cookies)
        return SyncEhSessionDto(
            cookies = records.map { it.toSyncCookieDto() },
            displayName = displayName,
            avatar = avatar,
            gallerySite = gallerySite,
            lastModified = lastModified,
            deviceId = updatedBy ?: SERVER_DEVICE_ID,
            deleted = deleted,
        )
    }

    private fun encryptCookies(records: List<CookieRecord>): String =
        ENC_PREFIX + encryptionService.encrypt(mapper.writeValueAsString(records), encryptionKey())

    private fun decryptCookies(stored: String): List<CookieRecord> {
        if (!stored.startsWith(ENC_PREFIX)) return emptyList()
        return runCatching {
            mapper.readValue<List<CookieRecord>>(encryptionService.decrypt(stored.removePrefix(ENC_PREFIX), encryptionKey()))
        }.getOrElse { e ->
            logger.warn("EhSession 持久化 cookie 解密/解析失败，跳过恢复: {}", e.message)
            emptyList()
        }
    }

    private fun encryptionKey(): String {
        val file = File(config.security.encryptionKeyPath)
        if (file.exists()) return file.readText().trim()
        val key = encryptionService.generateToken()
        file.parentFile?.mkdirs()
        file.writeText(key)
        return key
    }

    // ---------------------------------------------------------------------
    // Cookie <-> wire DTO mapping
    // ---------------------------------------------------------------------

    /** 落库序列化单元：镜像 okhttp3.Cookie 全字段（含 igneous 等非 identity cookie）。 */
    internal data class CookieRecord(
        val name: String,
        val value: String,
        val domain: String,
        val path: String = "/",
        val expiresAt: Long = 0,
        val secure: Boolean = false,
        val httpOnly: Boolean = false,
        val persistent: Boolean = false,
        val hostOnly: Boolean = false,
    )

    private fun Cookie.toCookieRecord() = CookieRecord(
        name = name,
        value = value,
        domain = domain,
        path = path,
        expiresAt = expiresAt,
        secure = secure,
        httpOnly = httpOnly,
        persistent = persistent,
        hostOnly = hostOnly,
    )

    private fun CookieRecord.toSyncCookieDto() = SyncEhSessionCookieDto(
        name = name,
        value = value,
        domain = domain,
        path = path,
        expiresAt = expiresAt,
        secure = secure,
        httpOnly = httpOnly,
        persistent = persistent,
        hostOnly = hostOnly,
    )

    private fun SyncEhSessionCookieDto.toCookieRecord() = CookieRecord(
        name = name,
        value = value,
        domain = domain,
        path = path,
        expiresAt = expiresAt,
        secure = secure,
        httpOnly = httpOnly,
        persistent = persistent,
        hostOnly = hostOnly,
    )

    private fun CookieRecord.toOkHttpCookie(): Cookie? = try {
        val expiresAt = if (this.expiresAt > 0) this.expiresAt else Long.MAX_VALUE
        val builder = Cookie.Builder()
            .name(name)
            .value(value)
            .expiresAt(expiresAt)
            .path(path.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" })
        val domain = normalizeDomain(this.domain)
        if (hostOnly) builder.hostOnlyDomain(domain) else builder.domain(domain)
        if (secure) builder.secure()
        if (httpOnly) builder.httpOnly()
        builder.build()
    } catch (e: Exception) {
        logger.warn("忽略无法恢复的 cookie {}@{}: {}", name, domain, e.message)
        null
    }

    private fun isSiteDomain(domain: String): Boolean {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return false
        return SITE_DOMAINS.any { it == d || d.endsWith(".$it") }
    }

    private fun normalizeDomain(domain: String): String =
        domain.trim().lowercase().removePrefix(".").trimEnd('.')

    /** All identity cookies (member id / pass hash) currently held, across hosts. */
    fun identityCookies(): List<Cookie> = cookieStore.getAll().values.flatten()
        .filter { it.name == KEY_IPB_MEMBER_ID || it.name == KEY_IPB_PASS_HASH }

    /** True when both identity cookies are present (i.e. a login has happened). */
    fun hasSignedIn(): Boolean {
        val names = identityCookies().map { it.name }.toSet()
        return KEY_IPB_MEMBER_ID in names && KEY_IPB_PASS_HASH in names
    }

    /**
     * True when identity cookies exist but at least one persistent identity cookie
     * is past its expiry time — i.e. the login was valid once but has since lapsed.
     */
    fun isExpired(now: Long = System.currentTimeMillis()): Boolean {
        val identity = identityCookies()
        if (identity.isEmpty()) return false
        return identity.any { it.persistent && it.expiresAt < now }
    }

    /** Compute and cache the current [SessionStatus]. Cheap — no network I/O. */
    fun getStatus(): SessionStatus {
        val signedIn = hasSignedIn()
        val expired = signedIn && isExpired()
        val state = when {
            !signedIn -> SessionState.SIGNED_OUT
            expired -> SessionState.EXPIRED
            else -> SessionState.VALID
        }
        lastState.set(state)
        syncLoginFlag(state)
        return SessionStatus(
            state = state,
            signedIn = signedIn,
            expired = expired,
            lastValidatedAt = lastValidatedAt.get(),
        )
    }

    /**
     * Mirror the WebUI session state into the core [Settings.isLogin] flag.
     *
     * Core's `SiteEngine` watched-tag methods (`getWatchedList` / `addTag` /
     * `deleteWatchedTag`) short-circuit on that flag: they `return null` the moment
     * it is false, so without this mirror a signed-in server could never reach
     * `/mytags`. Only real sign-in flips it on; SIGNED_OUT and EXPIRED both flip it
     * off (an expired cookie cannot authenticate a request either).
     *
     * Writes only on change so the periodic health check does not thrash the
     * volatile field. Call from every state transition; [getStatus] also covers it
     * for any path that merely observes the state.
     */
    private fun syncLoginFlag(state: SessionState) {
        val login = state == SessionState.VALID
        if (Settings.isLogin() != login) {
            Settings.setLoginState(login)
            logger.debug("Synced core login flag to {}", login)
        }
    }

    /**
     * Guard for protected operations: throws [SiteSessionExpiredException] when the
     * Gallery Site session has expired so callers surface a 401 prompting re-login.
     * A signed-out (never logged in) state does not throw.
     */
    fun requireValidSession() {
        if (getStatus().state == SessionState.EXPIRED) {
            throw SiteSessionExpiredException()
        }
    }

    /**
     * Periodic cookie health check. Re-evaluates the session state and logs a
     * warning when the login has expired so operators know a re-login is needed.
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.web.session.health-check-interval-ms:300000}")
    fun healthCheck() {
        when (getStatus().state) {
            SessionState.EXPIRED ->
                logger.warn("Gallery Site session expired; re-login required")
            SessionState.VALID ->
                logger.debug("Gallery Site session healthy")
            SessionState.SIGNED_OUT ->
                logger.debug("No active Gallery Site session")
        }
    }

    companion object {
        const val KEY_IPB_MEMBER_ID = "ipb_member_id"
        const val KEY_IPB_PASS_HASH = "ipb_pass_hash"
        const val KEY_IGNEOUS = "igneous"

        /** Cloudflare challenge cookie; bound to the UA+IP that solved it (see materializeCookies). */
        const val CF_CLEARANCE_NAME = "cf_clearance"

        /** ehSession 单例行的固定属主（服务器级共享）；与 provenance 缺省 deviceId 一致。 */
        const val EH_SESSION_OWNER = "server"

        /** 服务器本机写入会话（WebUI 登录/登出/导入）的行级来源 deviceId。 */
        const val SERVER_DEVICE_ID = "server"

        const val ENC_PREFIX = "enc:v1:"

        private val SITE_DOMAINS = setOf("e-hentai.org", "exhentai.org", "ehgt.org", "forums.e-hentai.org")

        /** 每条持久化 cookie 都要扇出到的画廊域（app CookieSignInScene.storeCookie 先例）。 */
        internal val COOKIE_FANOUT_DOMAINS = listOf(SiteUrl.DOMAIN_E, SiteUrl.DOMAIN_EX, SiteUrl.DOMAIN_FORUMS)
    }

}

/**
 * P0-1：把响应的 Set-Cookie 头持久化进共享 cookieStore（构造注入，便于直测）。
 *
 * 为什么必须存在：站点流量在 [CurlSiteExecutor] 内被 curl 短路（合成响应、
 * 从不调 chain.proceed），OkHttp 内建的 cookie 持久化永远看不到这些响应——
 * 已实证（短路合成响应后 jar 为空）。本拦截器位于 CrawlRawCaptureInterceptor
 * （须保持最外）之内、CurlSiteExecutor 之外，恰好覆盖全部站点流量。
 *
 * 域扇出：[SiteCookieStore] 按精确 host 键控且 loadForRequest 只匹配精确
 * host，存到单一 host 的 cookie 对其他 EH 主机不可见。照 app
 * CookieSignInScene.storeCookie 先例，每条 cookie 在三个画廊域下各加一份。
 * cf_clearance 跳过（materializeCookies 同理：绑定别的 UA+IP 的 clearance
 * cookie 比没有更糟）。
 */
internal class SiteCookiePersistInterceptor(private val cookieStore: SiteCookieStore) : Interceptor {

    private val logger = LoggerFactory.getLogger(SiteCookiePersistInterceptor::class.java)

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val requestUrl = chain.request().url
        response.headers("Set-Cookie").forEach { header ->
            val parsed = runCatching { Cookie.parse(requestUrl, header) }.getOrNull()
            if (parsed == null || parsed.name.isBlank() ||
                parsed.name.equals(SiteSessionManager.CF_CLEARANCE_NAME, ignoreCase = true)
            ) {
                return@forEach
            }
            SiteSessionManager.COOKIE_FANOUT_DOMAINS.forEach { domain ->
                runCatching {
                    // 显式 Builder 重建（扇出域覆盖原 Domain；cf_clearance 已在上游滤掉）。
                    val builder = Cookie.Builder()
                        .name(parsed.name)
                        .value(parsed.value)
                        .domain(domain)
                        .path(parsed.path)
                        .expiresAt(parsed.expiresAt)
                    if (parsed.secure) builder.secure()
                    if (parsed.httpOnly) builder.httpOnly()
                    cookieStore.addCookie(builder.build())
                }.onFailure {
                    logger.debug("Cookie persist skipped {}@{}: {}", parsed.name, domain, it.message)
                }
            }
        }
        return response
    }
}

/**
 * WebUI Gallery Site 登录的可区分失败码（P0-3 契约）。web 层把每个码映射为
 * 用户引导文案；前端 auth.ts / AdminEhSession.vue 按 name 匹配。
 */
enum class EhLoginErrorCode {
    /** Cloudflare 挑战/验证码页，或异常空/非 HTML body。 */
    CF_CHALLENGE,

    /** EH 明确拒绝凭据（或报出站点侧账号问题）。 */
    BAD_CREDENTIALS,

    /** EH 回显登录表单：凭据未被接受且无错误文本。 */
    LOGIN_FORM_ECHO,

    /** 登录 POST 看似成功，但画廊主机未接受会话（bootstrap 验证失败）。 */
    SESSION_NOT_ESTABLISHED,

    /** 调用方被限流（暴力破解防护）。 */
    RATE_LIMITED,

    /** 上游/网络/HTTP 故障（超时、5xx、连接重置）。 */
    UPSTREAM_ERROR,

    /** 其余未分类失败。 */
    LOGIN_FAILED,
}

/** 携带机器可读 [code] 的登录失败，供 WebUI 映射引导文案。 */
class EhLoginException(
    val code: EhLoginErrorCode,
    message: String,
) : Exception(message)
