package com.hippo.anotherviewer.web.integration

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.client.parser.GalleryListParser
import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.service.BlockFilterService
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SiteSessionManager
import com.hippo.anotherviewer.web.service.SubscriptionBudgetService
import com.hippo.anotherviewer.web.service.SubscriptionMetaCacheService
import com.hippo.anotherviewer.web.service.SubscriptionRefreshService
import com.hippo.anotherviewer.web.service.SubscriptionRuleEngine
import com.hippo.anotherviewer.web.service.SyncClock
import com.hippo.anotherviewer.web.service.SyncService
import com.hippo.anotherviewer.web.service.WebProxyManager
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.MockedStatic
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 功能①端到端编排链路（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3）。
 *
 * 刻意**不是** @SpringBootTest：只有 [SubscriptionRefreshService] 与真实
 * [SubscriptionRuleEngine] 是生产件，三张表的仓库是内存替身
 * （[AutoHarvestFakes]）、下载服务是「记账 + gid 幂等」替身、预算是真实例
 * + map 背书配置。上游 core 静态 [SiteEngine.getGalleryList] 用 mockStatic
 * 打桩（既有约定，见 GalleryFeedServiceTest / GallerySearchUrlTest）——它是
 * 服务与 core 之间唯一的缝：URL 与 mode 仍由真正的 ListUrlBuilder 拼，本测试
 * 只喂回列表结果。
 *
 * 覆盖的不变量：
 *  - 新 gid 才成为候选，已见 gid 第二轮静默跳过；
 *  - ACCEPT → addDownload + startDownload 各一次，判定行带 actedOn；
 *  - REJECT → 落 REJECT 判定行，第二轮不重评、不重记；
 *  - availability.isBlocked() → 整轮静默跳过（EH_UNAVAILABLE）且零上游请求；
 *  - gid 级判定缓存：已有判定行的 gid 即使重新出现也不重记。
 */
class AutoHarvestFlowTest {

    // ── 替身与真件 ────────────────────────────────────────────────

    private val ruleRepo = FakeRuleRepository()
    private val seenRepo = FakeSeenRepository()
    private val triageRepo = FakeTriageDecisionRepository()
    private val downloadInfoRepo = FakeDownloadInfoRepository()
    private val filterRepo = FakeFilterRepository()
    private val downloadService = FakeDownloadService(downloadInfoRepo)

    private val configStore = ConcurrentHashMap<String, String>()
    private val serverConfig = mock(ServerConfigService::class.java)
    private val budget = SubscriptionBudgetService(serverConfig)

    // probe 注入为恒 false：本测试从不调 probeNow，状态机只经 recordFailure 驱动。
    private val availability = EhAvailabilityService(mock(WebProxyManager::class.java), "https://example.invalid", 1_000L) { false }
    private val sessionManager = mock(SiteSessionManager::class.java)
    private val okHttpClient = OkHttpClient()

    private lateinit var engine: MockedStatic<SiteEngine>
    private lateinit var service: SubscriptionRefreshService

    /** 上游回包队列（每次 getGalleryList 消费一页）；[fetchCount] 记实际调用数。 */
    private val pages = mutableListOf<GalleryListParser.Result>()
    private val fetchCount = AtomicLong()

    @BeforeEach
    fun setUp() {
        pages.clear()
        fetchCount.set(0)
        configStore.clear()
        `when`(serverConfig.getLong(any(), anyLong()))
            .thenAnswer { inv -> configStore[inv.getArgument<String>(0)]?.toLongOrNull() ?: inv.getArgument<Long>(1) }
        `when`(serverConfig.set(any(), any<String>()))
            .thenAnswer { inv -> configStore[inv.getArgument<String>(0)] = inv.getArgument<String>(1) }
        `when`(serverConfig.getBoolean(any(), anyBoolean()))
            .thenAnswer { inv ->
                configStore[inv.getArgument<String>(0)]?.toBooleanStrictOrNull() ?: inv.getArgument<Boolean>(1)
            }
        // 会话健康：requireValidSession 是 void，mock 默认即视为已登录；client 显式给出。
        `when`(sessionManager.okHttpClient).thenReturn(okHttpClient)

        engine = stubEngine { _ ->
            val idx = (fetchCount.getAndIncrement()).toInt()
            pages.getOrElse(idx) { page(emptyList()) }.also { r ->
                // 真实解析器从 a#unext 读 nextHref；fake 必须同样广播“还有下一页”，
                // 否则刷新服务的 URL 游标会认为列表已到底。
                if (r.pages > idx + 1 && r.galleryInfoList.isNotEmpty()) {
                    r.nextHref = "https://e-hentai.org/?page=${idx + 2}"
                }
            }
        }

        service = SubscriptionRefreshService(
            ruleRepository = ruleRepo,
            seenRepository = seenRepo,
            triageRepository = triageRepo,
            downloadInfoRepository = downloadInfoRepo,
            downloadService = downloadService,
            sessionManager = sessionManager,
            availability = availability,
            serverConfig = serverConfig,
            budget = budget,
            syncClock = SyncClock(),
            usernameProvider = CurrentUsernameProvider(),
            ruleEngine = SubscriptionRuleEngine(),
            blockFilterService = BlockFilterService(
                filterRepo,
                SyncClock(),
                CurrentUsernameProvider(),
                mock(SyncService::class.java),
                // 规则仓库：本用例不涉及「规则是否消费标签」，给空实现即可。
                mock(com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository::class.java)
                    .also {
                        org.mockito.Mockito.`when`(
                            it.findByEnabledTrueAndDeletedFalseOrderByIdAsc(),
                        ).thenReturn(emptyList())
                    },
            ),
            // 元数据缓存：本用例只验证刷新编排，缓存用 mock（写入是副作用，不影响判定）。
            metaCache = mock(SubscriptionMetaCacheService::class.java),
        )
    }

    @AfterEach
    fun tearDown() {
        if (!engine.isClosed) engine.close()
    }

    /** 以 [responder] 打桩上游列表调用（参数是被请求的 URL）。 */
    private fun stubEngine(responder: (String) -> GalleryListParser.Result): MockedStatic<SiteEngine> =
        mockStatic(SiteEngine::class.java).also { stub ->
            stub.`when`<GalleryListParser.Result> {
                SiteEngine.getGalleryList(any(), any(), any<String>(), anyInt())
            }.thenAnswer { inv -> responder(inv.getArgument<String>(2)) }
        }

    // ── 用例 ──────────────────────────────────────────────────────

    @Test
    fun `new gids on the first refresh become candidates`() {
        val rule = ruleRepo.save(rule(id = 1L))
        pages += page(listOf(gallery(1001L), gallery(1002L)))

        val summary = service.refresh()

        assertEquals(1, summary.rulesRun)
        assertEquals(2, summary.newCandidates)
        assertEquals(setOf(1001L, 1002L), seenRepo.findBySubscriptionId(rule.id).map { it.gid }.toSet())
    }

    @Test
    fun `ACCEPT candidate triggers addDownload and startDownload once with the rule label`() {
        ruleRepo.save(rule(id = 7L, label = 3))
        pages += page(listOf(gallery(2001L, title = "Original Album")))

        val summary = service.refresh()

        assertEquals(1, summary.newCandidates)
        assertEquals(1, summary.accepted)
        assertEquals(1, summary.downloadsStarted)
        assertEquals(1, downloadService.addCalls.size)
        assertEquals(1, downloadService.startCalls.size)
        val request = downloadService.addCalls.single()
        assertEquals(2001L, request.gid)
        assertEquals("token-2001", request.token)
        assertEquals("Original Album", request.title)
        assertEquals(3, request.label, "下载行带规则 label")
    }

    @Test
    fun `ACCEPT writes an ACCEPT decision linked to the download row`() {
        ruleRepo.save(rule(id = 7L))
        pages += page(listOf(gallery(2002L)))

        service.refresh()

        val decision = triageRepo.findByGid(2002L)
        assertNotNull(decision)
        assertEquals("ACCEPT", decision!!.verdict)
        assertEquals("rule", decision.source)
        assertEquals(7L, decision.subscriptionId)
        assertNotNull(decision.actedOn, "ACCEPT 且已落地时 actedOn 指向下载行")
        assertEquals(1.0f, decision.confidence)
    }

    @Test
    fun `AMBIGUOUS also lands a download and keeps the PENDING verdict`() {
        // 必含标签既不在 candidate 标签里也不冲突 → 信息不足 → AMBIGUOUS。
        // 2026-12-06 起收件箱不再是中转站：模糊项同样直接进下载目录，判定仍记
        // PENDING、actedOn 指向下载行，留给后续 LLM 精判复看。
        ruleRepo.save(rule(id = 11L, params = SubscriptionRuleParams(includeTags = listOf("wanted"))))
        pages += page(listOf(gallery(4001L)))

        val summary = service.refresh()

        assertEquals(1, summary.ambiguous)
        assertEquals(0, summary.accepted)
        assertEquals(1, summary.downloadsStarted, "模糊项同样自动下载")
        assertEquals(1, downloadService.addCalls.size)
        assertEquals(4001L, downloadService.addCalls.single().gid)
        val decision = triageRepo.findByGid(4001L)
        assertNotNull(decision)
        assertEquals("PENDING", decision!!.verdict, "verdict 保留「模糊」信息")
        assertNotNull(decision.actedOn, "actedOn 指向已落地的下载行")
    }

    @Test
    fun `REJECT writes a REJECT decision and records no download`() {        ruleRepo.save(rule(id = 9L, params = SubscriptionRuleParams(uploader = "wanted-uploader")))
        // uploader 明确不符 → 硬拒。
        pages += page(listOf(gallery(3001L, uploader = "someone-else")))

        val summary = service.refresh()

        assertEquals(1, summary.rejected)
        assertEquals(0, summary.accepted)
        assertEquals(0, summary.downloadsStarted)
        assertTrue(downloadService.addCalls.isEmpty())
        val decision = triageRepo.findByGid(3001L)
        assertNotNull(decision)
        assertEquals("REJECT", decision!!.verdict)
        assertNull(decision.actedOn)
    }

    @Test
    fun `REJECT is not re-recorded and not re-evaluated on the second refresh`() {
        ruleRepo.save(rule(id = 9L, params = SubscriptionRuleParams(uploader = "wanted-uploader")))
        val rejected = gallery(3002L, uploader = "nobody")
        // 第二轮同一 gid 再次出现，但 seen 水位会先把它挡掉。
        pages += page(listOf(rejected))
        pages += page(listOf(rejected))

        service.refresh()
        val firstRow = triageRepo.findByGid(3002L)
        assertNotNull(firstRow)
        val firstStamp = firstRow!!.lastModified

        val second = service.refresh()

        assertEquals(0, second.newCandidates, "已见 gid 不进候选")
        assertEquals(0, second.rejected, "第二轮不再判这条规则")
        assertEquals(1, triageRepo.findAll().count { it.gid == 3002L }, "REJECT 行只存在一行")
        assertEquals(firstStamp, triageRepo.findByGid(3002L)!!.lastModified, "REJECT 行不重写")
    }

    @Test
    fun `REJECT row survives a re-evaluation of the same gid`() {
        ruleRepo.save(rule(id = 9L, params = SubscriptionRuleParams(uploader = "wanted-uploader")))
        val rejected = gallery(3003L, uploader = "nobody")
        pages += page(listOf(rejected))
        pages += page(listOf(rejected))

        service.refresh()
        val firstStamp = triageRepo.findByGid(3003L)!!.lastModified
        // 清掉去重水位，逼第二轮重新走到规则引擎——判定缓存必须仍然生效。
        seenRepo.deleteBySubscriptionId(9L)

        val second = service.refresh()

        assertEquals(1, second.newCandidates, "水位清空后 gid 会再次出现")
        assertEquals(1, second.rejected, "规则引擎照常再判一次")
        assertEquals(1, triageRepo.findAll().count { it.gid == 3003L }, "判定行不新增")
        assertEquals(firstStamp, triageRepo.findByGid(3003L)!!.lastModified, "既有判定行不重写")
    }

    @Test
    fun `an already-seen gid is skipped on the second run`() {
        ruleRepo.save(rule(id = 5L))
        pages += page(listOf(gallery(4001L), gallery(4002L)))
        pages += page(listOf(gallery(4001L), gallery(4002L), gallery(4003L)))

        val first = service.refresh()
        assertEquals(2, first.newCandidates)

        val second = service.refresh()

        assertEquals(1, second.newCandidates, "只有 4003 是新的")
        assertEquals(setOf(4001L, 4002L, 4003L), seenRepo.findBySubscriptionId(5L).map { it.gid }.toSet())
        assertEquals(3, seenRepo.count(), "已见 gid 不重复落水位")
    }

    @Test
    fun `existing decision row for a gid suppresses a second record`() {
        ruleRepo.save(rule(id = 11L))
        // 预置一行外部判定（例如功能② LLM 已判过），且该 gid 未进 seen 水位。
        triageRepo.save(TriageDecisionEntity().apply {
            gid = 5001L
            verdict = "PENDING"
            subscriptionId = 11L
            createdAt = 1L
        })
        pages += page(listOf(gallery(5001L)))

        val summary = service.refresh()

        assertEquals(1, summary.newCandidates)
        assertEquals(1, triageRepo.findAll().count { it.gid == 5001L }, "gid 已有判定行 → 不重记")
        assertEquals("PENDING", triageRepo.findByGid(5001L)!!.verdict, "原判定不被覆盖")
    }

    @Test
    fun `availability blocked skips the whole round silently without touching upstream`() {
        ruleRepo.save(rule(id = 1L))
        availability.recordFailure("probe failed")
        pages += page(listOf(gallery(6001L)))

        val summary = service.refresh()

        assertEquals("EH_UNAVAILABLE", summary.skippedReason)
        assertEquals(0, summary.rulesRun)
        assertEquals(0, summary.newCandidates)
        assertEquals(0L, fetchCount.get(), "熔断时一次上游都不拉")
        assertEquals(0L, seenRepo.count())
        assertEquals(0L, triageRepo.count())
        verify(sessionManager, never()).requireValidSession()
    }

    @Test
    fun `blocked round leaves rule watermarks untouched`() {
        val rule = ruleRepo.save(rule(id = 2L))
        availability.recordFailure("probe failed")

        service.refresh()

        assertEquals(0L, rule.lastRunAt, "整轮跳过不动规则水位")
        assertNull(rule.lastResult)
    }

    @Test
    fun `request count no longer blocks fetching`() {
        ruleRepo.save(rule(id = 1L))
        // 计数很高也不再拦截：配额已取消，只保留 509 冷却。
        repeat(1_000) { budget.recordFetch() }
        pages += page(listOf(gallery(7101L)))

        val summary = service.refresh()

        assertNull(summary.skippedReason, "计数不再触发 BUDGET_FETCH")
        assertEquals(1L, fetchCount.get(), "仍然会去上游拉")
    }

    @Test
    fun `auto-download count no longer blocks downloading`() {
        ruleRepo.save(rule(id = 1L))
        repeat(1_000) { budget.recordAutoDownload() }
        pages += page(listOf(gallery(7001L)))

        val summary = service.refresh()

        assertEquals(1, summary.accepted)
        assertEquals(
            1,
            summary.downloadsStarted,
            "配额取消后命中即入队，不再受日计数限制",
        )
        assertEquals(1, downloadService.addCalls.size)
        assertEquals("ACCEPT", triageRepo.findByGid(7001L)!!.verdict)
        assertNotNull(triageRepo.findByGid(7001L)!!.actedOn)
    }

    @Test
    fun `a candidate that could not be downloaded is retried on the next round`() {
        ruleRepo.save(rule(id = 1L))
        pages += page(listOf(gallery(7002L)))

        // 让下载落地失败（模拟磁盘满/服务异常）：这一轮不该把它记入 seen。
        downloadService.addResult = false
        val first = service.refresh()
        assertEquals(1, first.accepted)
        assertEquals(0, first.downloadsStarted)

        // 下一轮仍能看到同一个候选（没被 seen 水位吞掉）。
        pages += page(listOf(gallery(7002L)))
        downloadService.addResult = true
        val second = service.refresh()
        assertEquals(1, second.accepted, "失败的候选必须留着重试")
        assertEquals(1, second.downloadsStarted)
    }

    @Test
    fun `second page is fetched when the first page advertises more pages`() {
        ruleRepo.save(rule(id = 1L))
        pages += page(listOf(gallery(8001L)), totalPages = 5)
        pages += page(listOf(gallery(8002L)), totalPages = 5)

        val summary = service.refresh()

        assertEquals(2, summary.newCandidates)
        assertEquals(2L, fetchCount.get(), "MAX_PAGES_PER_ROUND=2 内翻页")
    }

    @Test
    fun `empty first page stops the round`() {
        ruleRepo.save(rule(id = 1L))
        pages += page(emptyList())

        val summary = service.refresh()

        assertEquals(1, summary.rulesRun)
        assertEquals(0, summary.newCandidates)
        assertEquals(1L, fetchCount.get(), "首屏空结果不再翻页")
    }

    @Test
    fun `disabled rules are not run`() {
        ruleRepo.save(rule(id = 1L, enabled = false))

        val summary = service.refresh()

        assertEquals("NO_ENABLED_RULES", summary.skippedReason)
        assertEquals(0L, fetchCount.get())
    }

    @Test
    fun `rule id filter runs only that rule`() {
        ruleRepo.save(rule(id = 1L))
        ruleRepo.save(rule(id = 2L, name = "second"))
        pages += page(listOf(gallery(9101L)))

        val summary = service.refresh(ruleIdFilter = 2L)

        assertEquals(1, summary.rulesRun)
        assertEquals(2L, seenRepo.findBySubscriptionId(2L).single().subscriptionId)
        assertTrue(seenRepo.findBySubscriptionId(1L).isEmpty())
    }

    @Test
    fun `rate limited upstream opens the budget cooldown instead of failing the round`() {
        ruleRepo.save(rule(id = 1L))
        engine.close()
        engine = stubEngine { throw RuntimeException("509 rate limited") }

        val summary = service.refresh()

        assertEquals(1, summary.rulesRun, "限流不算整轮失败，规则仍收尾")
        assertEquals(0, summary.newCandidates)
        assertTrue(budget.isRateLimited(), "509 触发冷却")
        assertFalse(budget.canFetch())
    }

    @Test
    fun `fetch failure that is not a rate limit leaves the cooldown closed`() {
        ruleRepo.save(rule(id = 1L))
        engine.close()
        engine = stubEngine { throw RuntimeException("connection reset") }

        val summary = service.refresh()

        assertEquals(1, summary.rulesRun)
        assertEquals(0, summary.newCandidates)
        assertFalse(budget.isRateLimited())
        assertTrue(budget.canFetch())
    }

    @Test
    fun `rule watermark records the round counters`() {
        val rule = ruleRepo.save(rule(id = 1L))
        pages += page(listOf(gallery(9201L)))

        service.refresh()

        assertTrue(rule.lastRunAt > 0L)
        assertEquals("new=1 accept=1 reject=0 ambiguous=0", rule.lastResult)
    }

    // ── 移动端拉黑（filter 表经 sync 上行）──────────────────────────

    @Test
    fun `mobile uploader block rejects the candidate and records no download`() {
        // Android「Block the uploader」→ filter(type=1) 经 sync 落到服务端。
        ruleRepo.save(rule(id = 1L))
        filterRepo.insert(BlockFilterService.MODE_UPLOADER, "blocked-artist")
        pages += page(listOf(gallery(10_001L, uploader = "blocked-artist")))

        val summary = service.refresh()

        assertEquals(1, summary.rejected)
        assertEquals(0, summary.downloadsStarted)
        assertTrue(downloadService.addCalls.isEmpty(), "拉黑上传者不该进下载")
        val decision = triageRepo.findByGid(10_001L)!!
        assertEquals("REJECT", decision.verdict)
        assertTrue(decision.rationale!!.contains("blocked uploader"), decision.rationale!!)
    }

    @Test
    fun `mobile tag block wins over a rule that would otherwise accept`() {
        // 规则本身无谓词（纯拉取流）——拉黑必须是独立于规则的最高优先级谓词。
        ruleRepo.save(rule(id = 1L))
        filterRepo.insert(BlockFilterService.MODE_TAG, "netorare")
        pages += page(listOf(gallery(10_002L, tags = arrayOf("language:chinese", "misc:netorare"))))

        val summary = service.refresh()

        assertEquals(0, summary.accepted)
        assertEquals(1, summary.rejected)
        assertTrue(downloadService.addCalls.isEmpty())
    }

    @Test
    fun `mobile tag namespace block rejects every tag under that namespace`() {
        // Android 的 MODE_TAG_NAMESPACE：整个命名空间拉黑（如 female）。
        ruleRepo.save(rule(id = 1L))
        filterRepo.insert(BlockFilterService.MODE_TAG_NAMESPACE, "female")
        pages += page(
            listOf(
                gallery(10_003L, tags = arrayOf("female:yuri")),
                gallery(10_004L, tags = arrayOf("male:yaoi")),
            ),
        )

        val summary = service.refresh()

        assertEquals(1, summary.rejected, "只有 female 下的标签被拦")
        assertEquals(1, summary.accepted, "male:yaoi 不在拉黑命名空间内")
        assertEquals(1, summary.downloadsStarted)
        assertEquals(10_004L, downloadService.addCalls.single().gid)
    }

    @Test
    fun `mobile title block rejects a matching title`() {
        ruleRepo.save(rule(id = 1L))
        filterRepo.insert(BlockFilterService.MODE_TITLE, "ugly")
        pages += page(listOf(gallery(10_005L, title = "Ugly Compilation")))

        val summary = service.refresh()

        assertEquals(1, summary.rejected)
        assertTrue(downloadService.addCalls.isEmpty())
    }

    @Test
    fun `disabled or tombstoned mobile filters do not block`() {
        // Android 上过滤器可被开关/删除；停用与墓碑行都不该生效。
        ruleRepo.save(rule(id = 1L))
        filterRepo.insert(BlockFilterService.MODE_UPLOADER, "blocked-artist", enabled = false)
        filterRepo.insert(BlockFilterService.MODE_TAG, "netorare", deleted = true)
        pages += page(
            listOf(
                gallery(10_006L, uploader = "blocked-artist"),
                gallery(10_007L, tags = arrayOf("misc:netorare")),
            ),
        )

        val summary = service.refresh()

        assertEquals(2, summary.accepted)
        assertEquals(2, summary.downloadsStarted)
    }

    // ── 构造器 ────────────────────────────────────────────────────

    private fun rule(
        id: Long,
        name: String = "rule-$id",
        label: Int = 0,
        enabled: Boolean = true,
        params: SubscriptionRuleParams? = null,
    ) = SubscriptionRuleEntity().apply {
        this.id = id
        this.name = name
        this.kind = 0
        this.label = label
        this.enabled = enabled
        this.params = params?.let { paramsJson(it) }
    }

    /** params 列是 JSON 文本；直接序列化，不依赖被测服务的 serializeParams。 */
    private fun paramsJson(params: SubscriptionRuleParams): String =
        com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(params)

    private fun gallery(
        gid: Long,
        title: String = "Gallery $gid",
        uploader: String? = null,
        tags: Array<String>? = null,
    ) = GalleryInfo().apply {
        this.gid = gid
        this.token = "token-$gid"
        this.title = title
        this.thumb = "https://thumbs.example/$gid.jpg"
        this.uploader = uploader
        this.category = 1
        this.pages = 10
        this.simpleTags = tags
    }

    private fun page(items: List<GalleryInfo>, totalPages: Int = 1) =
        GalleryListParser.Result().apply {
            pages = totalPages
            galleryInfoList = items
        }
}
