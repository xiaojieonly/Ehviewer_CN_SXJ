package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.GalleryCommentFetchEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

/**
 * 评论抓取排程查询。
 *
 * `not exists` 而不是 join：同一 gid 在下载与历史都有行时只出一次。`fetchedAt >
 * retryBefore` 与 `failedAt > retryBefore` 一起构成退避——成功过的按抓取间隔回，
 * 失败过（删档、无 token 之外的原因）的也要等重试期，否则零评论的画廊每轮重打。
 */
interface GalleryCommentFetchRepository : JpaRepository<GalleryCommentFetchEntity, Long> {

    @Query(
        """
        select distinct d.gid from DownloadInfoEntity d
        where d.deleted = false and d.token <> ''
          and not exists (
            select 1 from GalleryCommentFetchEntity f
            where f.gid = d.gid and (f.fetchedAt > :retryBefore or f.failedAt > :retryBefore)
          )
        order by d.gid
        """,
    )
    fun findDueDownloadGids(@Param("retryBefore") retryBefore: Long, pageable: Pageable): List<Long>

    @Query(
        """
        select distinct h.gid from HistoryInfoEntity h
        where h.deleted = false and h.token <> ''
          and not exists (
            select 1 from GalleryCommentFetchEntity f
            where f.gid = h.gid and (f.fetchedAt > :retryBefore or f.failedAt > :retryBefore)
          )
        order by h.gid
        """,
    )
    fun findDueHistoryGids(@Param("retryBefore") retryBefore: Long, pageable: Pageable): List<Long>
}
