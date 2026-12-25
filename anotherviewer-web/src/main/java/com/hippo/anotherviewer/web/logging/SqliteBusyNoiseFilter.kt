package com.hippo.anotherviewer.web.logging

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.spi.FilterReply
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper

/**
 * 精准抑制 Hibernate SqlExceptionHelper 打出的瞬态 SQLITE_BUSY 锁竞争 ERROR 噪音。
 *
 * 背景：SQLite（WAL）高并发写下的瞬态锁竞争——JDBC URL 已带 busy_timeout=30000，
 * 写入侧有内置重试，业务层（PageHashWriter/DownloadProgressPersister 等）也各自
 * 打了带上下文的 WARN 重试日志；但 Hibernate 的 SqlExceptionHelper 仍会把原始
 * SQLException 消息无条件以 ERROR 级打出，形如
 *   "[SQLITE_BUSY] The database file is locked (database is locked)"
 *   "[SQLITE_BUSY_SNAPSHOT] Another database connection has already written to the database (database is locked)"
 * 的虚假告警（见生产 data-dir/logs/server-*.log）。此类事件属可重试瞬态，无数据丢失。
 *
 * 规则（宁严勿松，避免误杀）：
 * - 仅当 logger 名恰为 [SqlExceptionHelper] 的全限定名，且 formatted message 含
 *   "SQLITE_BUSY" 子串（覆盖 SQLITE_BUSY / SQLITE_BUSY_SNAPSHOT / SQLITE_BUSY_RECOVERY
 *   等全部瞬态锁竞争族）时 DENY；
 * - 其余一律 NEUTRAL（绝不 ACCEPT，不短路过滤器链上的其他过滤器）：
 *   同 logger 的真实错误（SQLITE_CONSTRAINT 约束冲突、SQLITE_CORRUPT 等）消息不含
 *   该关键字，原样放行；其他 logger（业务重试上下文日志）含 SQLITE_BUSY 的日志
 *   同样原样放行——它们承载"哪张表哪一行失败并重试"的运维信息。
 *
 * 为什么不用 Janino EvalFilter：项目依赖树（runtimeClasspath）中没有
 * org.codehaus.janino，引入新运行时依赖超出本次改动范围；自定义 Filter 可单测、
 * 行为完全可控。logger 名经运行时探针验证：Hibernate 6 通过
 * Logger.getMessageLogger(CoreMessageLogger, SqlExceptionHelper.class.getName())
 * 建 logger，事件 loggerName 即 [SqlExceptionHelper] 全限定名，与生产日志一致。
 *
 * 挂载点：logback-spring.xml 的 CONSOLE / DAILY 两个 appender。
 */
class SqliteBusyNoiseFilter : Filter<ILoggingEvent>() {

    override fun decide(event: ILoggingEvent): FilterReply {
        if (event.loggerName != NOISE_LOGGER) {
            return FilterReply.NEUTRAL
        }
        val message = event.formattedMessage ?: return FilterReply.NEUTRAL
        return if (message.contains(NOISE_MARKER)) FilterReply.DENY else FilterReply.NEUTRAL
    }

    companion object {
        /**
         * SqlExceptionHelper 实际使用的 slf4j/logback logger 名（jboss-logging
         * getMessageLogger 的 category 参数 = 该类全限定名），用类引用避免字符串漂移。
         */
        private val NOISE_LOGGER: String = SqlExceptionHelper::class.java.name

        /** SQLite busy 族结果码标记；大小写敏感（驱动输出恒为大写）。 */
        private const val NOISE_MARKER = "SQLITE_BUSY"
    }
}
