package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.entity.GalleryTagsEntity
import com.hippo.anotherviewer.web.repository.GalleryTagsRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * 画廊标签落库（`gallery_tags` 表）——全库唯一写入口。
 *
 * 为什么需要它：`gallery_tags` 此前只有 import 路径会写（[EhImportService]），
 * 运行时零写入，于是详情页标签永远空白；而站点 API 的 `tags` 数组本来就带
 * `namespace:tag` 形态的完整数据。列表/详情/回填三条路径统一走本服务：
 * 解析 namespace、整组替换（先删后插，避免同一 gid 重复堆积）。
 *
 * 只做标签表，不碰 `*_info.simpleTags` 汇总列——那列的语义是「未分词的简单标签
 * 串」，由调用方按自己的空值策略决定是否写。
 *
 * SQLite 写冲突加固：整组替换是「先删后插」的读后写事务，WAL 下另一连接先提交
 * 时快照升级会立即抛 `SQLITE_BUSY_SNAPSHOT`（Spring 译为
 * [org.springframework.dao.CannotAcquireLockException]，`busy_timeout` 对它无效）。
 * 故本方法不再用 `@Transactional` 自调用重试（那样重试仍在同一笔失败事务/同一
 * 代理之外）：外层无事务循环里经 [TransactionTemplate] **每次尝试开一笔新事务**，
 * 遇锁冲突退避后重来，最多 [MAX_REPLACE_ATTEMPTS] 次，耗尽或非锁异常原样抛出。
 * 已有外层事务时不重试（加入外层事务，失败由外层整体回滚，重试无意义）。
 */
@Service
class GalleryTagService(
    private val galleryTagsRepository: GalleryTagsRepository,
    /** 事务管理器（Boot 自动配置注入）；直构单测传 null 时退化为无事务执行，重试语义不变。 */
    private val transactionManager: PlatformTransactionManager? = null,
) {
    private val logger = LoggerFactory.getLogger(GalleryTagService::class.java)

    /**
     * 用 [rawTags]（形如 `language:chinese`，无冒号则视为无 namespace）整体替换
     * [gid] 的标签行。空/null 输入视为「无标签」，会清空既有行。
     *
     * 瞬时 SQLite 写锁冲突（CannotAcquireLockException / SQLITE_BUSY*）会整笔事务
     * 重试，每次尝试都是独立新事务；最终仍失败时把最后一次异常抛给调用方
     * （delete+saveAll 的原子性由事务回滚保证，不会留下半截标签）。
     */
    fun replaceTags(gid: Long, rawTags: Collection<String>?) {
        val rows = parseRows(gid, rawTags)
        val template = transactionManager?.let { TransactionTemplate(it) }
        val alreadyInTransaction = TransactionSynchronizationManager.isActualTransactionActive()
        var attempt = 1
        while (true) {
            try {
                if (template == null) {
                    applyReplace(gid, rows)
                } else {
                    template.executeWithoutResult { applyReplace(gid, rows) }
                }
                return
            } catch (e: Exception) {
                if (alreadyInTransaction || attempt >= MAX_REPLACE_ATTEMPTS || !SqliteLockRetry.isTransient(e)) {
                    throw e
                }
                logger.warn(
                    "Gallery tag replace hit transient SQLite lock; retrying with a fresh transaction " +
                        "(gid={}, attempt {}/{}): {}",
                    gid, attempt, MAX_REPLACE_ATTEMPTS, e.message,
                )
                SqliteLockRetry.backoff(attempt, RETRY_BACKOFF_MS)
                attempt++
            }
        }
    }

    /** 解析整组标签行（纯函数，放在事务外：解析失败不会先删掉旧标签）。 */
    private fun parseRows(gid: Long, rawTags: Collection<String>?): List<GalleryTagsEntity> {
        if (rawTags.isNullOrEmpty()) return emptyList()
        return rawTags.mapNotNull { raw ->
            val tag = raw.trim()
            if (tag.isEmpty()) return@mapNotNull null
            val sep = tag.indexOf(':')
            if (sep > 0 && sep < tag.length - 1) {
                GalleryTagsEntity().apply {
                    this.gid = gid
                    this.tag = tag.substring(sep + 1).trim()
                    this.tagNamespace = tag.substring(0, sep).trim()
                }
            } else {
                GalleryTagsEntity().apply {
                    this.gid = gid
                    this.tag = tag
                    this.tagNamespace = null
                }
            }
        }.filter { it.tag.isNotEmpty() }
    }

    /** 单笔事务内的工作单元：先删后插（rows 为空时只删）。 */
    private fun applyReplace(gid: Long, rows: List<GalleryTagsEntity>) {
        galleryTagsRepository.deleteByGid(gid)
        if (rows.isNotEmpty()) galleryTagsRepository.saveAll(rows)
    }

    /** 现有标签行数（回填统计用）。 */
    fun countByGid(gid: Long): Int = galleryTagsRepository.findByGid(gid).size

    companion object {
        /** 整组替换最多尝试次数（首次 + 2 次重试）。 */
        const val MAX_REPLACE_ATTEMPTS = 3

        /** 重试退避基数（毫秒）：第 n 次重试前等待 n × 该值（30/60ms）。 */
        const val RETRY_BACKOFF_MS = 30L
    }
}
