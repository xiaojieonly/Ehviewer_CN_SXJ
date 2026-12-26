package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.data.GalleryDetail
import com.hippo.anotherviewer.web.crawler.CrawlAuditLogger
import com.hippo.anotherviewer.web.entity.SubscriptionMetaEntity
import com.hippo.anotherviewer.web.repository.SubscriptionMetaRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 订阅流元数据「详情补全」收集层（2026-12-13）。
 *
 * ## 为什么单独一层
 *
 * 列表页只带标签预览子集，体积/收藏数/种子数/完整标签只有详情页才有。用户
 * 要求「先把元数据完整抓下来存盘，再在元数据基础上做判断」——所以把抓取与
 * 判断解耦：本服务只负责把 [SubscriptionMetaEntity] 从 `list` 层级补到
 * `detail` 层级（并同步写 `gallery_tags`），不参与任何 accept/reject 判定。
 *
 * ## 节奏与安全
 *
 * - 默认关闭（KV `subscription.detail.enabled`），开启一轮就是全缓存量级的
 *   详情页抓取；
 * - 每轮批量由 KV 控制（默认 20 条），所有请求经 [GalleryLookupService] 的
 *   统一 client 并受 [com.hippo.anotherviewer.web.crawler.EhTrafficGovernor]
 *   的 3-5s/页节拍约束；
 * - EH DOWN 时整轮跳过；连续失败达到上限的行标 `failed`，不无限重试；
 * - 限流冷却（2026-12-26 P2#4，与刷新路径同口径）：冷却期内心跳轮与补全轮
 *   都直接跳过，不再持续打详情页；
 * - 独立单线程执行器：补全一批要 1-2 分钟，不能占住调度心跳线程。
 */
@Service
class SubscriptionMetaHydrationService(
    private val metaRepository: SubscriptionMetaRepository,
    private val lookupService: GalleryLookupService,
    private val tagService: GalleryTagService,
    private val availability: EhAvailabilityService,
    private val serverConfig: ServerConfigService,
    /**
     * 限流冷却门（2026-12-26 P2#4）：刷新链路撞 509/限流后 noteRateLimited 记的
     * 冷却期。可空默认 = 依赖缺席时门不生效（governor/audit 同款可选依赖口径）；
     * Spring 注入时恒为真实 bean。
     */
    private val budget: SubscriptionBudgetService? = null,
    private val audit: CrawlAuditLogger? = null,
) {

    private val logger = LoggerFactory.getLogger(SubscriptionMetaHydrationService::class.java)

    /** 补全执行器：单线程串行，避免与心跳线程互相拖累。 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "subscription-detail").apply { isDaemon = true }
    }

    private val running = AtomicBoolean(false)

    /**
     * 心跳：到点若未在跑且开关打开，就异步跑一轮补全。
     *
     * 只负责触发；真正的抓取在 [executor] 上串行执行。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.subscription.detail.scan-interval-ms:60000}")
    fun hydrateTick() {
        if (!serverConfig.getBoolean(ServerConfigService.KEY_SUBSCRIPTION_DETAIL_ENABLED, false)) return
        // 限流冷却门（2026-12-26 P2#4）：与 SubscriptionScheduler.periodicScan 的
        // 刷新路径同口径——上游已回 509/限流时，详情页补全也不该继续打上游。
        if (budget?.isRateLimited() == true) {
            logger.debug("元数据补全跳过：限流冷却中")
            return
        }
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                hydrateOnce()
            } catch (e: Exception) {
                logger.warn("元数据补全本轮失败：{}", e.message, e)
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * 手动触发一轮（REST 用）：不看开关，正在跑则拒绝。
     *
     * @return true 表示已受理（异步执行）
     */
    fun triggerOnce(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        executor.execute {
            try {
                hydrateOnce()
            } catch (e: Exception) {
                logger.warn("元数据补全本轮失败：{}", e.message, e)
            } finally {
                running.set(false)
            }
        }
        return true
    }

    /**
     * 跑一轮补全：从待补队列取一批，逐条抓详情页并落库。
     *
     * @return 本轮成功补全的条数
     */
    fun hydrateOnce(): Int {
        if (availability.isBlocked()) {
            logger.info("元数据补全跳过：EH 当前不可用")
            return 0
        }
        // 冷却门第二道（2026-12-26 P2#4）：心跳门到实际执行之间冷却可能刚开始；
        // 手动触发同样受限——与刷新链路同口径（refreshRule 对每页都查
        // budget.canFetch，不区分触发来源）。
        if (budget?.isRateLimited() == true) {
            logger.info("元数据补全跳过：限流冷却中")
            return 0
        }
        val batchSize = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_DETAIL_BATCH_SIZE, 20L)
            .toInt().coerceIn(1, 100)
        val maxAttempts = serverConfig.getLong(ServerConfigService.KEY_SUBSCRIPTION_DETAIL_MAX_ATTEMPTS, 3L)
            .toInt().coerceIn(1, 10)
        val page = metaRepository.findPendingDetail(PageRequest.of(0, batchSize))
        var completed = 0
        for (row in page.content) {
            if (availability.isBlocked()) break
            completed += hydrateOne(row, maxAttempts)
        }
        if (completed > 0) {
            logger.info(
                "元数据补全：本轮完成 {} 条，剩余待补 {} 条",
                completed,
                metaRepository.countByMetaLevel(LEVEL_LIST),
            )
        }
        return completed
    }

    /** 补全单条：成功返回 1，失败返回 0（失败会累计尝试次数）。 */
    private fun hydrateOne(row: SubscriptionMetaEntity, maxAttempts: Int): Int {
        val detail = lookupService.fetchDetailFresh(row.gid, row.token, allComments = false)
        row.detailLastAttemptAt = System.currentTimeMillis()
        if (detail == null) {
            val attempts = (row.detailAttempts ?: 0) + 1
            row.detailAttempts = attempts
            if (attempts >= maxAttempts) {
                row.metaLevel = LEVEL_FAILED
                logger.warn(
                    "元数据补全失败达上限，标记 failed：gid={} attempts={}",
                    row.gid, attempts,
                )
            }
            metaRepository.save(row)
            return 0
        }
        applyDetail(row, detail)
        metaRepository.save(row)
        tagService.replaceTags(row.gid, detailTags(detail))
        audit?.logDetail("detail", detail, SiteUrl.getGalleryDetailUrl(row.gid, row.token ?: ""))
        return 1
    }

    /** 详情页字段合并到缓存行：只补值，不清空已有事实。 */
    private fun applyDetail(row: SubscriptionMetaEntity, detail: GalleryDetail) {
        detail.title?.takeIf { it.isNotBlank() }?.let { row.title = it }
        detail.titleJpn?.takeIf { it.isNotBlank() }?.let { row.titleJpn = it }
        detail.thumb?.takeIf { it.isNotBlank() }?.let { row.thumb = it }
        detail.uploader?.takeIf { it.isNotBlank() }?.let { row.uploader = it }
        detail.posted?.takeIf { it.isNotBlank() }?.let { row.posted = it }
        detail.language?.takeIf { it.isNotBlank() }?.let { row.simpleLanguage = it }
        if (detail.pages > 0) row.pages = detail.pages
        if (detail.rating > 0f) row.rating = detail.rating
        detail.size?.takeIf { it.isNotBlank() }?.let { row.size = it }
        row.favoriteCount = detail.favoriteCount
        row.torrentCount = detail.torrentCount
        detailTags(detail)?.takeIf { it.isNotEmpty() }?.let { row.simpleTags = it.joinToString(",") }
        row.metaLevel = LEVEL_DETAIL
        row.detailFetchedAt = System.currentTimeMillis()
        row.detailAttempts = 0
        row.lastSeenAt = System.currentTimeMillis()
    }

    /** 详情页标签组 → `namespace:tag` 原始串。 */
    private fun detailTags(detail: GalleryDetail): List<String>? {
        val groups = detail.tags ?: return null
        return groups.flatMap { group ->
            (0 until group.size()).mapNotNull { index ->
                val tag = group.getTagAt(index)?.trim().orEmpty()
                if (tag.isEmpty()) return@mapNotNull null
                val namespace = group.groupName?.trim().orEmpty()
                if (namespace.isEmpty()) tag else "$namespace:$tag"
            }
        }
    }

    /** 补全概况（日志 / 后续接口用）。 */
    fun stats(): Map<String, Long> = mapOf(
        "rows" to metaRepository.countAllRows(),
        "pendingDetail" to metaRepository.countByMetaLevel(LEVEL_LIST),
        "detail" to metaRepository.countByMetaLevel(LEVEL_DETAIL),
        "failed" to metaRepository.countByMetaLevel(LEVEL_FAILED),
    )

    companion object {
        const val LEVEL_LIST = "list"
        const val LEVEL_DETAIL = "detail"
        const val LEVEL_FAILED = "failed"
    }
}
