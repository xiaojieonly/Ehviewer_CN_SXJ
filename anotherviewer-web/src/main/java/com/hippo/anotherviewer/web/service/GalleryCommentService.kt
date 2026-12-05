package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryComment
import com.hippo.anotherviewer.web.dto.CommentItem
import com.hippo.anotherviewer.web.entity.GalleryCommentEntity
import com.hippo.anotherviewer.web.repository.GalleryCommentRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.text.SimpleDateFormat
import java.util.Date

/**
 * 站点评论的**存储层**（`gallery_comment`）。
 *
 * 评论不是独立的一等业务：它就是元数据的一种，从同一个详情页解析出来、跟着 gid
 * 走、由同一次巡检补齐。所以这里**不做抓取、不做排程**——抓取与节流都在
 * [MetadataRepairService] / [MetadataRepairScheduler] 里，与 title/uploader/tags
 * 共用同一条通道。本类只负责「把一批评论按 gid 对齐地写进库」与「按 gid 读出来」。
 *
 * 与 [CommentService]（内存留言板投影）的分工：那张表是本地留言的事务内存版本，
 * 这里才是持久化真相。
 */
@Service
class GalleryCommentService(
    private val commentRepository: GalleryCommentRepository,
) {
    private val logger = LoggerFactory.getLogger(GalleryCommentService::class.java)

    /** 渲染只读源：库里已抓到的评论，不打上游。 */
    fun list(gid: Long): List<CommentItem> =
        commentRepository.findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(gid).map { it.toDto() }

    /**
     * 整组替换（upsert 语义）：按 `(gid, comment_id)` 对齐——上游仍有的就地更新
     * 正文/分数/时间，上游消失的删掉，新增的插入。不整体 delete-all 再 insert，
     * 是为了让行 id 稳定（`POST /comment/vote` 的句柄就是它）。
     *
     * 本地留言（`commentId < 0`）不来自上游，整组替换时不能跟着删。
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
        val gone = existing.filter { it.id != 0L && it.id !in keep && it.commentId >= 0 }
        if (gone.isNotEmpty()) commentRepository.deleteAll(gone)
        if (toSave.isNotEmpty()) commentRepository.saveAll(toSave)
        return toSave.size
    }

    /**
     * 本地留言落库：`commentId` 取同作者最小负值再减一，保证永不与上游撞键。
     *
     * `POST /comment/post` 原先只写内存表，`/list` 读库后这些留言会整个看不见，
     * 这里把它们也当成评论行存下来。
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
            },
        )
        true
    } catch (e: Exception) {
        logger.debug("local comment persist failed gid={}: {}", gid, e.message)
        false
    }

    /** 本地投票：按库行 id 加减分（`/list` 读库后前端拿到的就是行 id）。 */
    @Transactional
    fun vote(gid: Long, rowId: Long, vote: Int): Boolean {
        val row = commentRepository.findById(rowId).orElse(null)?.takeIf { it.gid == gid } ?: return false
        row.score += vote
        commentRepository.save(row)
        return true
    }

    private fun keyOf(owner: Boolean, id: Long) = if (owner) "owner" else id.toString()

    private fun GalleryCommentEntity.toDto() = CommentItem(
        id = this.id,
        uploader = this.user,
        comment = this.comment.orEmpty(),
        time = DATE_FORMAT.get().format(Date(this.postedAt)),
        score = this.score,
    )

    private companion object {
        val DATE_FORMAT = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss") }
    }
}
