package com.hippo.anotherviewer.web.service

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.CannotSerializeTransactionException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.dao.PessimisticLockingFailureException
import java.sql.SQLException
import java.util.concurrent.TimeUnit

/**
 * SQLite 瞬时写冲突识别（[SqliteLockRetry.isTransient]）与线性退避。
 * 纯内存/线程本地检查，不访问真实数据库。
 */
class SqliteLockRetryTest {

    @Test
    fun `CannotAcquireLockException is transient regardless of message`() {
        assertTrue(SqliteLockRetry.isTransient(CannotAcquireLockException("boom")))
        assertTrue(
            SqliteLockRetry.isTransient(RuntimeException("outer", CannotAcquireLockException("inner"))),
        )
    }

    @Test
    fun `pessimistic lock family is transient but optimistic locking is not`() {
        assertTrue(SqliteLockRetry.isTransient(PessimisticLockingFailureException("pessimistic lock")))
        assertTrue(SqliteLockRetry.isTransient(CannotSerializeTransactionException("cannot serialize")))
        assertFalse(SqliteLockRetry.isTransient(OptimisticLockingFailureException("stale version")))
        assertFalse(
            SqliteLockRetry.isTransient(RuntimeException("outer", OptimisticLockingFailureException("stale"))),
        )
    }

    @Test
    fun `SQLite lock messages are transient case-insensitively`() {
        listOf(
            "SQLITE_BUSY_SNAPSHOT",
            "sqlite_busy",
            "SQLITE_LOCKED",
            "database is locked",
            "DATABASE TABLE IS LOCKED",
            "database schema is locked",
        ).forEach { message ->
            assertTrue(SqliteLockRetry.isTransient(IllegalStateException(message)), message)
        }
    }

    @Test
    fun `lock messages and SQLite error codes anywhere in the cause chain are transient`() {
        assertTrue(
            SqliteLockRetry.isTransient(
                RuntimeException("outer", IllegalStateException("database is locked")),
            ),
        )
        assertTrue(
            SqliteLockRetry.isTransient(
                RuntimeException("outer", SQLException("busy", "SQLITE", 6)),
            ),
        )
    }

    @Test
    fun `SQLite busy and locked error codes are transient but other codes are not`() {
        assertTrue(SqliteLockRetry.isTransient(SQLException("busy", "SQLITE", 5)))
        assertTrue(SqliteLockRetry.isTransient(SQLException("busy", "SQLITE", 6)))
        assertFalse(SqliteLockRetry.isTransient(SQLException("other", "SQLITE", 1)))
        assertFalse(SqliteLockRetry.isTransient(SQLException("other", "SQLITE", 50)))
        assertFalse(
            SqliteLockRetry.isTransient(RuntimeException("outer", SQLException("other", "SQLITE", 50))),
        )
    }

    @Test
    fun `extended SQLite result codes are compared by their primary low byte`() {
        // SQLITE_BUSY_SNAPSHOT(517)、SQLITE_BUSY_RECOVERY(261)、SQLITE_LOCKED_SHAREDCACHE(262)。
        assertTrue(SqliteLockRetry.isTransient(SQLException("snapshot", "SQLITE", 517)))
        assertTrue(SqliteLockRetry.isTransient(SQLException("recovery", "SQLITE", 261)))
        assertTrue(SqliteLockRetry.isTransient(SQLException("sharedcache", "SQLITE", 262)))
        // 低 8 位不是 5/6 的错误码仍不得误判。
        assertFalse(SqliteLockRetry.isTransient(SQLException("constraint", "SQLITE", 19)))
        assertFalse(SqliteLockRetry.isTransient(SQLException("other-extended", "SQLITE", 0x501)))
    }

    @Test
    fun `non-lock errors and missing throwable are not transient`() {
        assertFalse(SqliteLockRetry.isTransient(null))
        assertFalse(SqliteLockRetry.isTransient(IllegalStateException("boom")))
        assertFalse(SqliteLockRetry.isTransient(IllegalStateException("")))
        assertFalse(
            SqliteLockRetry.isTransient(RuntimeException("outer", IllegalStateException("boom"))),
        )
    }

    @Test
    fun `cause chain lookup is bounded to sixteen levels`() {
        // 第 16 层（depth=15）仍会被检查。
        var withinLimit: Throwable = IllegalStateException("database is locked")
        repeat(15) { withinLimit = RuntimeException("wrapper-$it", withinLimit) }
        assertTrue(SqliteLockRetry.isTransient(withinLimit))

        // 第 17 层（depth=16）超出上限，不再检查。
        var beyondLimit: Throwable = IllegalStateException("database is locked")
        repeat(16) { beyondLimit = RuntimeException("wrapper-$it", beyondLimit) }
        assertFalse(SqliteLockRetry.isTransient(beyondLimit))
    }

    @Test
    fun `cyclic cause chain terminates without looping forever`() {
        val a = IllegalStateException("loop a")
        val b = IllegalStateException("loop b")
        a.initCause(b)
        b.initCause(a)

        assertFalse(SqliteLockRetry.isTransient(a))
        assertFalse(SqliteLockRetry.isTransient(b))
    }

    @Test
    fun `backoff waits attempt times base milliseconds`() {
        val startedAt = System.nanoTime()
        SqliteLockRetry.backoff(attempt = 3, baseMs = 20L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        // 线性退避：3 × 20ms = 60ms；只断言下限，避免调度抖动造成误报。
        assertTrue(elapsedMs >= 50L, "expected at least 50ms, got ${elapsedMs}ms")
    }

    @Test
    fun `backoff with non-positive attempt or base returns immediately`() {
        val startedAt = System.nanoTime()
        SqliteLockRetry.backoff(attempt = 0, baseMs = 5_000L)
        SqliteLockRetry.backoff(attempt = -3, baseMs = 5_000L)
        SqliteLockRetry.backoff(attempt = 2, baseMs = -1L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue(elapsedMs < 1_000L, "non-positive backoff must not sleep, took ${elapsedMs}ms")
    }

    @Test
    fun `backoff restores the interrupt flag and throws when interrupted`() {
        Thread.currentThread().interrupt()
        try {
            assertThrows<InterruptedException> {
                SqliteLockRetry.backoff(attempt = 1, baseMs = 1_000L)
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
