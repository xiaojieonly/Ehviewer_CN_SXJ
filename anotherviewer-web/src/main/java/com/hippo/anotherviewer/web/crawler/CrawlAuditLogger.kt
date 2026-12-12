package com.hippo.anotherviewer.web.crawler

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.LocalDate

/**
 * 抓取审计日志（本地 JSONL，按天分文件）：每行一条事件，便于事后 review
 * 「什么时候、抓了什么、节奏多快、结果如何」。
 *
 * 为什么单独落文件而不是走 slf4j：日志系统会被轮转/压缩/采样，Review 需要
 * 稳定可解析的原始流水；JSONL 既能 `jq` 过滤，也能直接丢给脚本做速率统计。
 *
 * 事件约定（event 字段）：
 *  - `page_request`：放行一次 EH 页面请求（kind=list/detail/page/page_count，
 *    gid=0 表示列表页；url 为请求地址；waitMs=实际等待的节流时间）
 *  - `gallery_start`：开始处理一个画廊（gid/taskId）
 *  - `gallery_end`：画廊处理结束（gid/taskId/state）
 *  - `list_page`：列表页抓取结果（ruleId/items/gids）
 *  - `page_wait_interrupted`：等待节流时被中断（抓取中止）
 *
 * 默认目录 `${anotherviewer.data-dir}/logs/crawl-audit-yyyy-MM-dd.jsonl`；
 * 写失败只告警不回抛——审计日志绝不能影响抓取主链路。
 */
@Component
class CrawlAuditLogger(
    @Value("\${anotherviewer.crawler.audit-enabled:true}")
    private val enabled: Boolean = true,
    @Value("\${anotherviewer.crawler.audit-dir:\${anotherviewer.data-dir}/logs}")
    private val auditDir: String = "./data/logs",
) {
    private val logger = LoggerFactory.getLogger(CrawlAuditLogger::class.java)
    private val mapper: ObjectMapper = jacksonObjectMapper()
    private val lock = Any()
    private var currentDate: LocalDate? = null
    private var out: BufferedWriter? = null

    fun log(event: String, vararg fields: Pair<String, Any?>) {
        if (!enabled) return
        val line = try {
            val row = LinkedHashMap<String, Any?>(4 + fields.size)
            row["ts"] = Instant.now().toString()
            row["event"] = event
            for ((k, v) in fields) row[k] = v
            mapper.writeValueAsString(row)
        } catch (e: Exception) {
            logger.warn("crawl audit 序列化失败：{}", e.message)
            return
        }
        synchronized(lock) {
            try {
                val today = LocalDate.now()
                if (out == null || currentDate != today) {
                    out?.let { runCatching { it.close() } }
                    val dir = Paths.get(auditDir)
                    Files.createDirectories(dir)
                    out = Files.newBufferedWriter(
                        fileFor(today),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND,
                    )
                    currentDate = today
                }
                out?.apply {
                    write(line)
                    newLine()
                    flush()
                }
            } catch (e: Exception) {
                logger.warn("crawl audit 写入失败（{}）：{}", auditDir, e.message)
            }
        }
    }

    /** 当前生效的日志文件（测试与运维排查用；未启用时返回 null）。 */
    fun currentFile(): Path? = if (enabled) fileFor(LocalDate.now()) else null

    private fun fileFor(date: LocalDate): Path =
        Paths.get(auditDir, "crawl-audit-$date.jsonl")

    @PreDestroy
    fun close() {
        synchronized(lock) {
            runCatching { out?.close() }
            out = null
            currentDate = null
        }
    }
}
