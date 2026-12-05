package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.comment.CommentRefreshScheduler
import com.hippo.anotherviewer.web.dto.JobSubmitResponse
import com.hippo.anotherviewer.web.dto.JobType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * 评论抓取的**主动捕获**入口：详情页打开/下载完成时顺手落一次评论。
 *
 * 为什么需要主动捕获：巡检按 gid 节流（默认 7 天），一个刚下载、从没抓过的作品若
 * 只等巡检，第一次打开详情要等最长 7 天才有评论。这里在「用户已经站在详情页上、
 * 上游详情也已经在手」的那个时刻直接落库，零额外请求；巡检只负责后续刷新。
 *
 * 分两类调用：
 * - [captureFromDetail]：详情已经在手（`GalleryDetail.comments`），只落库，不发请求；
 * - [captureByGid]：详情不在手（下载刚完成），后台线程去抓，绝不阻塞调用方。
 */
@Service
class CommentCaptureService(
    private val fetchService: CommentFetchService,
    private val scheduler: CommentRefreshScheduler,
) {
    private val logger = LoggerFactory.getLogger(CommentCaptureService::class.java)

    /**
     * 详情已在手：直接落库它自带的评论（不发请求）。
     *
     * 只在「库里从来没有这个 gid 的评论」或「已过新鲜期」时写，避免每次打开详情
     * 都重写一遍（详情页内嵌的评论本来就只是第一屏）。
     */
    fun captureFromDetail(
        gid: Long,
        token: String?,
        comments: List<com.hippo.anotherviewer.client.data.GalleryComment>?,
    ) {
        if (token.isNullOrBlank() || comments.isNullOrEmpty()) return
        try {
            if (!scheduler.isDue(gid)) return
            fetchService.replace(gid, comments)
            fetchService.touchSuccess(gid)
        } catch (e: Exception) {
            logger.debug("comment capture from detail failed gid={}: {}", gid, e.message)
        }
    }

    /**
     * 详情不在手（下载完成等）：后台抓一次全量评论。
     *
     * 走独立线程且吞异常——下载收尾路径不能因为评论失败而变慢或失败。
     */
    fun captureByGid(gid: Long, token: String?) {
        if (token.isNullOrBlank()) return
        try {
            if (!scheduler.isDue(gid)) return
            COMMENT_EXECUTOR.execute {
                try {
                    fetchService.fetchAndStore(gid, token, allComments = true)
                } catch (e: Exception) {
                    logger.debug("comment capture failed gid={}: {}", gid, e.message)
                }
            }
        } catch (e: Exception) {
            logger.debug("comment capture submit failed gid={}: {}", gid, e.message)
        }
    }

    /** 手动全量刷新（控制器用）。 */
    fun runNow(dryRun: Boolean = false): JobSubmitResponse = scheduler.runNow(dryRun)

    /** 概览（控制器用）。 */
    fun overview(): Map<String, Any> = scheduler.overview()

    companion object {
        /** 单线程：评论抓取串行，不与下载/巡检抢连接。 */
        private val COMMENT_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "comment-capture").apply { isDaemon = true }
        }
    }
}
