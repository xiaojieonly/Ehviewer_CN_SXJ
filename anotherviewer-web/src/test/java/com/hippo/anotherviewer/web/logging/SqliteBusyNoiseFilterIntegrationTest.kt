package com.hippo.anotherviewer.web.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.sql.SQLException
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [SqliteBusyNoiseFilter] 集成测试：
 * 1. 走真实 Hibernate [SqlExceptionHelper.logExceptions] 路径（探针已实证其输出格式），
 *    验证 SQLITE_BUSY 的 ERROR 行被吞、配对 WARN 与真实错误（约束冲突）存活；
 * 2. 校验随包发布的 logback-spring.xml 确实把 Filter 挂到了 CONSOLE 与 DAILY 两个 appender。
 *
 * 注意：直接操作全局 logback LoggerContext 的 SqlExceptionHelper logger（设为 WARN、
 * 关闭 additive、挂带 Filter 的 ListAppender），[AfterEach] 完整恢复现场；
 * 项目未开 junit-platform.properties，测试串行执行，无并发干扰。
 */
class SqliteBusyNoiseFilterIntegrationTest {

    private val helperLoggerName = SqlExceptionHelper::class.java.name
    private lateinit var logger: Logger
    private lateinit var appender: ListAppender<ILoggingEvent>
    private var previousLevel: Level? = null
    private var previousAdditive = true

    @BeforeEach
    fun attachFilter() {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        logger = context.getLogger(helperLoggerName)
        previousLevel = logger.level
        previousAdditive = logger.isAdditive
        // 与生产一致跳过 DEBUG 分支（root=INFO），聚焦 WARN/ERROR 路径
        logger.level = Level.WARN
        logger.isAdditive = false
        appender = ListAppender<ILoggingEvent>()
        appender.addFilter(SqliteBusyNoiseFilter())
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detachFilter() {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = previousLevel
        logger.isAdditive = previousAdditive
    }

    @Test
    fun `real busy exception is suppressed while paired warning survives`() {
        SqlExceptionHelper(true).logExceptions(
            SQLException("[SQLITE_BUSY] The database file is locked (database is locked)", null, 5),
            null,
        )
        val messages = appender.list.map { it.formattedMessage }
        assertTrue(
            messages.none { it.contains("SQLITE_BUSY") },
            "SQLITE_BUSY ERROR 行应被 Filter 抑制，实际捕获: $messages",
        )
        assertTrue(
            messages.any { it.startsWith("SQL Error: 5") },
            "配对 WARN（SQL Error: 5, SQLState: null）不含关键字应放行，实际捕获: $messages",
        )
    }

    @Test
    fun `real busy snapshot exception is suppressed`() {
        SqlExceptionHelper(true).logExceptions(
            SQLException(
                "[SQLITE_BUSY_SNAPSHOT] Another database connection has already written to the database (database is locked)",
                null,
                5,
            ),
            null,
        )
        assertTrue(
            appender.list.none { it.formattedMessage.contains("SQLITE_BUSY") },
            "SQLITE_BUSY_SNAPSHOT ERROR 行应被 Filter 抑制，实际捕获: ${appender.list.map { it.formattedMessage }}",
        )
    }

    @Test
    fun `real constraint violation from same logger passes through`() {
        SqlExceptionHelper(true).logExceptions(
            SQLException("[SQLITE_CONSTRAINT] UNIQUE constraint failed: gallery.gid", null, 19),
            null,
        )
        val messages = appender.list.map { it.formattedMessage }
        assertTrue(
            messages.any { it.contains("[SQLITE_CONSTRAINT]") },
            "同 logger 的真实约束冲突错误不得误杀，实际捕获: $messages",
        )
    }

    @Test
    fun `shipped logback-spring xml attaches filter to both appenders`() {
        val xml = javaClass.getResourceAsStream("/logback-spring.xml")?.readBytes()
            ?: error("classpath 上找不到 logback-spring.xml（main resources 未进测试 classpath）")
        val doc = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(ByteArrayInputStream(xml))
        val appenders = doc.getElementsByTagName("appender")
        var consoleHasFilter = false
        var dailyHasFilter = false
        for (i in 0 until appenders.length) {
            val appenderEl = appenders.item(i)
            val name = appenderEl.attributes.getNamedItem("name")?.nodeValue
            val hasFilter = (0 until appenderEl.childNodes.length).any { j ->
                val child = appenderEl.childNodes.item(j)
                child.nodeName == "filter" &&
                    child.attributes?.getNamedItem("class")?.nodeValue ==
                    SqliteBusyNoiseFilter::class.java.name
            }
            when (name) {
                "CONSOLE" -> consoleHasFilter = hasFilter
                "DAILY" -> dailyHasFilter = hasFilter
            }
        }
        assertTrue(consoleHasFilter, "CONSOLE appender 必须挂载 SqliteBusyNoiseFilter")
        assertTrue(dailyHasFilter, "DAILY appender 必须挂载 SqliteBusyNoiseFilter")
    }
}
