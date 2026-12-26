package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.Settings
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.exception.SiteException
import com.hippo.anotherviewer.network.SiteCookieStore
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.EhSessionEntity
import com.hippo.anotherviewer.web.repository.EhSessionRepository
import com.hippo.network.StatusCodeException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Cookie
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import java.io.IOException
import java.util.concurrent.TimeUnit

class SiteSessionManagerTest {

    private lateinit var serverConfig: ServerConfigService
    private lateinit var ehSessionRepo: EhSessionRepository
    private lateinit var manager: SiteSessionManager
    private var savedGallerySite: Int = 0
    private var savedLogin: Boolean = false
    private var keyPath: String = ""

    /** v4：ehSession 行由服务器统一打戳——用真实 SyncClock 断言落库水位。 */
    private val syncClock = SyncClock()

    /** In-memory EhSessionRepository fake: real persistence round-trip (encrypt/decrypt) without a DB. */
    private fun fakeEhSessionRepo(): EhSessionRepository {
        val store = java.util.concurrent.ConcurrentHashMap<String, EhSessionEntity>()
        val repo = mock(EhSessionRepository::class.java)
        org.mockito.Mockito.`when`(repo.findByUsername(anyString())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)]
        }
        org.mockito.Mockito.`when`(repo.save(any(EhSessionEntity::class.java))).thenAnswer { inv ->
            val e = inv.getArgument<EhSessionEntity>(0)
            store[e.username] = e
            e
        }
        org.mockito.Mockito.`when`(repo.findByUsernameAndLastModifiedGreaterThan(anyString(), anyLong())).thenAnswer { inv ->
            store.values.filter { it.username == inv.getArgument<String>(0) && it.lastModified > inv.getArgument<Long>(1) }
        }
        return repo
    }

    @BeforeEach
    fun setUp() {
        // Settings is a process-wide static: pin a deterministic baseline and
        // restore the prior value afterwards so tests stay hermetic.
        savedGallerySite = Settings.getGallerySite()
        Settings.setGallerySite(Settings.SITE_E)
        savedLogin = Settings.isLogin()
        Settings.setLoginState(false)
        serverConfig = mock(ServerConfigService::class.java)
        `when`(serverConfig.getBoolean(anyString(), anyBoolean())).thenReturn(false)
        `when`(serverConfig.get(anyString(), anyString())).thenReturn("")
        ehSessionRepo = fakeEhSessionRepo()
        keyPath = "${java.nio.file.Files.createTempDirectory("ehsession-key").toAbsolutePath()}/security.key"
        val config = SiteCoreConfigProperties()
        config.security.encryptionKeyPath = keyPath
        manager = SiteSessionManager(
            WebProxyManager(serverConfig),
            serverConfig,
            ehSessionRepo,
            EncryptionService(),
            config,
            syncClock,
        )
    }

    @AfterEach
    fun tearDown() {
        Settings.setGallerySite(savedGallerySite)
        Settings.setLoginState(savedLogin)
    }

    private fun identityCookie(name: String, expiresAt: Long): Cookie =
        Cookie.Builder()
            .name(name)
            .value("test-value")
            .domain("e-hentai.org")
            .path("/")
            .expiresAt(expiresAt)
            .build()

    private fun addValidSession() {
        val future = System.currentTimeMillis() + 3_600_000L
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IPB_MEMBER_ID, future))
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IPB_PASS_HASH, future))
    }

    private fun addExpiredSession() {
        val past = 1_000L
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IPB_MEMBER_ID, past))
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IPB_PASS_HASH, past))
    }

    @Test
    fun `initial state is signed out and not expired`() {
        assertFalse(manager.hasSignedIn())
        assertFalse(manager.isExpired())
        val status = manager.getStatus()
        assertEquals(SiteSessionManager.SessionState.SIGNED_OUT, status.state)
        assertFalse(status.signedIn)
        assertFalse(status.expired)
    }

    @Test
    fun `web client shares the same cookie store as core`() {
        assertSame(manager.cookieStore, manager.okHttpClient.cookieJar)
    }

    @Test
    fun `valid identity cookies produce a valid session`() {
        addValidSession()
        assertTrue(manager.hasSignedIn())
        assertFalse(manager.isExpired())
        val status = manager.getStatus()
        assertEquals(SiteSessionManager.SessionState.VALID, status.state)
        assertTrue(status.signedIn)
        assertFalse(status.expired)
    }

    @Test
    fun `a single identity cookie is not a signed-in session`() {
        val future = System.currentTimeMillis() + 3_600_000L
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IPB_MEMBER_ID, future))
        assertFalse(manager.hasSignedIn())
        assertEquals(SiteSessionManager.SessionState.SIGNED_OUT, manager.getStatus().state)
    }

    @Test
    fun `past-expiry identity cookies are detected as expired`() {
        addExpiredSession()
        assertTrue(manager.hasSignedIn())
        assertTrue(manager.isExpired())
        val status = manager.getStatus()
        assertEquals(SiteSessionManager.SessionState.EXPIRED, status.state)
        assertTrue(status.expired)
    }

    @Test
    fun `requireValidSession throws only when expired`() {
        // Signed out: no throw.
        assertDoesNotThrow { manager.requireValidSession() }

        // Valid: no throw.
        addValidSession()
        assertDoesNotThrow { manager.requireValidSession() }

        // Expired: throws.
        manager.signOut()
        addExpiredSession()
        assertThrows(SiteSessionExpiredException::class.java) { manager.requireValidSession() }
    }

    @Test
    fun `signOut clears the shared cookie store`() {
        addValidSession()
        assertTrue(manager.hasSignedIn())
        manager.signOut()
        assertFalse(manager.hasSignedIn())
        assertTrue(manager.cookieStore.getAll().isEmpty())
        assertEquals(SiteSessionManager.SessionState.SIGNED_OUT, manager.getStatus().state)
    }

    // ==================== 核心 Settings.isLogin 镜像 ====================
    //
    // 核心 SiteEngine 的 watched-tag 三方法都以 `if (!Settings.isLogin()) return null;`
    // 开头，本管理器若不把真实会话状态推过去，已登录的服务器也永远进不了 /mytags。

    @Test
    fun `valid session flips the core login flag on`() {
        addValidSession()
        assertEquals(SiteSessionManager.SessionState.VALID, manager.getStatus().state)
        assertTrue(Settings.isLogin())
    }

    @Test
    fun `expired session leaves the core login flag off`() {
        addExpiredSession()
        assertEquals(SiteSessionManager.SessionState.EXPIRED, manager.getStatus().state)
        assertFalse(Settings.isLogin(), "过期 cookie 也认证不了请求，不能算登录")
    }

    @Test
    fun `signOut flips the core login flag off`() {
        addValidSession()
        // 直接写 cookieStore 不是一次「状态转移」，先让一次状态观测把标志位打开。
        assertEquals(SiteSessionManager.SessionState.VALID, manager.getStatus().state)
        assertTrue(Settings.isLogin())

        manager.signOut()

        assertFalse(Settings.isLogin())
    }

    @Test
    fun `sync-applied session flips the core login flag on`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        assertTrue(Settings.isLogin())
    }

    @Test
    fun `sync tombstone flips the core login flag off`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        assertTrue(Settings.isLogin())

        manager.applySyncEhSession(syncSession(lastModified = 20_000, deleted = true), "android-other")

        assertFalse(Settings.isLogin())
    }

    @Test
    fun `restorePersistedSession flips the core login flag on`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        Settings.setLoginState(false)

        val config = SiteCoreConfigProperties()
        config.security.encryptionKeyPath = keyPath
        val restarted = SiteSessionManager(
            WebProxyManager(serverConfig),
            serverConfig,
            ehSessionRepo,
            EncryptionService(),
            config,
            syncClock,
        )
        restarted.restorePersistedSession()

        assertTrue(Settings.isLogin(), "启动恢复必须先于首个请求把标志位打开")
    }

    @Test
    fun `healthCheck runs without error in every state`() {
        assertDoesNotThrow { manager.healthCheck() }
        addValidSession()
        assertDoesNotThrow { manager.healthCheck() }
        manager.signOut()
        addExpiredSession()
        assertDoesNotThrow { manager.healthCheck() }
    }

    @Test
    fun `setGallerySite persists the choice and applies it to core Settings`() {
        assertTrue(manager.setGallerySite(Settings.SITE_EX))
        verify(serverConfig).set(ServerConfigService.KEY_SITE_GALLERY, "1")
        assertEquals(Settings.SITE_EX, Settings.getGallerySite())
        assertEquals(Settings.SITE_EX, manager.getGallerySite())
    }

    @Test
    fun `setGallerySite back to e-hentai persists 0`() {
        assertTrue(manager.setGallerySite(Settings.SITE_EX))
        assertTrue(manager.setGallerySite(Settings.SITE_E))
        verify(serverConfig).set(ServerConfigService.KEY_SITE_GALLERY, "0")
        assertEquals(Settings.SITE_E, Settings.getGallerySite())
    }

    @Test
    fun `setGallerySite rejects invalid values without persisting or applying`() {
        assertFalse(manager.setGallerySite(2))
        assertFalse(manager.setGallerySite(Settings.SITE_EP))
        verify(serverConfig, never()).set(anyString(), anyString())
        assertEquals(Settings.SITE_E, Settings.getGallerySite())
    }

    @Test
    fun `loadGallerySite restores a persisted exhentai selection`() {
        `when`(serverConfig.get(ServerConfigService.KEY_SITE_GALLERY, "0")).thenReturn("1")
        manager.loadGallerySite()
        assertEquals(Settings.SITE_EX, Settings.getGallerySite())
    }

    @Test
    fun `loadGallerySite falls back to e-hentai for unparseable values`() {
        `when`(serverConfig.get(ServerConfigService.KEY_SITE_GALLERY, "0")).thenReturn("bogus")
        manager.loadGallerySite()
        assertEquals(Settings.SITE_E, Settings.getGallerySite())
    }

    // ==================== ehSession 持久化桥（ADR-0004）====================

    private fun syncSession(
        lastModified: Long,
        deleted: Boolean = false,
        gallerySite: Int? = null,
        cookies: List<com.hippo.anotherviewer.web.dto.SyncEhSessionCookieDto> = emptyList(),
    ) = com.hippo.anotherviewer.web.dto.SyncEhSessionDto(
        cookies = cookies,
        displayName = "tester",
        gallerySite = gallerySite,
        lastModified = lastModified,
        deviceId = "android-test",
        deleted = deleted,
    )

    private fun ipbCookie(name: String = SiteSessionManager.KEY_IPB_MEMBER_ID) = com.hippo.anotherviewer.web.dto.SyncEhSessionCookieDto(
        name = name,
        value = "111",
        domain = "e-hentai.org",
        path = "/",
        expiresAt = 0,
        persistent = true,
        httpOnly = true,
        hostOnly = false,
        secure = false,
    )

    /** 两个 identity cookie 才构成 hasSignedIn() 的真会话。 */
    private fun identityPair() = listOf(
        ipbCookie(SiteSessionManager.KEY_IPB_MEMBER_ID),
        ipbCookie(SiteSessionManager.KEY_IPB_PASS_HASH),
    )

    @Test
    fun `applySyncEhSession stores a new session and materializes its cookies`() {
        val applied = manager.applySyncEhSession(
            syncSession(lastModified = 1_000, gallerySite = Settings.SITE_EX, cookies = identityPair()),
            "android-test",
        )

        assertTrue(manager.hasSignedIn())
        val row = ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!
        // v4：客户端上送戳（1000）不落库——落库水位 = 服务器 syncClock 戳。
        assertEquals(syncClock.current(), row.lastModified)
        assertTrue(row.lastModified != 1_000L)
        assertEquals("tester", row.displayName)
        // gallerySite 必须同时落 entity（pull 回显）与 Settings（站点生效）。
        assertEquals(Settings.SITE_EX, row.gallerySite)
        assertEquals(Settings.SITE_EX, manager.getGallerySite())
        assertEquals(Settings.SITE_EX, manager.loadSyncEhSession()!!.gallerySite)
        // 无存量行 → 不冲突。
        assertFalse(applied)
    }

    @Test
    fun `applySyncEhSession rejects a stale session (v4 stamp gate)`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        val storedStamp = ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!.lastModified

        // v4 判据：existing.lastModified > incoming.lastModified → 丢弃（不再有 ±5s skew 容忍，
        // 存量戳是服务器打戳值）。
        val stale = syncSession(lastModified = storedStamp - 1, cookies = identityPair())
        val applied = manager.applySyncEhSession(stale, "android-other")

        assertFalse(applied)
        assertEquals(storedStamp, ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!.lastModified)
        assertTrue(manager.hasSignedIn())
    }

    @Test
    fun `applySyncEhSession accepts an equal lastModified (v4 同戳后到胜)`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        val storedStamp = ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!.lastModified

        val applied = manager.applySyncEhSession(
            syncSession(lastModified = storedStamp, cookies = identityPair()),
            "android-other",
        )

        assertTrue(applied, "同戳来包必须放行（v4 门控为 `>` 而非 `>=`）")
    }

    @Test
    fun `applySyncEhSession tombstone clears cookies and propagates the logout`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")
        assertTrue(manager.hasSignedIn())

        val tombstone = syncSession(lastModified = 20_000, deleted = true)
        manager.applySyncEhSession(tombstone, "android-other")

        assertFalse(manager.hasSignedIn())
        val row = ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!
        assertTrue(row.deleted)
        // v4：墓碑 bump 走服务器打戳。
        assertEquals(syncClock.current(), row.lastModified)
        // tombstone 落库但无存量冲突计数。
    }

    @Test
    fun `signOut writes a tombstone when a session existed`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")

        manager.signOut()

        val row = ehSessionRepo.findByUsername(SiteSessionManager.EH_SESSION_OWNER)!!
        assertTrue(row.deleted)
        assertFalse(manager.hasSignedIn())
    }

    @Test
    fun `persisted session survives a restart via restorePersistedSession`() {
        manager.applySyncEhSession(syncSession(lastModified = 10_000, cookies = identityPair()), "android-test")

        // 模拟重启：新建 manager（同一 fake repo / 密钥），恢复持久化会话。
        val config = SiteCoreConfigProperties()
        config.security.encryptionKeyPath = keyPath
        val restarted = SiteSessionManager(
            WebProxyManager(serverConfig),
            serverConfig,
            ehSessionRepo,
            EncryptionService(),
            config,
            syncClock,
        )
        restarted.restorePersistedSession()

        assertTrue(restarted.hasSignedIn())
    }

    // ── P0-1/P0-3：bootstrap 响应分类 & 登录失败映射 ──

    @Test
    fun `bootstrap CF challenge or empty body maps to CF_CHALLENGE`() {
        val cfPage = "<html><head><title>Just a moment...</title></head>" +
            "<body>Checking your browser before accessing e-hentai.org</body></html>"
        assertEquals(EhLoginErrorCode.CF_CHALLENGE, manager.classifyBootstrapResponse(200, cfPage)?.code)
        assertEquals(EhLoginErrorCode.CF_CHALLENGE, manager.classifyBootstrapResponse(200, "")?.code)
        assertEquals(EhLoginErrorCode.CF_CHALLENGE, manager.classifyBootstrapResponse(200, "plain text")?.code)
    }

    @Test
    fun `bootstrap login-form echo maps to SESSION_NOT_ESTABLISHED`() {
        val formPage = "<html><body><form><input type=\"password\" name=\"password\"></form></body></html>"
        assertEquals(EhLoginErrorCode.SESSION_NOT_ESTABLISHED, manager.classifyBootstrapResponse(200, formPage)?.code)
    }

    @Test
    fun `bootstrap 5xx maps to UPSTREAM_ERROR and healthy page maps to null`() {
        assertEquals(
            EhLoginErrorCode.UPSTREAM_ERROR,
            manager.classifyBootstrapResponse(503, "<html><body>oops</body></html>")?.code,
        )
        assertNull(manager.classifyBootstrapResponse(200, "<html><body>gallery home</body></html>"))
    }

    @Test
    fun `mapSignInFailure passes EhLoginException through unchanged`() {
        val original = EhLoginException(EhLoginErrorCode.RATE_LIMITED, "slow down")
        assertSame(original, manager.mapSignInFailure(original))
    }

    @Test
    fun `mapSignInFailure maps LoginResponseException kinds`() {
        assertEquals(
            EhLoginErrorCode.CF_CHALLENGE,
            manager.mapSignInFailure(SiteEngine.LoginResponseException(SiteEngine.LoginResponseKind.CLOUDFLARE, "cf")).code,
        )
        assertEquals(
            EhLoginErrorCode.LOGIN_FORM_ECHO,
            manager.mapSignInFailure(SiteEngine.LoginResponseException(SiteEngine.LoginResponseKind.FORM_ECHO, "echo")).code,
        )
    }

    @Test
    fun `mapSignInFailure maps SiteException text to BAD_CREDENTIALS or LOGIN_FAILED`() {
        assertEquals(
            EhLoginErrorCode.BAD_CREDENTIALS,
            manager.mapSignInFailure(SiteException("The error returned was: your password is incorrect")).code,
        )
        assertEquals(EhLoginErrorCode.LOGIN_FAILED, manager.mapSignInFailure(SiteException("Sad Panda")).code)
    }

    @Test
    fun `mapSignInFailure maps status and IO failures`() {
        assertEquals(EhLoginErrorCode.CF_CHALLENGE, manager.mapSignInFailure(StatusCodeException(403)).code)
        assertEquals(EhLoginErrorCode.UPSTREAM_ERROR, manager.mapSignInFailure(StatusCodeException(500)).code)
        assertEquals(EhLoginErrorCode.UPSTREAM_ERROR, manager.mapSignInFailure(IOException("connection reset")).code)
        assertEquals(EhLoginErrorCode.LOGIN_FAILED, manager.mapSignInFailure(IllegalStateException("weird")).code)
    }

    // ── P0-1：登录后 Set-Cookie 持久化拦截器（域扇出） ──

    private fun forumResponse(vararg setCookies: String): Response {
        val request = Request.Builder()
            .url("https://forums.e-hentai.org/index.php?act=Login&CODE=01")
            .build()
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("".toResponseBody(null))
            .apply { setCookies.forEach { addHeader("Set-Cookie", it) } }
            .build()
    }

    @Test
    fun `cookie persist interceptor fans out session cookies to all gallery domains`() {
        val store = SiteCookieStore()
        val response = forumResponse(
            "ipb_member_id=12345; Domain=forums.e-hentai.org; Path=/; Max-Age=3600",
            "ipb_pass_hash=abc; Domain=forums.e-hentai.org; Path=/; Max-Age=3600; HttpOnly",
        )
        SiteCookiePersistInterceptor(store).intercept(PersistFakeChain(response.request, response))

        val all = store.getAll()
        assertEquals(setOf("e-hentai.org", "exhentai.org", "forums.e-hentai.org"), all.keys)
        val memberIds = all.values.flatten().filter { it.name == "ipb_member_id" }
        assertEquals(3, memberIds.size)
        assertTrue(memberIds.all { it.value == "12345" })
        val passHashes = all.values.flatten().filter { it.name == "ipb_pass_hash" }
        assertEquals(3, passHashes.size)
        assertTrue(passHashes.all { it.httpOnly })
    }

    @Test
    fun `cookie persist interceptor skips cf_clearance and malformed headers`() {
        val store = SiteCookieStore()
        val response = forumResponse(
            "cf_clearance=xyz; Domain=forums.e-hentai.org; Path=/",
            "garbage-without-equals",
        )
        SiteCookiePersistInterceptor(store).intercept(PersistFakeChain(response.request, response))
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun `purgeCookiesByName removes named cookies and keeps the rest`() {
        addValidSession()
        val future = System.currentTimeMillis() + 3_600_000L
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IGNEOUS, future))
        manager.cookieStore.addCookie(
            Cookie.Builder().name("sk").value("v").domain("exhentai.org").path("/").build()
        )

        assertEquals(1, manager.purgeCookiesByName(setOf(SiteSessionManager.KEY_IGNEOUS)))
        assertEquals(2, manager.cookieStore.getAll()["e-hentai.org"]?.size)
        assertEquals(1, manager.cookieStore.getAll()["exhentai.org"]?.size)
        // 幂等：再 purge 一次返回 0
        assertEquals(0, manager.purgeCookiesByName(setOf(SiteSessionManager.KEY_IGNEOUS)))
    }

    @Test
    fun `purgeIgneousOnSoftBlock fires only on soft-block signature`() {
        addValidSession()
        val future = System.currentTimeMillis() + 3_600_000L
        manager.cookieStore.addCookie(identityCookie(SiteSessionManager.KEY_IGNEOUS, future))

        assertFalse(manager.purgeIgneousOnSoftBlock(null))
        assertFalse(manager.purgeIgneousOnSoftBlock("HTTP 509"))
        assertFalse(manager.purgeIgneousOnSoftBlock("SiteException: HTTP 200 non-HTML body (no empty marker)"))
        assertEquals(1, manager.cookieStore.getAll()["e-hentai.org"]?.count { it.name == SiteSessionManager.KEY_IGNEOUS })

        val softBlock = "SiteException: HTTP 200 non-HTML body for https://exhentai.org/g/1234567/abc/ (empty)"
        assertTrue(manager.purgeIgneousOnSoftBlock(softBlock))
        assertEquals(0, manager.cookieStore.getAll()["e-hentai.org"]?.count { it.name == SiteSessionManager.KEY_IGNEOUS })
        // 幂等：igneous 已不在则再次返回 false
        assertFalse(manager.purgeIgneousOnSoftBlock(softBlock))
    }

    private class PersistFakeChain(
        private val request: Request,
        private val response: Response,
    ) : Interceptor.Chain {
        override fun request(): Request = request
        override fun proceed(request: Request): Response = response
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
