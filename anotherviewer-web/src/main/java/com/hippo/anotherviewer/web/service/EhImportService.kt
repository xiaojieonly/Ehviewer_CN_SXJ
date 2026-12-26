package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hippo.anotherviewer.web.dto.EhCookieImportResult
import com.hippo.anotherviewer.web.dto.EhImportCookieDto
import com.hippo.anotherviewer.web.dto.EhImportedCounts
import com.hippo.anotherviewer.web.dto.EhImportResponse
import com.hippo.anotherviewer.web.dto.JobType
import com.hippo.anotherviewer.web.entity.BlackListEntity
import com.hippo.anotherviewer.web.entity.BookmarkInfoEntity
import com.hippo.anotherviewer.web.entity.DownloadDirnameEntity
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.DownloadLabelEntity
import com.hippo.anotherviewer.web.entity.FilterEntity
import com.hippo.anotherviewer.web.entity.GalleryInfoBase
import com.hippo.anotherviewer.web.entity.GalleryTagsEntity
import com.hippo.anotherviewer.web.entity.HistoryInfoEntity
import com.hippo.anotherviewer.web.entity.LocalFavoriteInfoEntity
import com.hippo.anotherviewer.web.entity.QuickSearchEntity
import com.hippo.anotherviewer.web.repository.BlackListRepository
import com.hippo.anotherviewer.web.repository.BookmarkInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadDirnameRepository
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.FilterRepository
import com.hippo.anotherviewer.web.repository.GalleryTagsRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import com.hippo.anotherviewer.web.repository.LocalFavoriteInfoRepository
import com.hippo.anotherviewer.web.repository.QuickSearchRepository
import okhttp3.Cookie
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/**
 * 原版 EhViewer 备份导入（线 B，B3，B2 异步化）。表驱动扫描：以 `PRAGMA table_info`
 * 感知上传 sqlite db 实际存在的表与列集，对已知源表逐表映射，缺列落默认值。gid 冲突
 * 默认跳过（计 skipped），`force=true` 时 upsert。可选 cookies 段仅收容站点域 cookie
 * 写入 [SiteSessionManager.cookieStore]（进程级会话，重启失效）。
 *
 * 异步化（方案 plan-2026-08-06）：HTTP 线程经 [prepareImport] 只做同步准备（空文件
 * 校验 + 落临时文件 + 读 cookies 字节——MultipartFile 必须在 HTTP 线程读完），重活
 * [runImport] 在 JobService 线程池运行，事务绑定在该方法上（事务线程绑定语义）。
 * 进度上报见附录 A4：total = 源库各表 COUNT(*) 求和，逐行递增 processed。
 *
 * 写锁策略：SQLite 单写者，导入若用一个巨型事务独占写锁，会饿死所有并发写
 * （保存配置 PUT /preferences、sync push 等，等满 busy_timeout 后 SQLITE_BUSY 500）。
 * 故 [runImport] 不做整导入大事务，改为按批提交（[IMPORT_BATCH_SIZE] 行/批），
 * 每批持有写锁仅毫秒级；批内行原子，跨批失败保留已提交批次（重跑幂等，force upsert）。
 */
@Service
class EhImportService(
    private val favoriteRepository: LocalFavoriteInfoRepository,
    private val historyRepository: HistoryInfoRepository,
    private val downloadRepository: DownloadInfoRepository,
    private val bookmarkRepository: BookmarkInfoRepository,
    private val filterRepository: FilterRepository,
    private val quickSearchRepository: QuickSearchRepository,
    private val downloadLabelRepository: DownloadLabelRepository,
    private val downloadDirnameRepository: DownloadDirnameRepository,
    private val blackListRepository: BlackListRepository,
    private val galleryTagsRepository: GalleryTagsRepository,
    private val sessionManager: SiteSessionManager,
    private val downloadDirIndex: DownloadDirIndex,
    private val transactionManager: PlatformTransactionManager? = null,
) {
    private val logger = LoggerFactory.getLogger(EhImportService::class.java)
    private val mapper = jacksonObjectMapper()

    /**
     * 导入行落 `完成` 的判据：磁盘存储池已有 ≥1 个 >0 字节页面文件。
     * （阅读/下载完成后由下载管线补全校验，见 DownloadService.completeIfVerified。）
     */
    private fun hasUsablePushedContent(gid: Long): Boolean =
        downloadDirIndex.pageCount(gid) > 0

    /** prep 产物：db 临时文件 + cookies 字节（worker 线程不再触碰 MultipartFile）。 */
    data class PreparedImport(
        val dbPath: Path,
        val cookieBytes: ByteArray?,
    )

    /** 同步准备（HTTP 线程）：空文件 400 校验、落 db 临时文件、读 cookies 字节。 */
    fun prepareImport(file: MultipartFile, cookies: MultipartFile?): PreparedImport {
        if (file.isEmpty) throw IllegalArgumentException("上传的 EhViewer 备份文件为空")
        val dbPath = Files.createTempFile("ehviewer-import-", ".db")
        try {
            file.inputStream.use { input ->
                Files.newOutputStream(dbPath).use { output -> input.transferTo(output) }
            }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(dbPath) }
            throw e
        }
        return PreparedImport(dbPath, cookies?.bytes)
    }

    /** 同步测试入口：prep + 全量导入（进度 no-op）。生产路径由 [runImport] 承接。
     *  外层事务保留同步原子性：内部 [forEachRow] 的 TransactionTemplate 为 REQUIRED
     *  传播，加入本事务而非独立提交。 */
    @Transactional
    fun importEhViewer(file: MultipartFile, cookies: MultipartFile?, force: Boolean, username: String): EhImportResponse {
        val prepared = prepareImport(file, cookies)
        return runImport(prepared.dbPath, prepared.cookieBytes, force, username, NOOP_HANDLE)
    }

    /**
     * worker 线程导入（JobService 经 Spring 代理调用）。不做整导入大事务：按批
     * [forEachRow] 提交（见类注释「写锁策略」），每批一个短事务，写锁毫秒级让出。
     * 进度（附录 A4）：解析备份文件 → 各表阶段（total = 源表 COUNT(*) 求和，缺失表
     * 不占 total；逐行递增 processed）→ Cookie → 写入数据库。finally 清理 db 临时文件。
     */
    fun runImport(
        dbPath: Path,
        cookieBytes: ByteArray?,
        force: Boolean,
        username: String,
        handle: JobService.JobHandle,
    ): EhImportResponse {
        try {
            val (outcome, progress) = importDatabase(dbPath, username, force, handle)
            val cookieResult = cookieBytes?.let { importCookies(it, progress) } ?: EhCookieImportResult()
            handle.stage("写入数据库")
            return EhImportResponse(
                success = true,
                imported = outcome.imported,
                cookies = cookieResult,
                skipped = outcome.skipped,
            )
        } finally {
            runCatching { Files.deleteIfExists(dbPath) }
        }
    }

    private fun importDatabase(
        dbPath: Path,
        username: String,
        force: Boolean,
        handle: JobService.JobHandle,
    ): Pair<ImportOutcome, ImportProgress> {
        val outcome = ImportOutcome()
        DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { conn ->
            val tables = existingTables(conn)
            val total = tableRowCounts(conn, tables).values.sum()
            val progress = ImportProgress(handle, total)
            progress.begin("解析备份文件")
            tables["DOWNLOAD_LABELS"]?.let { importDownloadLabels(conn, it, username, force, outcome, progress, "下载标签") }
            tables["DOWNLOADS"]?.let { importDownloads(conn, it, username, force, outcome, progress, "下载记录") }
            tables["DOWNLOAD_DIRNAME"]?.let { importDownloadDirnames(conn, it, force, outcome, progress, "下载目录") }
            tables["HISTORY"]?.let { importHistory(conn, it, username, force, outcome, progress, "历史") }
            tables["BOOKMARKS"]?.let { importBookmarks(conn, it, username, force, outcome, progress, "书签") }
            tables["LOCAL_FAVORITES"]?.let { importLocalFavorites(conn, it, username, force, outcome, progress, "收藏") }
            tables["FILTER"]?.let { importFilters(conn, it, username, force, outcome, progress, "过滤") }
            tables["QUICK_SEARCH"]?.let { importQuickSearches(conn, it, username, force, outcome, progress, "快速搜索") }
            tables["BLACK_LIST"]?.let { importBlackList(conn, it, username, force, outcome, progress, "黑名单") }
            tables["GALLERY_TAGS"]?.let { importGalleryTags(conn, it, force, outcome, progress, "作品标签") }
            return outcome to progress
        }
    }

    /** 预统计：仅对白名单内且实际存在的源表 COUNT(*)（缺失表不占 total）。 */
    private fun tableRowCounts(conn: Connection, tables: Map<String, String>): Map<String, Long> {
        val counts = mutableMapOf<String, Long>()
        tables.forEach { (key, name) ->
            if (isImportableTable(key)) {
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT COUNT(*) FROM \"$name\"").use { rs ->
                        if (rs.next()) counts[key] = rs.getLong(1)
                    }
                }
            }
        }
        return counts
    }

    /** 逐行进度计数：total = 源表 COUNT(*) 求和；processed 全程递增；每行上报一次。 */
    private class ImportProgress(
        private val handle: JobService.JobHandle,
        private val total: Long,
    ) {
        var processed: Long = 0L
            private set

        /** 阶段开始上报（0 行表也上报一次以切换 stage）。 */
        fun begin(stage: String) {
            handle.progress(stage, processed, total)
        }

        fun row(stage: String) {
            processed++
            handle.progress(stage, processed, total)
        }
    }

    private fun existingTables(conn: Connection): Map<String, String> {
        val tables = mutableMapOf<String, String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs ->
                while (rs.next()) {
                    val name = rs.getString(1)
                    tables[name.uppercase()] = name
                }
            }
        }
        return tables
    }

    private fun tableColumns(conn: Connection, table: String): Set<String> {
        // 上传库的 sqlite_master 不可信：仅当表名命中白名单才允许拼进 SQL，
        // 其余一律跳过，绝不把任意表名作为标识符插值。
        if (!isImportableTable(table)) return emptySet()
        val cols = mutableSetOf<String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA table_info(\"$table\")").use { rs ->
                while (rs.next()) cols += rs.getString(2).lowercase()
            }
        }
        return cols
    }

    private fun loadRows(conn: Connection, table: String): List<SourceRow> {
        if (!isImportableTable(table)) return emptyList()
        val columns = tableColumns(conn, table)
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT * FROM \"$table\"").use { rs ->
                val rows = mutableListOf<SourceRow>()
                while (rs.next()) {
                    val values = columns.associateWith { rs.getObject(it) }
                    rows += SourceRow(columns, values)
                }
                return rows
            }
        }
    }

    private fun importDownloadLabels(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val label = row.str("label")?.takeIf { it.isNotBlank() } ?: return@forEachRow
            val existing = downloadLabelRepository.findByLabel(label)
            if (existing != null && !force) return@forEachRow
            val entity = existing ?: DownloadLabelEntity()
            entity.apply {
                this.label = label
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.username = username
            }
            downloadLabelRepository.save(entity)
            outcome.imported = outcome.imported.copy(labels = outcome.imported.labels + 1)
        }
    }

    private fun importDownloads(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val existing = downloadRepository.findByGid(gid)
            if (existing != null) {
                if (existing.username != null && existing.username != username) {
                    outcome.skipped++
                    return@forEachRow
                }
                if (!force) {
                    outcome.skipped++
                    return@forEachRow
                }
            }
            val entity = existing ?: DownloadInfoEntity()
            entity.apply {
                row.applyGalleryInfo(this)
                // 2026-08-30（用户裁决）：导入 .db 的所有画廊一律视为「未下载完成」
                // ——state 无视旧值置 0（NONE/WAIT），除非本轮能匹配到磁盘上已存在
                // 的完整页面文件（此时可直接置 3=完成后按需校验）。阅读/全部下载
                // 时若匹配到存储池文件（downloads/<gid>/%04d.* 数量==total 且 >0
                // 字节）再置 3（§需求 1 完成化逻辑见 ImageProxyController.servePushed
                // / DownloadService.completeIfVerified）。
                this.state = if (hasUsablePushedContent(row.long("gid"))) 3 else 0
                this.legacy = row.int("legacy")
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.total = 0
                this.done = 0
                this.downloadDir = row.str("archive_uri")
                this.label = resolveLabelId(row.str("label"), row.long("time"), username)
                this.username = username
            }
            downloadRepository.save(entity)
            outcome.imported = outcome.imported.copy(downloads = outcome.imported.downloads + 1)
        }
    }

    private fun importDownloadDirnames(
        conn: Connection,
        table: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val dirname = row.str("dirname") ?: return@forEachRow
            val existing = downloadDirnameRepository.findByGid(gid)
            if (existing != null && !force) return@forEachRow
            val entity = existing ?: DownloadDirnameEntity()
            entity.gid = gid
            entity.dirname = dirname
            downloadDirnameRepository.save(entity)
            outcome.imported = outcome.imported.copy(dirnames = outcome.imported.dirnames + 1)
        }
    }

    private fun importHistory(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val existing = historyRepository.findByGid(gid)
            if (existing != null) {
                if (existing.username != null && existing.username != username) {
                    outcome.skipped++
                    return@forEachRow
                }
                if (!force) {
                    outcome.skipped++
                    return@forEachRow
                }
            }
            val entity = existing ?: HistoryInfoEntity()
            entity.apply {
                row.applyGalleryInfo(this)
                this.mode = row.int("mode")
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.username = username
            }
            historyRepository.save(entity)
            outcome.imported = outcome.imported.copy(history = outcome.imported.history + 1)
        }
    }

    private fun importBookmarks(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val existing = bookmarkRepository.findByGid(gid)
            if (existing != null) {
                if (existing.username != null && existing.username != username) {
                    return@forEachRow
                }
                if (!force) return@forEachRow
            }
            val entity = existing ?: BookmarkInfoEntity()
            entity.apply {
                row.applyGalleryInfo(this)
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.note = row.int("page").toString()
                this.username = username
            }
            bookmarkRepository.save(entity)
            outcome.imported = outcome.imported.copy(bookmarks = outcome.imported.bookmarks + 1)
        }
    }

    private fun importLocalFavorites(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val existing = favoriteRepository.findByGid(gid)
            if (existing != null) {
                if (existing.username != null && existing.username != username) {
                    return@forEachRow
                }
                if (!force) return@forEachRow
            }
            val entity = existing ?: LocalFavoriteInfoEntity()
            entity.apply {
                row.applyGalleryInfo(this)
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.username = username
            }
            favoriteRepository.save(entity)
            outcome.imported = outcome.imported.copy(favorites = outcome.imported.favorites + 1)
        }
    }

    private fun importFilters(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        // MASTER-2026-08-22 P8：预加载 (type,text)→实体 索引，逐行查找从
        // O(n×m)（每行 findAll 全表扫描）降为 O(n+m)。
        val existingByKey = filterRepository.findAll()
            .associateBy { it.type to it.text }
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val type = row.int("mode")
            val text = row.str("text")?.takeIf { it.isNotBlank() } ?: return@forEachRow
            val existing = existingByKey[type to text]
            if (existing != null && !force) return@forEachRow
            val entity = existing ?: FilterEntity()
            entity.apply {
                this.type = type
                this.text = text
                this.enabled = if (row.has("enable")) row.boolean("enable") else true
                this.lastModified = 0
                this.username = username
            }
            filterRepository.save(entity)
            outcome.imported = outcome.imported.copy(filters = outcome.imported.filters + 1)
        }
    }

    private fun importQuickSearches(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val name = row.str("name")?.takeIf { it.isNotBlank() } ?: return@forEachRow
            val existing = quickSearchRepository.findByName(name)
            if (existing != null && !force) return@forEachRow
            val entity = existing ?: QuickSearchEntity()
            entity.apply {
                this.name = name
                this.mode = row.int("mode")
                this.category = row.int("category")
                this.keyword = row.str("keyword")
                this.advanceSearch = row.int("advance_search")
                this.minRating = row.int("min_rating")
                this.pageFrom = row.int("page_from")
                this.pageTo = row.int("page_to")
                this.time = row.long("time")
                this.lastModified = row.long("time")
                this.username = username
            }
            quickSearchRepository.save(entity)
            outcome.imported = outcome.imported.copy(quickSearches = outcome.imported.quickSearches + 1)
        }
    }

    private fun importBlackList(
        conn: Connection,
        table: String,
        username: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        // MASTER-2026-08-22 P7：如实化——EH v7 的 BLACK_LIST 源表逐行携带条目内容，
        // 但本服务端 BlackListEntity 仅 user 一列（黑名单执行在 EH 账号设置侧，
        // 本地只落「用户启用黑名单」标志行），故计数反映的是标志行（≤1）而非
        // 源表条目数；且仅在真正新建行时计数，force 重复导入不再虚增。
        progress.begin(stage)
        val rows = loadRows(conn, table)
        rows.forEach { progress.row(stage) }
        if (rows.isEmpty()) return
        val existing = blackListRepository.findByUser(username)
        if (existing != null && !force) return
        val created = existing == null
        if (created) {
            blackListRepository.save(BlackListEntity().apply { this.user = username })
        }
        if (created) {
            outcome.imported = outcome.imported.copy(blackList = outcome.imported.blackList + 1)
        }
    }

    private fun importGalleryTags(
        conn: Connection,
        table: String,
        force: Boolean,
        outcome: ImportOutcome,
        progress: ImportProgress,
        stage: String,
    ) {
        progress.begin(stage)
        forEachRow(loadRows(conn, table)) { row ->
            progress.row(stage)
            val gid = row.long("gid")
            val existingTags = galleryTagsRepository.findByGid(gid)
            if (existingTags.isNotEmpty() && !force) return@forEachRow
            if (existingTags.isNotEmpty()) {
                galleryTagsRepository.deleteByGid(gid)
            }
            var written = 0
            GALLERY_TAG_NAMESPACES.forEach { ns ->
                row.str(ns)?.split(",")?.forEach { rawTag ->
                    val tag = rawTag.trim()
                    if (tag.isNotEmpty()) {
                        galleryTagsRepository.save(GalleryTagsEntity().apply {
                            this.gid = gid
                            this.tag = tag
                            this.tagNamespace = ns
                        })
                        written++
                    }
                }
            }
            if (written > 0) {
                outcome.imported = outcome.imported.copy(galleryTags = outcome.imported.galleryTags + written)
            }
        }
    }

    private fun resolveLabelId(labelName: String?, time: Long, username: String): Int {
        if (labelName.isNullOrEmpty()) return 0
        downloadLabelRepository.findByLabel(labelName)?.let { return it.id.toInt() }
        val created = downloadLabelRepository.save(DownloadLabelEntity().apply {
            label = labelName
            this.time = time
            lastModified = time
            this.username = username
        })
        return created.id.toInt()
    }

    // ---- cookies 段 ----

    private fun importCookies(bytes: ByteArray, progress: ImportProgress): EhCookieImportResult {
        progress.begin("Cookie")
        val cookies = if (isSqlite(bytes)) readCookieDb(bytes) else parseCookieJson(bytes)
        var siteDomain = 0
        var imported = 0
        val importedNames = mutableSetOf<String>()
        cookies.forEach { c ->
            progress.row("Cookie")
            if (!isSiteDomain(c.domain)) return@forEach
            siteDomain++
            importedNames.add(c.name)
            buildOkHttpCookie(c)?.let {
                sessionManager.cookieStore.addCookie(it)
                imported++
            }
        }
        maybePurgeStaleIgneous(importedNames)
        // ADR-0004：导入即持久化，重启后经 ehSession 恢复（不再会话级失效）。
        if (imported > 0) sessionManager.saveSessionSnapshot()
        return EhCookieImportResult(imported = imported, siteDomain = siteDomain)
    }

    /**
     * WebUI 备选入口（P1）：导入粘贴的 cookie 文本——已登录会话的原始
     * `name=value` 对（Cookie 头风格；`;`、换行或二者混合分隔）。忽略不含 `=`
     * 的属性 token（Secure、HttpOnly…）与已知属性名（expires、path、domain…）；
     * cf_clearance 丢弃（绑定别的机器 UA+IP 的 clearance cookie 比没有更糟，
     * 同 SiteSessionManager.materializeCookies 口径）。身份 cookie 按 app
     * CookieSignInScene.storeCookie 先例扇出到三个画廊域，成功后立即持久化。
     */
    fun importPastedCookies(raw: String): EhCookieImportResult {
        val pairs = mutableMapOf<String, String>()
        raw.split(';', '\n', '\r', '\t')
            .forEach { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty() || !trimmed.contains('=')) return@forEach
                val name = trimmed.substringBefore('=').trim()
                val value = trimmed.substringAfter('=').trim().trim('"')
                if (name.isEmpty() || value.isEmpty()) return@forEach
                if (name.equals(SiteSessionManager.CF_CLEARANCE_NAME, ignoreCase = true)) return@forEach
                if (name.lowercase() in COOKIE_ATTRIBUTE_NAMES) return@forEach
                pairs[name] = value
            }
        maybePurgeStaleIgneous(pairs.keys)
        var imported = 0
        pairs.forEach { (name, value) ->
            PASTE_FANOUT_DOMAINS.forEach { domain ->
                buildOkHttpCookie(
                    EhImportCookieDto(name = name, value = value, expiresAt = 0, domain = domain)
                )?.let { sessionManager.cookieStore.addCookie(it) }
            }
            imported++
        }
        // ADR-0004：导入即持久化（与备份导入的 cookie 段一致）。
        if (imported > 0) sessionManager.saveSessionSnapshot()
        return EhCookieImportResult(imported = imported, siteDomain = imported)
    }

    /**
     * 导入集合一致性：集合带身份 cookie 但不带 igneous 时，存储里残留的 igneous
     * 必然不属于本次会话（正典：stale igneous 令 exhentai 空 200 软阻断；身份-only
     * 反而会在首个已认证 GET 被补发新值），一次性清除以免导入后继续静默软阻断。
     */
    private fun maybePurgeStaleIgneous(names: Set<String>) {
        val hasIdentity = names.any { it.equals(SiteSessionManager.KEY_IPB_MEMBER_ID, true) } &&
            names.any { it.equals(SiteSessionManager.KEY_IPB_PASS_HASH, true) }
        val hasIgneous = names.any { it.equals(SiteSessionManager.KEY_IGNEOUS, true) }
        if (!hasIdentity || hasIgneous) return
        val removed = sessionManager.purgeCookiesByName(setOf(SiteSessionManager.KEY_IGNEOUS))
        if (removed > 0) {
            logger.warn(
                "Import set carries identity but no igneous: purged {} stale igneous cookie(s)",
                removed,
            )
        }
    }

    private fun isSqlite(bytes: ByteArray): Boolean =
        bytes.size >= 16 && bytes.copyOfRange(0, 16).contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))

    private fun readCookieDb(bytes: ByteArray): List<EhImportCookieDto> {
        val tmp = Files.createTempFile("ehviewer-cookies-", ".db")
        try {
            Files.write(tmp, bytes)
            DriverManager.getConnection("jdbc:sqlite:${tmp.toAbsolutePath()}").use { conn ->
                val rows = mutableListOf<EhImportCookieDto>()
                conn.createStatement().use { stmt ->
                    stmt.executeQuery(
                        "SELECT NAME, VALUE, EXPIRES_AT, DOMAIN, PATH, SECURE, HTTP_ONLY, PERSISTENT, HOST_ONLY FROM OK_HTTP_3_COOKIE"
                    ).use { rs ->
                        while (rs.next()) {
                            val name = rs.getString("NAME") ?: continue
                            val domain = rs.getString("DOMAIN") ?: continue
                            rows += EhImportCookieDto(
                                name = name,
                                value = rs.getString("VALUE") ?: "",
                                expiresAt = rs.getLong("EXPIRES_AT"),
                                domain = domain,
                                path = rs.getString("PATH") ?: "/",
                                secure = rs.getInt("SECURE") == 1,
                                httpOnly = rs.getInt("HTTP_ONLY") == 1,
                                persistent = rs.getInt("PERSISTENT") == 1,
                                hostOnly = rs.getInt("HOST_ONLY") == 1,
                            )
                        }
                    }
                }
                return rows
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun parseCookieJson(bytes: ByteArray): List<EhImportCookieDto> = mapper.readValue(bytes)

    private fun buildOkHttpCookie(c: EhImportCookieDto): Cookie? = try {
        val expiresAt = if (c.expiresAt > 0) c.expiresAt else Long.MAX_VALUE
        val builder = Cookie.Builder()
            .name(c.name)
            .value(c.value)
            .expiresAt(expiresAt)
            .path(c.path.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" })
        val domain = normalizeDomain(c.domain)
        if (c.hostOnly) {
            builder.hostOnlyDomain(domain)
        } else {
            builder.domain(domain)
        }
        if (c.secure) builder.secure()
        if (c.httpOnly) builder.httpOnly()
        builder.build()
    } catch (e: Exception) {
        logger.warn("忽略无法导入的 cookie {}@{}: {}", c.name, c.domain, e.message)
        null
    }

    private fun normalizeDomain(domain: String): String =
        domain.trim().lowercase().removePrefix(".").trimEnd('.')

    private fun isSiteDomain(domain: String): Boolean {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return false
        return SITE_DOMAINS.any { it == d || d.endsWith(".$it") }
    }

    private data class ImportOutcome(
        var imported: EhImportedCounts = EhImportedCounts(),
        var skipped: Int = 0,
    )

    private class SourceRow(private val columns: Set<String>, private val values: Map<String, Any?>) {
        fun has(col: String): Boolean = col in columns
        fun str(col: String): String? = values[col]?.toString()
        fun long(col: String): Long = (values[col] as? Number)?.toLong() ?: 0L
        fun int(col: String): Int = (values[col] as? Number)?.toInt() ?: 0
        fun float(col: String): Float = (values[col] as? Number)?.toFloat() ?: 0f
        fun boolean(col: String): Boolean = (values[col] as? Number)?.toInt() == 1
    }

    private fun SourceRow.applyGalleryInfo(entity: GalleryInfoBase) {
        entity.gid = long("gid")
        entity.token = str("token") ?: ""
        entity.title = str("title")
        entity.titleJpn = str("title_jpn")
        entity.thumb = str("thumb")
        entity.category = int("category")
        entity.posted = str("posted")
        entity.uploader = str("uploader")
        entity.rating = float("rating")
        entity.rated = boolean("rated")
        entity.simpleLanguage = str("simple_language")
        entity.simpleTags = str("simple_tags")
        entity.thumbWidth = int("thumb_width")
        entity.thumbHeight = int("thumb_height")
        entity.spanSize = int("span_size")
        entity.spanIndex = int("span_index")
        entity.spanGroupIndex = int("span_group_index")
        entity.favoriteSlot = if (has("favorite_slot")) int("favorite_slot") else -2
        entity.favoriteName = str("favorite_name")
        entity.pages = int("pages")
    }

    /**
     * 按批遍历行：每 [IMPORT_BATCH_SIZE] 行一个独立短事务（REQUIRED 传播——无外层
     * 事务时自开自提交，有外层事务时加入外层保持原子）。SQLite 单写者下这是让写锁
     * 周期性让出的关键：不做整导入大事务（否则并发写等满 busy_timeout 后
     * SQLITE_BUSY 500）。无事务管理器（单元测试直构，null）时退化为普通循环。
     */
    private fun <T> forEachRow(rows: List<T>, block: (T) -> Unit) {
        val tm = transactionManager
        if (tm == null) {
            rows.forEach(block)
            return
        }
        val template = TransactionTemplate(tm)
        rows.chunked(IMPORT_BATCH_SIZE).forEach { chunk ->
            template.executeWithoutResult { chunk.forEach(block) }
        }
    }

    private companion object {
        val SITE_DOMAINS = setOf("e-hentai.org", "exhentai.org", "ehgt.org", "forums.e-hentai.org")

        /** 粘贴 cookie 导入的扇出域（app CookieSignInScene.storeCookie 先例）。 */
        val PASTE_FANOUT_DOMAINS = listOf("e-hentai.org", "exhentai.org", "forums.e-hentai.org")

        /** 解析粘贴 cookie 文本时忽略的 Set-Cookie 属性名（小写比较）。 */
        val COOKIE_ATTRIBUTE_NAMES = setOf(
            "expires", "max-age", "path", "domain", "secure", "httponly", "samesite", "partitioned",
        )
        val GALLERY_TAG_NAMESPACES = listOf(
            "rows", "artist", "cosplayer", "character", "female", "group",
            "language", "male", "misc", "mixed", "other", "parody", "reclass",
        )
        // 可导入的固定源表集合（对应 existingTables 的派发键）。仅这些表名允许
        // 作为 SQL 标识符插值；上传库中的其余表（含伪造表名）一律跳过。
        val IMPORTABLE_TABLE_KEYS = setOf(
            "DOWNLOAD_LABELS", "DOWNLOADS", "DOWNLOAD_DIRNAME", "HISTORY",
            "BOOKMARKS", "LOCAL_FAVORITES", "FILTER", "QUICK_SEARCH",
            "BLACK_LIST", "GALLERY_TAGS",
        )

        /** 单批导入行数：每批一个短事务，写锁毫秒级让出（见类注释「写锁策略」）。 */
        const val IMPORT_BATCH_SIZE = 500

        fun isImportableTable(table: String): Boolean = table.uppercase() in IMPORTABLE_TABLE_KEYS

        /** 同步入口（importEhViewer）用的进度 no-op。 */
        private val NOOP_HANDLE = object : JobService.JobHandle {
            override val job = Job("noop-import-job", JobType.IMPORT)
            override fun progress(stage: String, processed: Long, total: Long) = Unit
            override fun stage(stage: String) = Unit
        }
    }
}
