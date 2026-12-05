package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.GalleryCommentEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.transaction.annotation.Transactional

interface GalleryCommentRepository : JpaRepository<GalleryCommentEntity, Long> {
    /** 详情渲染：按 gid 整组读，所有者评论在前、其余按分数降序。 */
    fun findByGidOrderByOwnerCommentDescScoreDescPostedAtDesc(gid: Long): List<GalleryCommentEntity>

    fun countByGid(gid: Long): Int

    @Transactional
    @Modifying
    fun deleteByGid(gid: Long)
}
