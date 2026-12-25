package com.hippo.anotherviewer.web.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hippo.anotherviewer.Settings
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.SyncEhSessionCookieDto
import com.hippo.anotherviewer.web.dto.SyncEhSessionDto
import com.hippo.anotherviewer.web.entity.EhSessionEntity
import com.hippo.anotherviewer.web.repository.EhSessionRepository
import jakarta.annotation.PostConstruct
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.slf4j.LoggerFactory

/**
 * Regression guard for the double startup-restore bug (found 2026-12-26):
 * [SiteSessionManager.initGallerySite] and [SiteSessionManager.restorePersistedSession]
 * BOTH carried @PostConstruct, so every boot ran the persisted-session restore
 * twice — duplicate "Restored persisted Gallery Site session" log lines at
 * 00:34:43.398/.425 in the production log.
 *
 * Contract pinned here:
 *  1. SiteSessionManager declares exactly ONE @PostConstruct method —
 *     initGallerySite — which still delegates to restorePersistedSession.
 *  2. Simulating the Spring lifecycle (invoking every @PostConstruct method
 *     exactly once) restores the session exactly once, with the same
 *     observable effects as before: cookies rehydrated, core login flag on,
 *     persisted gallery-site selection applied.
 */
class SiteSessionManagerStartupTest {

    private lateinit var serverConfig: ServerConfigService
    private lateinit var ehSessionRepo: EhSessionRepository
    private lateinit var keyPath: String
    private var savedGallerySite: Int = 0
    private var savedLogin: Boolean = false

    /** v4: ehSession rows are stamped by the server clock — same as SiteSessionManagerTest. */
    private val syncClock = SyncClock()

    /** In-memory EhSessionRepository fake: real persistence round-trip (encrypt/decrypt) without a DB. */
    private fun fakeEhSessionRepo(): EhSessionRepository {
        val store = java.util.concurrent.ConcurrentHashMap<String, EhSessionEntity>()
        val repo = mock(EhSessionRepository::class.java)
        `when`(repo.findByUsername(anyString())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)]
        }
        `when`(repo.save(any(EhSessionEntity::class.java))).thenAnswer { inv ->
            val e = inv.getArgument<EhSessionEntity>(0)
            store[e.username] = e
            e
        }
        `when`(repo.findByUsernameAndLastModifiedGreaterThan(anyString(), anyLong())).thenAnswer { inv ->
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
    }

    @AfterEach
    fun tearDown() {
        Settings.setGallerySite(savedGallerySite)
        Settings.setLoginState(savedLogin)
    }

    private fun newManager(): SiteSessionManager {
        val config = SiteCoreConfigProperties()
        config.security.encryptionKeyPath = keyPath
        return SiteSessionManager(
            WebProxyManager(serverConfig),
            serverConfig,
            ehSessionRepo,
            EncryptionService(),
            config,
            syncClock,
        )
    }

    private fun ipbCookie(name: String) = SyncEhSessionCookieDto(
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

    /** Seed the shared repo with a live persisted session, as a synced device would. */
    private fun seedPersistedSession() {
        newManager().applySyncEhSession(
            SyncEhSessionDto(
                cookies = listOf(
                    ipbCookie(SiteSessionManager.KEY_IPB_MEMBER_ID),
                    ipbCookie(SiteSessionManager.KEY_IPB_PASS_HASH),
                ),
                displayName = "tester",
                gallerySite = Settings.SITE_EX,
                lastModified = 10_000,
                deviceId = "android-test",
                deleted = false,
            ),
            "android-test",
        )
    }

    @Test
    fun `initGallerySite is the only PostConstruct entry point`() {
        val lifecycleMethods = SiteSessionManager::class.java.declaredMethods
            .filter { it.isAnnotationPresent(PostConstruct::class.java) }
        assertEquals(
            1, lifecycleMethods.size,
            "exactly one @PostConstruct method is allowed — a second one re-runs the startup restore (double-restore regression)",
        )
        assertEquals("initGallerySite", lifecycleMethods.single().name)

        val restore = SiteSessionManager::class.java.getDeclaredMethod("restorePersistedSession")
        assertFalse(
            restore.isAnnotationPresent(PostConstruct::class.java),
            "restorePersistedSession must not carry @PostConstruct; initGallerySite already delegates to it",
        )
    }

    @Test
    fun `simulated Spring lifecycle restores the persisted session exactly once`() {
        seedPersistedSession()
        // Simulate the persisted site selection: serverConfig would hold "1" after the seed.
        `when`(serverConfig.get(ServerConfigService.KEY_SITE_GALLERY, Settings.SITE_E.toString())).thenReturn("1")

        val restarted = newManager()
        val logbackLogger = LoggerFactory.getLogger(SiteSessionManager::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val previousLevel = logbackLogger.level
        logbackLogger.level = Level.INFO
        logbackLogger.addAppender(appender)
        try {
            // Simulate the Spring lifecycle: invoke every @PostConstruct method exactly once.
            SiteSessionManager::class.java.declaredMethods
                .filter { it.isAnnotationPresent(PostConstruct::class.java) }
                .forEach { it.invoke(restarted) }
        } finally {
            logbackLogger.detachAppender(appender)
            logbackLogger.level = previousLevel
            appender.stop()
        }

        val restores = appender.list.count { it.formattedMessage.contains("Restored persisted Gallery Site session") }
        assertEquals(1, restores, "the persisted session must be restored exactly once per boot (saw $restores)")
        assertTrue(restarted.hasSignedIn(), "cookies must be rehydrated by the restore")
        assertTrue(Settings.isLogin(), "core login flag must be on after the restore")
        assertEquals(Settings.SITE_EX, Settings.getGallerySite(), "initGallerySite must still apply the persisted site selection")
    }
}
