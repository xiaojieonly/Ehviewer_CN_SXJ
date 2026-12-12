package com.hippo.anotherviewer.web.crawler

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Comparator

/**
 * 日志保留期清理（2026-12-12，统一 90 天上限）。
 *
 * - 应用日志 `server-yyyy-MM-dd.log`：logback `maxHistory` 自管；
 * - 访问日志 `access.yyyy-MM-dd.log`：Tomcat `max-days` 自管；
 * - 审计 JSONL `crawl-audit-yyyy-MM-dd.jsonl` 与原始 HTML `crawl-raw/yyyy-MM-dd/`
 *   没有自带滚动清理：本类按自然天文件名/目录名删除 `retention-days` 之前的产物。
 *
 * 只匹配严格命名的文件/目录，未识别的文件一律不动；删除失败只告警。
 */
@Component
class LogRetentionService(
    @Value("\${anotherviewer.logs.retention-days:90}")
    private val retentionDays: Long = 90,
    @Value("\${anotherviewer.crawler.audit-dir:\${anotherviewer.data-dir}/logs}")
    private val auditDir: String = "./data/logs",
    @Value("\${anotherviewer.crawler.raw-dir:\${anotherviewer.data-dir}/logs/crawl-raw}")
    private val rawDir: String = "./data/logs/crawl-raw",
) {
    companion object {
        private val AUDIT_FILE = Regex("^crawl-audit-(\\d{4}-\\d{2}-\\d{2})\\.jsonl$")
        private val DATE_DIR = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    }

    private val logger = LoggerFactory.getLogger(LogRetentionService::class.java)

    /** 启动时先清一次，避免长时间未重启时旧数据滞留。 */
    @EventListener(ApplicationReadyEvent::class)
    fun purgeOnStartup() = purge()

    /** 每天 03:30（跨天滚动完成后）清理一次。 */
    @Scheduled(cron = "0 30 3 * * *")
    fun purge() {
        val limit = LocalDate.now().minusDays(retentionDays)
        val auditDeleted = purgeAuditFiles(limit)
        val rawDeleted = purgeRawDirs(limit)
        if (auditDeleted > 0 || rawDeleted > 0) {
            logger.info(
                "日志保留清理：删除 {} 个审计文件、{} 个 HTML 归档目录（保留 {} 天）",
                auditDeleted,
                rawDeleted,
                retentionDays,
            )
        }
    }

    private fun purgeAuditFiles(limit: LocalDate): Int {
        val dir = Paths.get(auditDir)
        if (!Files.isDirectory(dir)) return 0
        var deleted = 0
        Files.newDirectoryStream(dir) { it.fileName.toString().startsWith("crawl-audit-") }.use { stream ->
            for (path in stream) {
                val date = AUDIT_FILE.matchEntire(path.fileName.toString())
                    ?.groupValues?.get(1)?.let(::parseDate) ?: continue
                if (date.isBefore(limit) && Files.isRegularFile(path) && deleteQuietly(path)) deleted++
            }
        }
        return deleted
    }

    private fun purgeRawDirs(limit: LocalDate): Int {
        val dir = Paths.get(rawDir)
        if (!Files.isDirectory(dir)) return 0
        var deleted = 0
        Files.newDirectoryStream(dir) { DATE_DIR.matches(it.fileName.toString()) }.use { stream ->
            for (path in stream) {
                val date = parseDate(path.fileName.toString()) ?: continue
                if (date.isBefore(limit) && Files.isDirectory(path) && deleteRecursively(path)) deleted++
            }
        }
        return deleted
    }

    private fun parseDate(text: String): LocalDate? =
        try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            null
        }

    private fun deleteQuietly(path: Path): Boolean =
        runCatching { Files.deleteIfExists(path) }
            .onFailure { logger.warn("删除日志失败（{}）：{}", path, it.message) }
            .isSuccess

    private fun deleteRecursively(root: Path): Boolean =
        runCatching {
            Files.walk(root).use { walk ->
                walk.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }.onFailure { logger.warn("删除归档目录失败（{}）：{}", root, it.message) }
            .isSuccess
}
