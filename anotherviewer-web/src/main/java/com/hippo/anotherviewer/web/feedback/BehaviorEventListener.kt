package com.hippo.anotherviewer.web.feedback

import com.hippo.anotherviewer.web.dto.DownloadProgress
import com.hippo.anotherviewer.web.service.DownloadTombstonedEvent
import com.hippo.anotherviewer.web.service.SyncUpdateEvent
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * 行为信号采集器（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.1 / §4.2 L1）。
 *
 * 三条现成信号源，全部**只读不写协议**（无同步契约变更）：
 * - [DownloadProgress] `state == FINISHED`：下载真正落盘完成 → DOWNLOADED。
 * - [DownloadTombstonedEvent]：下载行被墓碑化（用户删了）→ IGNORED（弱负向）。
 * - [SyncUpdateEvent]：App push 的生效写入计数 → 只按条数记 [FeedbackService.recordBulk]
 *   的批量哨兵行（counts 只有数、没有 gid，精确归属留待后续版本，先不重写同步逻辑）。
 * - [UserActionEvent]：Web 直写路径（收藏、阅读进度）补发的一行事件 → 对应行为。
 *
 * 线程上下文：下载事件在 worker 线程、同步事件在请求线程、用户行为在请求线程，
 * 一律不触碰 SecurityContext（[FeedbackService] 内部走 CurrentUsernameProvider）。
 * 所有入口整体吞异常：下载完成路径与 sync push 都不能被反馈采集毒化。
 */
@Component
class BehaviorEventListener(
    private val feedbackService: FeedbackService,
) {
    private val logger = LoggerFactory.getLogger(BehaviorEventListener::class.java)

    /** 下载完成（state==3，DownloadService 终态成功分支发布）。 */
    @EventListener
    fun onDownloadProgress(event: DownloadProgress) {
        try {
            if (event.state != DOWNLOAD_STATE_FINISHED) return
            if (event.gid <= 0) return
            feedbackService.recordUserAction(event.gid, FeedbackService.ACTION_DOWNLOADED)
        } catch (e: Exception) {
            logger.warn("feedback: DOWNLOADED record failed for gid={} (non-fatal): {}", event.gid, e.message)
        }
    }

    /** 下载墓碑化（用户删除下载）：弱负向，记 IGNORED。 */
    @EventListener
    fun onDownloadTombstoned(event: DownloadTombstonedEvent) {
        try {
            if (event.gid <= 0) return
            feedbackService.recordUserAction(event.gid, FeedbackService.ACTION_IGNORED)
        } catch (e: Exception) {
            logger.warn("feedback: tombstone record failed for gid={} (non-fatal): {}", event.gid, e.message)
        }
    }

    /**
     * 同步 push：counts 只有条数，无 gid 可解析——按条数落批量哨兵行
     * （ruleId=null、gid=[FeedbackService.BULK_GID]），只做总量观测。
     */
    @EventListener
    fun onSyncUpdate(event: SyncUpdateEvent) {
        try {
            for ((key, count) in event.counts) {
                if (count <= 0) continue
                val actionType = SYNC_COUNT_ACTIONS[key] ?: continue
                feedbackService.recordBulk(actionType, count)
            }
        } catch (e: Exception) {
            logger.warn("feedback: sync counts record failed (non-fatal): {}", e.message)
        }
    }

    /** Web 直写行为（收藏 / 阅读进度）。 */
    @EventListener
    fun onUserAction(event: UserActionEvent) {
        try {
            if (event.gid <= 0) return
            feedbackService.recordUserAction(event.gid, event.actionType)
        } catch (e: Exception) {
            logger.warn("feedback: {} record failed for gid={} (non-fatal): {}", event.actionType, event.gid, e.message)
        }
    }

    companion object {
        /** [DownloadProgress.state] 的「下载完成」值（DownloadService 状态机 3 = FINISHED）。 */
        const val DOWNLOAD_STATE_FINISHED = 3

        /** sync counts 键 → 行为类型（filters/quickSearches/preferences 等不构成行为信号）。 */
        private val SYNC_COUNT_ACTIONS = mapOf(
            "favorites" to FeedbackService.ACTION_FAVORITED,
            "downloads" to FeedbackService.ACTION_DOWNLOADED,
            "history" to FeedbackService.ACTION_READ,
            "bookmarks" to FeedbackService.ACTION_BOOKMARKED,
        )
    }
}
