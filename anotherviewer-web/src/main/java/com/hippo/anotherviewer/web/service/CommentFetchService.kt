package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.data.GalleryComment
import com.hippo.anotherviewer.web.dto.CommentItem
import com.hippo.anotherviewer.web.entity.GalleryCommentEntity
import com.hippo.anotherviewer.web.entity.GalleryCommentFetchEntity
import com.hippo.anotherviewer.web.repository.GalleryCommentFetchRepository
import com.hippo.anotherviewer.web.repository.GalleryCommentRepository
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.text.SimpleDateFormat
import java.util.Date

/**
 * 站点评论抓取与落库（`gallery_comment`）。
 *
 * 背景：评论此前只在 `GalleryService.toDetailDto()` 里随上游详情经过一次就被丢掉，
 * 下一条路径（本地下载/历史/收藏行）就再也没有评论。这里把评论变成**可持久、
 * 可刷新、与打开路径无关**的一等数据：
 *
 * - [fetchAndStore] 打 `.php?hc=1`（`allComment=true`，一次拿全而不是只拿首页），
 *   整组替换该 gid 的评论行；
 * - [list] 是渲染只读源，详情页直接读库，零上游依赖；
 * - 巡检（[CommentRefreshScheduler]）按 [KEY_COMMENT_REFRESH_DAYS] 节流刷新，
 *   零评论的 gid 也有水位行，不会每轮重打。
 *
 * 与 [CommentService]（内存本地留言板）的分工：那张表是「我发的」评论，重启即空；
 * 这张是站点的真实评论。
 */
@Service
class CommentFetchService(
    private val commentRepository: GalleryCommentRepository,
    private val fetchRepository: GalleryCommentFetchRepository,
    private val downloadRepository: DownloadInfoRepository,
    private val historyRepository: HistoryInfoRepository,
    private val sessionManager: SiteSessionManager,
    private val availability: EhAvailabilityService,
) {
    private val logger = LoggerFactory.getLogger(CommentFetchService::class.java)
    private val client get() = sessionManager.okHttpClient

    /** 渲染只读源：库里已抓到的评论，不打上游。 */
    fun list(gid: Long): List<CommentItem> =
        commentRepository.findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(gid).map { it.toDto() }

    /**
     * 抓一个 gid 的评论并整组替换落库。
     *
     * @param allComments true 时走 `hc=1` 一次取全；false 只取详情页内嵌的那一屏
     *   （调用方刚从详情页拿到 `GalleryDetail.comments` 时用，省一次请求）。
     * @param known 已知的那一屏评论，配合 allComments=false 直接落库用。
     * @return 落库条数；上游不可达/失败返回 null（不动库，调用方按「无变化」处理）。
     */
    fun fetchAndStore(gid: Long, token: String, allComments: Boolean = true, known: List<GalleryComment>? = null): Int? {
        if (token.isBlank()) return null
        if (availability.isBlocked()) return null
        return try {
            val comments = when {
                known != null && !allComments -> known
                else -> {
                    val url = SiteUrl.getGalleryDetailUrl(gid, token, 0, true)
                    // 详情解析失败（5xx、验证码、暂时性错误）时 detail 是 null。此时上游拿不到
                    // 评论，若当成「零评论」去 replace 会把已存的整组评论删掉，所以算失败。
                    val detail = SiteEngine.getGalleryDetail(null, client, url)
                        ?: throw IllegalStateException("detail page unavailable")
                    detail.comments?.comments?.toList().orEmpty()
                }
            }
            val stored = replace(gid, comments)
            touchSuccess(gid)
            logger.debug("comments fetched gid={} count={}", gid, stored)
            stored
        } catch (e: Exception) {
            touchFailure(gid)
            logger.debug("comments fetch failed gid={}: {}", gid, e.message)
            null
        }
    }

    /**
     * 整组替换（upsert 语义）：先按 `(gid, comment_id)` 对齐——上游仍有的更新正文/分数，
     * 上游消失的删掉，新增的插入。不整体 delete-all 再 insert，是为了让评论 id 稳定。
     */
    @Transactional
    fun replace(gid: Long, comments: List<GalleryComment>): Int {
        val now = System.currentTimeMillis()
        val existing = commentRepository.findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(gid)
        val byKey = existing.associateBy { keyOf(it.ownerComment, it.commentId) }

        val incoming = comments.mapNotNull { c ->
            val user = c.user.trim()
            // 黑名单在解析层就过滤过；这里再挡一次空账号（隐藏评论残留）。
            if (user.isEmpty()) return@mapNotNull null
            GalleryCommentEntity().apply {
                this.gid = gid
                this.commentId = c.id
                this.ownerComment = c.id == 0L
                this.user = user.take(256)
                this.comment = c.comment
                this.postedAt = c.time
                this.score = c.score
                this.lastEdited = c.lastEdited
                this.fetchedAt = now
            }
        }

        val seen = HashSet<String>()
        val toSave = mutableListOf<GalleryCommentEntity>()
        incoming.forEach { e ->
            val key = keyOf(e.ownerComment, e.commentId)
            if (!seen.add(key)) return@forEach
            val old = byKey[key]
            if (old != null) {
                old.comment = e.comment
                old.score = e.score
                old.lastEdited = e.lastEdited
                old.user = e.user
                old.fetchedAt = now
                toSave += old
            } else {
                toSave += e
            }
        }
        val keep = toSave.map { it.id }.toSet()
        // 本地留言（commentId < 0）不来自上游，整组替换时不能跟着删。
        val gone = existing.filter { it.id != 0L && it.id !in keep && it.commentId >= 0 }
        if (gone.isNotEmpty()) commentRepository.deleteAll(gone)
        if (toSave.isNotEmpty()) commentRepository.saveAll(toSave)
        return toSave.size
    }

    /**
     * 本地留言板 → 站点评论的转发（可选能力）。
     *
     * `POST /comment/post`、`/vote` 原先只写内存表，`/list` 改读库后这些本地留言
     * 会整个看不见。这里把「本机用户发的」当成一条 ownerComment=false、`commentId=0`
     * 的行落库，让它和站点评论一起出现在详情页；`comment_id = -本地序号` 保证不撞。
     */
    @Transactional
    fun appendLocal(gid: Long, user: String, text: String): Boolean = try {
        val now = System.currentTimeMillis()
        val seq = (commentRepository.findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(gid)
            .filter { !it.ownerComment && it.user == user }
            .minOfOrNull { it.commentId } ?: 0L) - 1L
        commentRepository.save(
            GalleryCommentEntity().apply {
                this.gid = gid
                this.commentId = seq
                this.ownerComment = false
                this.user = user.take(256)
                this.comment = text
                this.postedAt = now
                this.score = 0
                this.lastEdited = 0
                this.fetchedAt = now
            }
        )
        true
    } catch (e: Exception) {
        logger.debug("local comment persist failed gid={}: {}", gid, e.message)
        false
    }

    /** 本地投票：按库行 id 加减分（`/list` 读库后，前端拿到的是行 id）。 */
    @Transactional
    fun vote(gid: Long, rowId: Long, vote: Int): Boolean {
        val row = commentRepository.findById(rowId).orElse(null)?.takeIf { it.gid == gid } ?: return false
        row.score += vote
        commentRepository.save(row)
        return true
    }

    /** 打成功水位（零评论的画廊靠这条退出候选）。 */
    @Transactional
    fun touchSuccess(gid: Long) {
        val now = System.currentTimeMillis()
        val row = fetchRepository.findById(gid).orElseGet { GalleryCommentFetchEntity().apply { this.gid = gid } }
        row.fetchedAt = now
        row.failedAt = 0
        fetchRepository.save(row)
    }

    /** 打失败水位：只写 failedAt，让退避生效。 */
    @Transactional
    fun touchFailure(gid: Long) {
        val row = fetchRepository.findById(gid).orElseGet { GalleryCommentFetchEntity().apply { this.gid = gid } }
        row.failedAt = System.currentTimeMillis()
        fetchRepository.save(row)
    }

    /**
     * 批量抓取（巡检用）。按 DOWNLOADS 优先、其次 HISTORY 的顺序取候选，去重后串行抓，
     * 批间 sleep [delayMs]。
     */
    fun refreshBatch(
        scope: Scope,
        limit: Int,
        retryBefore: Long,
        delayMs: Long = 0,
        onProgress: (stage: String, processed: Long, total: Long) -> Unit = { _, _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): FetchStats {
        val targets = mutableListOf<Long>()
        if (scope != Scope.HISTORY && (limit <= 0 || targets.size < limit)) {
            targets += fetchRepository.findDueDownloadGids(retryBefore, PageRequest.of(0, MAX_BATCH))
                .take(if (limit > 0) limit else MAX_BATCH)
        }
        if (scope != Scope.DOWNLOADS && (limit <= 0 || targets.size < limit)) {
            val room = if (limit > 0) limit - targets.size else MAX_BATCH
            if (room > 0) {
                targets += fetchRepository.findDueHistoryGids(retryBefore, PageRequest.of(0, MAX_BATCH))
                    .take(room)
            }
        }
        val distinct = targets.distinct()
        var fetched = 0
        var failed = 0
        var skippedNoToken = 0
        var totalComments = 0

        distinct.forEachIndexed { index, gid ->
            if (isCancelled()) return FetchStats(distinct.size, fetched, failed, skippedNoToken, totalComments, true)
            val token = tokenOf(gid)
            if (token.isNullOrBlank()) {
                skippedNoToken++
            } else {
                val stored = fetchAndStore(gid, token, allComments = true)
                if (stored == null) {
                    failed++
                    if (availability.isBlocked()) {
                        onProgress("skipped:EH_UNAVAILABLE", index + 1L, distinct.size.toLong())
                        return FetchStats(distinct.size, fetched, failed, skippedNoToken, totalComments, true)
                    }
                } else {
                    fetched++
                    totalComments += stored
                }
            }
            onProgress("fetching", index + 1L, distinct.size.toLong())
            if (index < distinct.lastIndex && delayMs > 0) Thread.sleep(delayMs)
        }
        return FetchStats(distinct.size, fetched, failed, skippedNoToken, totalComments, false)
    }

    /** 本地 token（下载 → 历史），控制器在列表为空时用它补抓。 */
    fun tokenOf(gid: Long): String? =
        downloadRepository.findAllByGid(gid).firstOrNull { !it.deleted }?.token?.takeIf { it.isNotBlank() }
            ?: historyRepository.findAllByGid(gid).firstOrNull { !it.deleted }?.token?.takeIf { it.isNotBlank() }

    /** 水位行（没有就 null）。主动捕获用它判断是否值得抓，不必真去数评论。 */
    fun fetchWatermark(gid: Long): GalleryCommentFetchEntity? = fetchRepository.findById(gid).orElse(null)

    /** 是否已过刷新期：从未抓过/失败过也算过期。 */
    fun isDue(gid: Long, retryBefore: Long): Boolean {
        val row = fetchWatermark(gid) ?: return true
        return row.fetchedAt <= retryBefore && row.failedAt <= retryBefore
    }

    /** 当前到期候选数（状态卡展示用）。 */
    fun countDue(retryBefore: Long): Int =
        fetchRepository.findDueDownloadGids(retryBefore, PageRequest.of(0, MAX_BATCH)).size +
            fetchRepository.findDueHistoryGids(retryBefore, PageRequest.of(0, MAX_BATCH)).size

    private fun keyOf(owner: Boolean, id: Long) = if (owner) "owner" else id.toString()

    private fun GalleryCommentEntity.toDto() = CommentItem(
        id = this.id,
        uploader = this.user,
        comment = this.comment.orEmpty(),
        time = DATE_FORMAT.get().format(Date(this.postedAt)),
        score = this.score,
    )

    enum class Scope { DOWNLOADS, HISTORY, ALL }

    data class FetchStats(
        val candidates: Int,
        val fetched: Int,
        val failed: Int,
        val skippedNoToken: Int,
        val commentsStored: Int,
        val cancelled: Boolean,
    )

    companion object {
        /** 单轮上限，防止一次把整库排进内存。 */
        const val MAX_BATCH = 500

        private val DATE_FORMAT = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss") }
    }
}
