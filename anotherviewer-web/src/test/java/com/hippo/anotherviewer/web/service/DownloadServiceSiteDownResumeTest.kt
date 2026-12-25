package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.util.Optional
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.context.ApplicationEventPublisher

/**
 * P0-1 后续：站点熔断（site-down）自动恢复生命周期测试（DownloadService 侧）。
 *
 * 覆盖（对应修复规格 1-6 条）：
 * 1. 门语义：熔断冷却期门控 → state=0 + ERROR_SITE_DOWN 标记（而非旧 state=4 死行），
 *    并排定冷却到期续跑定时器；
 * 2. 熔断解除续跑：cooldown=1ms + probe 恒成功，半开探测解除熔断后，
 *    resumeDownloadsAfterBan 把标记行经 startDownload 接回；
 * 3. 启动恢复排定：熔断期 recoverOrphanedDownloads 返回 0，但续跑定时器被排定
 *    （单飞防重复排定）；
 * 4. resume 过滤矩阵：SITE_DOWN 标记/ban/页数失败行被接回；INCOMPLETE（P0-2 限量
 *    哲学：resume 路径无上限，不能喂大族；由启动恢复限量 500 路径接回）、用户手动
 *    暂停、用户取消行不接；
 * 5. 重排收敛：仍 blocked 时 resume 不接行且重排定时器；手动触发已捕获的定时器
 *    回调模拟「提前到期」（冷却被半开探测失败延长的生产场景）——回调复位单飞标志
 *    后再次重排，仍不接行。
 *
 * 确定性：熔断状态全部由注入 probe lambda 的真实 EhAvailabilityService 驱动（绝不
 * 触网，probeUrl 仅名义）。「续跑定时器被排定」的断言用 getDeclaredField 把
 * DownloadService 私有 delayedScheduler 字段（声明类型 ScheduledExecutorService，
 * 沿用 GalleryServiceTest.searchCache / SecurityConfigTest.authorizationManager 的
 * 反射惯例；规格要求不为测试改主源可见性）替换为 mock，doAnswer 捕获排定的
 * Runnable——定时器最小钳制 15s，「等自然到期」在 2s sleep 预算内不可行；且
 * ScheduledThreadPoolExecutor 内部 DelayedWorkQueue 不支持 poll 未到期任务
 * （实测返回 null），故采用 mock 捕获而非队列观察。
 */
class DownloadServiceSiteDownResumeTest {

    @TempDir
    lateinit var tempDir: java.io.File

    private lateinit var downloadRepository: DownloadInfoRepository
    private lateinit var labelRepository: DownloadLabelRepository
    private lateinit var downloadDirIndex: DownloadDirIndex
    private lateinit var historyRepository: HistoryInfoRepository
    private lateinit var config: SiteCoreConfigProperties

    /** 调度器 mock：捕获续跑定时器排定的 Runnable（可断言排定、可手动触发），替换进 DownloadService.delayedScheduler 私有字段。 */
    private lateinit var scheduler: ScheduledExecutorService
    private val capturedRunnables = mutableListOf<Runnable>()
    private var service: DownloadService? = null

    @BeforeEach
    fun setUp() {
        downloadRepository = mock(DownloadInfoRepository::class.java)
        labelRepository = mock(DownloadLabelRepository::class.java)
        downloadDirIndex = mock(DownloadDirIndex::class.java)
        historyRepository = mock(HistoryInfoRepository::class.java)
        // download.path 指到临时目录，不污染模块 CWD（同 DownloadServiceRecoveryBatchTest）。
        config = SiteCoreConfigProperties().apply {
            dataDir = tempDir.absolutePath
            download.path = java.io.File(tempDir, "downloads").absolutePath
        }
        capturedRunnables.clear()
        scheduler = mock(ScheduledExecutorService::class.java)
        // 只拦截生产路径会调用的 schedule(Runnable, long, TimeUnit) 重载：捕获参数、
        // 不真实排定（返回值被生产代码忽略；测试全程不产生任何调度线程）。
        doAnswer { inv ->
            capturedRunnables.add(inv.getArgument(0))
            null
        }.`when`(scheduler).schedule(any(Runnable::class.java), anyLong(), any(TimeUnit::class.java))
    }

    @AfterEach
    fun tearDown() {
        // destroy() 对 mock 调度器 shutdownNow() 是空操作；服务内真实执行器因字段替换
        // 从未收到任务、workerPool 从未提交任务，无线程泄漏。
        service?.destroy()
        service = null
    }

    // ── 构造助手 ──

    private fun stubProvider(name: String): CurrentUsernameProvider =
        mock(CurrentUsernameProvider::class.java)
            .apply { `when`(currentUsername()).thenReturn(name) }

    /** EhAvailabilityService 直构：注入 probe lambda（半开探测绝不触网），阈值/冷却用注入小值。 */
    private fun newAvailability(
        threshold: Int = 1,
        cooldownMs: Long = 60_000L,
        probeResult: () -> Boolean = { false },
    ) = EhAvailabilityService(
        directProxyManager(), "https://e-hentai.org", 5000,
        probe = probeResult,
        siteFailureThreshold = threshold,
        siteDownCooldownMs = cooldownMs,
    )

    /**
     * 仿 EhAvailabilitySiteDownTest.directProxyManager()：probeClient() 用
     * webProxyManager.selector()/authenticator() 构建 OkHttp——裸 mock 二者返回 null，
     * 客户端会落到不可控的默认代理选择（踩过的坑）；此处显式钉直连。本组测试全程注入
     * probe lambda（probeHttp 永不真跑），仍按规格统一钉死代理消除隐患。
     */
    private fun directProxyManager(): WebProxyManager {
        val m = mock(WebProxyManager::class.java)
        `when`(m.selector()).thenReturn(object : ProxySelector() {
            override fun select(uri: java.net.URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, ioe: IOException) {}
        })
        `when`(m.authenticator()).thenReturn(okhttp3.Authenticator { _, _ -> null })
        return m
    }

    /** DownloadService 直构（风格同 DownloadServiceRecoveryBatchTest）并把 delayedScheduler 私有字段替换为 mock 调度器。 */
    private fun newService(availability: EhAvailabilityService): DownloadService {
        val svc = DownloadService(
            downloadRepository,
            labelRepository,
            config,
            mock(ApplicationEventPublisher::class.java),
            mock(ImageCacheService::class.java),
            mock(SiteSessionManager::class.java),
            mock(GalleryLookupService::class.java),
            mock(ServerConfigService::class.java),
            availability,
            downloadDirIndex,
            historyRepository,
            stubProvider("test-user"),
        )
        val field = DownloadService::class.java.getDeclaredField("delayedScheduler")
        field.isAccessible = true
        field.set(svc, scheduler)
        service = svc
        return svc
    }

    /** spy：记录 startDownload 收到的 id 顺序，恒返回「入队成功」（不触真实队列/库，同 RecoveryBatchTest）。 */
    private fun spyRecordingStarts(base: DownloadService, startedIds: MutableList<Long>): DownloadService {
        val spied = spy(base)
        doAnswer { inv ->
            startedIds.add(inv.getArgument<Long>(0))
            true
        }.`when`(spied).startDownload(anyLong())
        return spied
    }

    /** 每 10ms 轮询 isBlocked 直至解除或超时（同 EhAvailabilitySiteDownTest.awaitUnblocked）。 */
    private fun awaitUnblocked(a: EhAvailabilityService, timeoutMs: Long = 2000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!a.isBlocked()) return true
            Thread.sleep(10)
        }
        return !a.isBlocked()
    }

    // ── 1. 门语义 ──

    @Test
    fun `gate during circuit cooldown marks row paused with site-down marker and schedules resume timer`() {
        val availability = newAvailability(threshold = 1, cooldownMs = 60_000L)
        availability.reportSiteRequestFailure("emptyBody2xx")
        assertTrue(availability.isBlocked(), "阈值 1 的失败应触发熔断")
        assertTrue(availability.isSiteDown(), "新访问器应反映熔断冷却中")
        val svc = newService(availability)
        val row = DownloadInfoEntity().apply { id = 1L; gid = 101L; state = 1 }
        `when`(downloadRepository.findById(1L)).thenReturn(Optional.of(row))

        val started = svc.startDownload(1L)

        assertFalse(started, "熔断冷却期门控不应入队")
        // 站点熔断是瞬态不可达：退回待跑（state=0）+ 熔断标记，而非旧普通 DOWN 的 state=4 死行。
        assertEquals(0, row.state, "熔断门控行应退回待跑")
        assertEquals(DownloadService.ERROR_SITE_DOWN, row.error)
        assertEquals(1, capturedRunnables.size, "门控应排定冷却到期续跑定时器")
    }

    // ── 2. 熔断解除续跑 ──

    @Test
    fun `resume after circuit lifts picks up site-down marked rows`() {
        // P2-1 注：cooldown 1ms + 不做「触发后立即 blocked」断言（1ms 冷却下断言前冷却
        // 可能已过期，且该调用自身会 spawn 异步探测——见 EhAvailabilitySiteDownTest
        // 同类测试注释）；只轮询等待半开探测成功解除。
        var probeOk = true // 可变布尔控制 probe 结果
        val availability = newAvailability(threshold = 1, cooldownMs = 1L, probeResult = { probeOk })
        availability.reportSiteRequestFailure("emptyBody2xx")
        assertTrue(awaitUnblocked(availability), "冷却到期后半开探测成功应解除熔断")
        assertFalse(availability.isSiteDown())
        val svc = newService(availability)

        // 熔断冷却期由门控写入的标记行（state=0 + ERROR_SITE_DOWN；门控语义由测试 1 钉住）。
        val marked = DownloadInfoEntity().apply {
            id = 2L; gid = 202L; state = 0; error = DownloadService.ERROR_SITE_DOWN
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(marked))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())
        val startedIds = mutableListOf<Long>()
        val spied = spyRecordingStarts(svc, startedIds)

        spied.resumeDownloadsAfterBan()

        // 标记行被 startDownload 接回（生产中 startDownload 会把 state 复位待跑并入队；
        // 此处按既有 ban 续跑测试模式钉「接回」契约）。
        assertEquals(listOf(2L), startedIds)
    }

    // ── 3. 启动恢复排定 ──

    @Test
    fun `startup recovery during site-down returns zero but schedules resume timer single-flight`() {
        val availability = newAvailability(threshold = 1, cooldownMs = 60_000L)
        availability.reportSiteRequestFailure("emptyBody2xx")
        val svc = newService(availability)

        assertEquals(0, svc.recoverOrphanedDownloads(), "熔断早退不应重新入队任何行")
        assertEquals(1, capturedRunnables.size, "熔断型不可达应排定到期续跑定时器")
        // 第二次触发：单飞 CAS 空转，不重复排定。
        assertEquals(0, svc.recoverOrphanedDownloads())
        assertEquals(1, capturedRunnables.size, "单飞应防重复排定")
    }

    // ── 4. resume 过滤矩阵 ──

    @Test
    fun `resume filter picks up site-down banned page-count rows but not incomplete paused cancelled`() {
        // 「熔断已解除」态：mock isBlocked=false（过滤逻辑与解除方式无关；真实解除
        // 流程由测试 2 钉住）。
        val availability = mock(EhAvailabilityService::class.java)
        `when`(availability.isBlocked()).thenReturn(false)
        val svc = newService(availability)

        val siteDownRow = DownloadInfoEntity().apply {
            id = 41L; gid = 401L; state = 0; error = DownloadService.ERROR_SITE_DOWN
        }
        val userPaused = DownloadInfoEntity().apply { id = 43L; gid = 403L; state = 0 }
        val incompleteRow = DownloadInfoEntity().apply {
            id = 42L; gid = 402L; state = 4
            error = DownloadService.ERROR_INCOMPLETE_PREFIX + "3 of 10 pages completed"
        }
        val cancelledRow = DownloadInfoEntity().apply {
            id = 44L; gid = 404L; state = 4; error = DownloadService.ERROR_CANCELLED
        }
        val bannedRow = DownloadInfoEntity().apply {
            id = 45L; gid = 405L; state = 0; error = DownloadService.ERROR_BANNED
        }
        val pageCountRow = DownloadInfoEntity().apply {
            id = 46L; gid = 406L; state = 4; done = 0; total = 0
            error = "Failed to fetch page count for gallery 406"
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(0))
            .thenReturn(listOf(siteDownRow, userPaused, bannedRow))
        `when`(downloadRepository.findByStateAndDeletedFalse(4))
            .thenReturn(listOf(incompleteRow, cancelledRow, pageCountRow))
        val startedIds = mutableListOf<Long>()
        val spied = spyRecordingStarts(svc, startedIds)

        spied.resumeDownloadsAfterBan()

        // 接回：熔断标记（新增）、ban（既有）、页数失败（既有过滤，按修正保留）。
        // 不接：INCOMPLETE——P0-2 限量哲学：resume 路径无上限，熔断解除时点 state=4
        // 的 incomplete 行可能成批存在（生产曾一次推迟上万行），喂大族会对死站点重燃
        // 全量空转；它们由下次重启的启动恢复限量 500 路径接回。用户手动暂停（无标记）
        // 与用户取消行不碰。
        assertEquals(listOf(41L, 45L, 46L), startedIds)
    }

    // ── 5. 重排收敛 ──

    @Test
    fun `resume while still blocked reschedules without picking up rows and converges after early timer fire`() {
        // cooldown 60s + probe 恒失败：熔断全程活跃；「定时器提前到期」（生产中冷却被
        // 半开探测失败延长的场景）用手动触发已捕获的定时器回调模拟。
        val availability = newAvailability(threshold = 1, cooldownMs = 60_000L)
        availability.reportSiteRequestFailure("emptyBody2xx")
        val svc = newService(availability)
        val marked = DownloadInfoEntity().apply {
            id = 5L; gid = 505L; state = 0; error = DownloadService.ERROR_SITE_DOWN
        }
        `when`(downloadRepository.findByStateAndDeletedFalse(0)).thenReturn(listOf(marked))
        `when`(downloadRepository.findByStateAndDeletedFalse(4)).thenReturn(emptyList())

        // 仍 blocked：早退不接行（仓库根本不被查询），按到期时刻重排定时器。
        svc.resumeDownloadsAfterBan()
        assertEquals(1, capturedRunnables.size, "熔断仍活跃应重排续跑定时器")
        verify(downloadRepository, never()).findByStateAndDeletedFalse(anyInt())

        // 模拟定时器提前到期：回调复位单飞标志后再走 resume——仍 blocked → 再次重排，
        // 仍不接行（新定时器按当时的 siteDownUntilMs 计算延迟）。
        capturedRunnables.last().run()
        assertEquals(2, capturedRunnables.size, "提前到期重排后新定时器应被排定")
        verify(downloadRepository, never()).findByStateAndDeletedFalse(anyInt())
        assertEquals(0, marked.state, "行在熔断期保持原态")
        assertEquals(DownloadService.ERROR_SITE_DOWN, marked.error)
    }
}