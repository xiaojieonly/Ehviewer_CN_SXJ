package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.entity.GalleryTagsEntity
import com.hippo.anotherviewer.web.repository.GalleryTagsRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.dao.CannotAcquireLockException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * GalleryTagService 的 SQLite 写冲突加固（锁冲突治理）：
 * - 瞬时 CannotAcquireLockException 整笔事务重试，且每次尝试都开新事务；
 * - 非瞬时异常原样抛出、不重试；
 * - rawTags 空/null 只删旧行，不 saveAll；
 * - transactionManager=null 退化为无事务执行，重试语义不变。
 *
 * 全部使用合成 gid；不连接真实 SQLite。
 */
class GalleryTagServiceTest {

    private val repository = mock(GalleryTagsRepository::class.java)

    /** 事务管理器 mock：每次 getTransaction 返回独立的新事务状态，并记录顺序。 */
    private fun newManager(): Pair<PlatformTransactionManager, MutableList<TransactionStatus>> {
        val manager = mock(PlatformTransactionManager::class.java)
        val statuses = mutableListOf<TransactionStatus>()
        `when`(manager.getTransaction(any<TransactionDefinition>())).thenAnswer {
            SimpleTransactionStatus().also { statuses.add(it) }
        }
        return manager to statuses
    }

    @Test
    fun `replaceTags retries a transient SQLite lock in a fresh transaction`() {
        val gid = 51001L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .doNothing()
            .`when`(repository).deleteByGid(gid)

        service.replaceTags(gid, listOf("language:chinese", "female:sole female"))

        verify(repository, times(2)).deleteByGid(gid)
        verify(repository, times(1)).saveAll(any<Collection<GalleryTagsEntity>>())
        verify(manager, times(2)).getTransaction(any<TransactionDefinition>())
        // 第一次尝试回滚，重试在另一笔新事务里提交。
        assertEquals(2, statuses.size)
        assertNotSame(statuses[0], statuses[1])
        verify(manager, times(1)).rollback(statuses[0])
        verify(manager, times(1)).commit(statuses[1])

        // TransactionTemplate 默认事务定义：REQUIRED + 数据库默认隔离级别（不额外加锁/降级）。
        val definitions = ArgumentCaptor.forClass(TransactionDefinition::class.java)
        verify(manager, times(2)).getTransaction(definitions.capture())
        definitions.allValues.forEach { def ->
            assertEquals(TransactionDefinition.PROPAGATION_REQUIRED, def.propagationBehavior)
            assertEquals(TransactionDefinition.ISOLATION_DEFAULT, def.isolationLevel)
        }
    }

    @Test
    fun `replaceTags does not retry a non-transient exception`() {
        val gid = 51002L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(IllegalStateException("boom")).`when`(repository).deleteByGid(gid)

        val error = assertThrows<IllegalStateException> {
            service.replaceTags(gid, listOf("language:chinese"))
        }

        assertEquals("boom", error.message)
        verify(repository, times(1)).deleteByGid(gid)
        verify(repository, never()).saveAll(any<Collection<GalleryTagsEntity>>())
        verify(manager, times(1)).getTransaction(any<TransactionDefinition>())
        assertEquals(1, statuses.size)
        verify(manager, times(1)).rollback(statuses[0])
        verify(manager, never()).commit(any<TransactionStatus>())
    }

    @Test
    fun `replaceTags with empty rawTags deletes existing rows without saving`() {
        val gid = 51003L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)

        service.replaceTags(gid, emptyList())

        verify(repository, times(1)).deleteByGid(gid)
        verify(repository, never()).saveAll(any<Collection<GalleryTagsEntity>>())
        assertEquals(1, statuses.size)
        verify(manager, times(1)).commit(statuses[0])
    }

    @Test
    fun `replaceTags with null rawTags deletes existing rows without saving`() {
        val gid = 51004L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)

        service.replaceTags(gid, null)

        verify(repository, times(1)).deleteByGid(gid)
        verify(repository, never()).saveAll(any<Collection<GalleryTagsEntity>>())
        assertEquals(1, statuses.size)
        verify(manager, times(1)).commit(statuses[0])
    }

    @Test
    fun `replaceTags retries a transient lock without a transaction manager`() {
        val gid = 51005L
        val service = GalleryTagService(repository, transactionManager = null)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .doNothing()
            .`when`(repository).deleteByGid(gid)

        service.replaceTags(gid, listOf("language:chinese"))

        verify(repository, times(2)).deleteByGid(gid)
        verify(repository, times(1)).saveAll(any<Collection<GalleryTagsEntity>>())
    }

    @Test
    fun `replaceTags stops after max attempts and rethrows the transient failure`() {
        val gid = 51006L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT")).`when`(repository).deleteByGid(gid)

        val error = assertThrows<CannotAcquireLockException> {
            service.replaceTags(gid, listOf("language:chinese"))
        }

        assertEquals("SQLITE_BUSY_SNAPSHOT", error.message)
        verify(repository, times(GalleryTagService.MAX_REPLACE_ATTEMPTS)).deleteByGid(gid)
        verify(manager, times(GalleryTagService.MAX_REPLACE_ATTEMPTS))
            .getTransaction(any<TransactionDefinition>())
        assertEquals(GalleryTagService.MAX_REPLACE_ATTEMPTS, statuses.size)
        statuses.forEach { verify(manager, times(1)).rollback(it) }
        verify(manager, never()).commit(any<TransactionStatus>())
    }

    @Test
    fun `replaceTags does not retry inside an existing transaction`() {
        val gid = 51007L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT")).`when`(repository).deleteByGid(gid)

        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows<CannotAcquireLockException> {
                service.replaceTags(gid, listOf("language:chinese"))
            }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }

        verify(repository, times(1)).deleteByGid(gid)
        verify(manager, times(1)).getTransaction(any<TransactionDefinition>())
        assertEquals(1, statuses.size)
        verify(manager, times(1)).rollback(statuses[0])
    }

    @Test
    fun `replaceTags parses namespace tags and filters blank entries`() {
        val gid = 51008L
        val (manager, _) = newManager()
        val service = GalleryTagService(repository, manager)
        val captor = ArgumentCaptor.forClass(Collection::class.java) as ArgumentCaptor<Collection<GalleryTagsEntity>>

        service.replaceTags(
            gid,
            listOf("language:chinese", " female:sole female ", "bare", "   ", "invalid:"),
        )

        verify(repository).saveAll(captureK(captor))
        val rows = captor.value.toList()
        assertEquals(4, rows.size)
        assertEquals(listOf(gid, gid, gid, gid), rows.map { it.gid })
        assertEquals(listOf("chinese", "sole female", "bare", "invalid:"), rows.map { it.tag })
        assertEquals(listOf("language", "female", null, null), rows.map { it.tagNamespace })
    }

    @Test
    fun `replaceTags reruns the whole delete-and-insert when saveAll hits a lock`() {
        val gid = 51009L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .doReturn(emptyList<GalleryTagsEntity>())
            .`when`(repository).saveAll(any<Collection<GalleryTagsEntity>>())

        service.replaceTags(gid, listOf("language:chinese"))

        // 第一次事务在 insert 阶段失败并整笔回滚；第二次重新执行 delete + insert（不是半截续跑）。
        verify(repository, times(2)).deleteByGid(gid)
        verify(repository, times(2)).saveAll(any<Collection<GalleryTagsEntity>>())
        assertEquals(2, statuses.size)
        verify(manager, times(1)).rollback(statuses[0])
        verify(manager, times(1)).commit(statuses[1])
    }

    @Test
    fun `replaceTags retries when the transaction commit itself hits a transient lock`() {
        val gid = 51010L
        val manager = mock(PlatformTransactionManager::class.java)
        val statuses = mutableListOf<TransactionStatus>()
        `when`(manager.getTransaction(any<TransactionDefinition>())).thenAnswer {
            SimpleTransactionStatus().also { statuses.add(it) }
        }
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .doNothing()
            .`when`(manager).commit(any<TransactionStatus>())
        val service = GalleryTagService(repository, manager)

        service.replaceTags(gid, listOf("language:chinese"))

        // commit 抛瞬时锁冲突（新事务已在 manager.commit 内回滚清理），下一轮新事务重跑整笔。
        verify(repository, times(2)).deleteByGid(gid)
        verify(repository, times(2)).saveAll(any<Collection<GalleryTagsEntity>>())
        assertEquals(2, statuses.size)
        verify(manager, times(2)).commit(any<TransactionStatus>())
    }

    @Test
    fun `replaceTags rethrows a non-transient failure on a later attempt`() {
        val gid = 51011L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT"))
            .doThrow(IllegalStateException("boom"))
            .`when`(repository).deleteByGid(gid)

        val error = assertThrows<IllegalStateException> {
            service.replaceTags(gid, listOf("language:chinese"))
        }

        assertEquals("boom", error.message)
        verify(repository, times(2)).deleteByGid(gid)
        assertEquals(2, statuses.size)
        verify(manager, times(1)).rollback(statuses[0])
        verify(manager, times(1)).rollback(statuses[1])
        verify(manager, never()).commit(any<TransactionStatus>())
    }

    @Test
    fun `replaceTags propagates interruption during retry backoff and restores the flag`() {
        val gid = 51012L
        val (manager, statuses) = newManager()
        val service = GalleryTagService(repository, manager)
        doThrow(CannotAcquireLockException("SQLITE_BUSY_SNAPSHOT")).`when`(repository).deleteByGid(gid)

        Thread.currentThread().interrupt()
        try {
            assertThrows<InterruptedException> {
                service.replaceTags(gid, listOf("language:chinese"))
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }

        verify(repository, times(1)).deleteByGid(gid)
        assertEquals(1, statuses.size)
        verify(manager, times(1)).rollback(statuses[0])
        verify(manager, never()).commit(any<TransactionStatus>())
    }
}
