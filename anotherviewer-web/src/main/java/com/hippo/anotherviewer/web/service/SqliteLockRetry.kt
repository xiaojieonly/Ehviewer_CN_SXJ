package com.hippo.anotherviewer.web.service

import org.springframework.dao.PessimisticLockingFailureException
import java.sql.SQLException

/**
 * SQLite 瞬时写冲突的识别与退避（WAL 下 SQLITE_BUSY_SNAPSHOT / SQLITE_BUSY /
 * SQLITE_LOCKED）。
 *
 * `busy_timeout` 只等「另一个连接正在写」的纯写锁；读后写升级快照（WAL 快照冲突）
 * 驱动会立刻报 `[SQLITE_BUSY_SNAPSHOT] ... database is locked`，Spring 将其翻译为
 * [org.springframework.dao.CannotAcquireLockException]（`PessimisticLockingFailureException`
 * 家族，Spring 6 / Boot 3.4 同一层级还含 CannotSerializeTransactionException /
 * DeadlockLoserDataAccessException；乐观锁异常不在此列，不重试）。这类失败是瞬时的：
 * 整笔事务回滚后，退避片刻重试即可落地。这里只认锁/快照冲突（Spring 悲观锁异常
 * 类型、cause 链文案、SQLite 错误码），不吞其它数据访问异常。
 */
internal object SqliteLockRetry {

    /** SQLite 主结果码（extended result code 低 8 位）：5 = SQLITE_BUSY，6 = SQLITE_LOCKED。 */
    private const val SQLITE_BUSY = 5
    private const val SQLITE_LOCKED = 6
    private const val SQLITE_PRIMARY_CODE_MASK = 0xff

    /** cause 链最多下钻层数（防深层包装/循环链）。 */
    private const val MAX_CAUSE_DEPTH = 16

    /**
     * 递归检查 cause 链（限深 16、防自环）：是否瞬时 SQLite 写锁冲突。
     *
     * 识别口径（任一命中即瞬时）：
     * - Spring 悲观锁失败家族 [PessimisticLockingFailureException]（含实测的
     *   [org.springframework.dao.CannotAcquireLockException] 与
     *   CannotSerializeTransactionException / DeadlockLoserDataAccessException）；
     * - 消息含 `SQLITE_BUSY` / `SQLITE_LOCKED` / `database is locked` /
     *   `database table is locked` / `database schema is locked`（大小写不敏感）；
     * - [SQLException] 的 SQLite 主结果码是 BUSY(5) 或 LOCKED(6)——sqlite-jdbc 对
     *   SQLITE_BUSY_SNAPSHOT(517) 等 extended result code 可能直接原样给出，故先取低
     *   8 位主码再比较（517 & 0xff = 5、262 & 0xff = 6）。
     *
     * 不把 `OptimisticLockingFailureException` 当瞬时锁冲突（不是 SQLite 写锁，
     * 重试无意义）；其它异常（含 Error/null）返回 false。
     */
    fun isTransient(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is PessimisticLockingFailureException) return true
            val message = current.message
            if (message != null && isLockMessage(message)) return true
            if (current is SQLException) {
                val primaryCode = current.errorCode and SQLITE_PRIMARY_CODE_MASK
                if (primaryCode == SQLITE_BUSY || primaryCode == SQLITE_LOCKED) return true
            }
            val next = current.cause
            current = if (next === current) null else next
            depth++
        }
        return false
    }

    private fun isLockMessage(message: String): Boolean =
        message.contains("SQLITE_BUSY", ignoreCase = true) ||
            message.contains("SQLITE_LOCKED", ignoreCase = true) ||
            message.contains("database is locked", ignoreCase = true) ||
            message.contains("database table is locked", ignoreCase = true) ||
            message.contains("database schema is locked", ignoreCase = true)

    /**
     * 第 [attempt] 次重试（1-based）前的线性退避：等待 [attempt] × [baseMs] 毫秒。
     * `attempt <= 0` 或 `baseMs <= 0` 时立即返回（不抛 IllegalArgumentException）。
     * 被中断时恢复中断标记并抛出 [InterruptedException]（由外层异常处理记录）。
     */
    fun backoff(attempt: Int, baseMs: Long) {
        if (attempt <= 0 || baseMs <= 0L) return
        try {
            Thread.sleep(baseMs * attempt)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }
}
