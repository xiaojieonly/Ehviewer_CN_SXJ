package com.hippo.anotherviewer.web.logging

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.spi.FilterReply
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * [SqliteBusyNoiseFilter] 单元测试：mock ILoggingEvent 验证
 * "仅 SqlExceptionHelper logger 且消息含 SQLITE_BUSY → DENY，其余 → NEUTRAL"。
 *
 * 测试消息取自生产日志（data-dir/logs/server-*.log）与 Hibernate SqlExceptionHelper
 * 实际输出格式（探针实证）。
 */
class SqliteBusyNoiseFilterTest {

    private val filter = SqliteBusyNoiseFilter()
    private val helperLogger = SqlExceptionHelper::class.java.name

    private fun event(loggerName: String?, message: String?): ILoggingEvent {
        val event = mock(ILoggingEvent::class.java)
        `when`(event.loggerName).thenReturn(loggerName)
        `when`(event.formattedMessage).thenReturn(message)
        return event
    }

    // ---- 抑制目标：SqlExceptionHelper 的 SQLITE_BUSY 族 ERROR ----

    @Test
    fun `denies SQLITE_BUSY error from SqlExceptionHelper`() {
        assertEquals(
            FilterReply.DENY,
            filter.decide(
                event(
                    helperLogger,
                    "[SQLITE_BUSY] The database file is locked (database is locked)",
                ),
            ),
        )
    }

    @Test
    fun `denies SQLITE_BUSY_SNAPSHOT variant from SqlExceptionHelper`() {
        assertEquals(
            FilterReply.DENY,
            filter.decide(
                event(
                    helperLogger,
                    "[SQLITE_BUSY_SNAPSHOT] Another database connection has already written to the database (database is locked)",
                ),
            ),
        )
    }

    @Test
    fun `denies busy marker embedded mid-message`() {
        assertEquals(
            FilterReply.DENY,
            filter.decide(event(helperLogger, "cause: SQLITE_BUSY inside longer text")),
        )
    }

    // ---- 放行：同 logger 的其余消息（含真实错误与配对 WARN）----

    @Test
    fun `keeps paired SQL-Error warning from SqlExceptionHelper`() {
        // 生产中 SQLITE_BUSY ERROR 行的配对 WARN"SQL Error: 5, SQLState: null"不含关键字，
        // 不在抑制范围——它不含数据内容，但保留可维持日志时序上下文。
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(event(helperLogger, "SQL Error: 5, SQLState: null")),
        )
    }

    @Test
    fun `keeps constraint violation error from SqlExceptionHelper`() {
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(
                event(
                    helperLogger,
                    "[SQLITE_CONSTRAINT] UNIQUE constraint failed: gallery.gid",
                ),
            ),
        )
    }

    @Test
    fun `keeps corruption error from SqlExceptionHelper`() {
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(event(helperLogger, "[SQLITE_CORRUPT] database disk image is malformed")),
        )
    }

    // ---- 放行：其他 logger（业务层重试上下文日志承载运维信息）----

    @Test
    fun `keeps app-level SQLITE_BUSY context log from other loggers`() {
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(
                event(
                    "com.hippo.anotherviewer.web.service.integrity.PageHashWriter",
                    "Failed to persist page hash baseline for gid=1: could not execute statement [[SQLITE_BUSY] The database file is locked (database is locked)]",
                ),
            ),
        )
    }

    @Test
    fun `keeps unrelated messages from other loggers`() {
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(event("com.hippo.anotherviewer.web.service.DownloadService", "gallery slot allocated")),
        )
    }

    // ---- 边界 ----

    @Test
    fun `marker match is case-sensitive`() {
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(event(helperLogger, "[sqlite_busy] lowercase variant")),
        )
    }

    @Test
    fun `tolerates null formatted message`() {
        assertEquals(FilterReply.NEUTRAL, filter.decide(event(helperLogger, null)))
    }

    @Test
    fun `tolerates null logger name`() {
        assertEquals(FilterReply.NEUTRAL, filter.decide(event(null, "[SQLITE_BUSY] x")))
    }
}
