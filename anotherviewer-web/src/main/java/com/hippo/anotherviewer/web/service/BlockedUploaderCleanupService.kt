package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.FilterRepository
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.TreeMap

/**
 * 拉黑上传者后的「已下载作品」清理检查。
 *
 * 用户拉黑某上传者时，这个上传者此前可能已经有一批作品下了下来——拉黑只挡住
 * 后续的自动下载，磁盘上那些还留着。这个服务把「当前活跃的上传者拉黑」和
 * 「当前下载行」交叉比对，给出可清理清单，等用户确认后再处置。
 *
 * ## 为什么按需计算，不订阅「拉黑事件」
 *
 * 清理清单完全由**当前状态**推导（拉黑集合 × 下载行），不需要知道「哪一次拉黑
 * 是新的」。这样两个入口天然都覆盖：
 *
 * - WebUI 拉黑（`BlockFilterService.add`）不发布任何事件；
 * - 手机端拉黑走同步，每次全量推送都会因 LWW 命中让 `counts["filters"] > 0`，
 *   无法用来区分「新增了拉黑」。
 *
 * 按需查询同时绕开了这两个问题，代价只是每次调用扫一遍活跃下载行。
 *
 * ## 匹配口径
 *
 * 上传者拉黑在 [com.hippo.anotherviewer.client.SiteFilter] 里是**精确且忽略大小写**
 * 比较（`uploader.equalsIgnoreCase(rule.text)`）。这里必须保持一致，否则会出现
 * 「已经拉黑了，清单里却还留着」或者反过来误伤相似 ID 的上传者。
 *
 * `uploader` 为空的行不参与：没有归属信息就无法判断它是否属于被拉黑者。
 */
@Service
class BlockedUploaderCleanupService(
    private val filterRepository: FilterRepository,
    private val downloadRepository: DownloadInfoRepository,
    /**
     * 处置动作（默认走 [DownloadService] 的既有实现）。
     *
     * 抽成两个函数而非直接依赖具体类，是为了单测能注入记录器：`DownloadService`
     * 的构造依赖很重（配置、调度器、事件总线），为验证「哪些行走了 cancel」而
     * 搭一整套容器不划算。
     */
    private val cancelAction: (Long) -> Boolean,
    private val deleteAction: (Long) -> Boolean,
    /** 基线水位读写（只处理该时刻之后新增的下载）；单测注入内存替身。 */
    private val baselineStore: CleanupBaselineStore,
) {

    /** Spring 用这个构造：把处置动作绑到 [DownloadService] 的真实实现上。 */
    @org.springframework.beans.factory.annotation.Autowired
    constructor(
        filterRepository: FilterRepository,
        downloadRepository: DownloadInfoRepository,
        downloadService: DownloadService,
        serverConfigService: ServerConfigService,
    ) : this(
        filterRepository,
        downloadRepository,
        downloadService::cancelDownload,
        downloadService::deleteDownload,
        ServerConfigBaselineStore(serverConfigService),
    )

    private val logger = LoggerFactory.getLogger(BlockedUploaderCleanupService::class.java)

    /**
     * 首次启用时钉下基线：**只处理此刻之后新增的下载**。
     *
     * 为什么需要：功能上线前用户已经下过一大批作品（实测 801 个 / 24 GB），那些
     * 是「拉黑前就存在」的历史数据，用户并没有要求回溯清理。没有基线的话，第一次
     * 打开下载页就会被一个 801 条的历史清单糊脸。
     *
     * 基线一旦写入就不再改动——它表达的是「这套机制从何时开始负责」。
     */
    @PostConstruct
    fun initializeBaseline() {
        runCatching {
            if (baselineStore.read() <= 0L) {
                val now = System.currentTimeMillis()
                baselineStore.write(now)
                logger.info("Blocked-uploader cleanup baseline set to {} (only newer downloads apply)", now)
            }
        }.onFailure {
            logger.warn("Failed to initialize cleanup baseline (will retry on next start): {}", it.message)
        }
    }

    /**
     * 待清理清单，按上传者分组。
     *
     * 只返回**确实有命中**的分组；没有命中的拉黑不出现在结果里（前端据此决定
     * 是否弹窗/显示横幅）。
     */
    fun pendingCleanups(): List<BlockedUploaderGroup> {
        val blockedUploaders = activeBlockedUploaders()
        if (blockedUploaders.isEmpty()) return emptyList()

        // 下载行量级约万级，内存过滤比给一次性功能加索引更划算，也更不容易
        // 与既有查询产生计划漂移。
        val rows = downloadRepository.findAllByDeletedFalseOrderById()
        if (rows.isEmpty()) return emptyList()

        // 用大小写不敏感比较器建桶，语义与 `SiteFilter.filterUploader` 的
        // `equalsIgnoreCase` 逐字一致（lowercase() 在 İ/ß 这类字符上并不等价）。
        val displayByKey = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        blockedUploaders.forEach { displayByKey[it] = it }

        val grouped = TreeMap<String, MutableList<DownloadInfoEntity>>(String.CASE_INSENSITIVE_ORDER)
        val baseline = baselineStore.read()
        for (row in rows) {
            val uploader = row.uploader
            if (uploader.isNullOrBlank()) continue
            if (!displayByKey.containsKey(uploader)) continue
            // 只碰基线之后新增的行：之前的历史数据不归这套机制管。
            if (row.time < baseline) continue
            // 只收**本次真会处置**的行：state 0（空闲/暂停）既不会取消也不会删除，
            // 把它算进 total 会让横幅永远清不掉（点「全部处理」返回 0 项，清单原样回来）。
            if (!isActionable(row)) continue
            grouped.getOrPut(uploader) { mutableListOf() }.add(row)
        }

        return grouped.entries
            .take(MAX_GROUPS)
            .map { (uploader, matched) -> toGroup(displayByKey[uploader] ?: uploader, matched) }
    }

    /**
     * 该行是否会被 [apply] 处置。
     *
     * 排除两类：
     * - `state 0`：空闲/用户主动暂停——不占带宽，也没有「放弃」的意思；
     * - `state 4 + error "Cancelled"`：**被本功能取消过**的行。取消后它变成
     *   state=4（与失败同值），如果不排除，下一次检查会把它当「已完成」提议删除，
     *   等于把用户刚刚拒绝的删除又做一遍——文件会被移进回收站。
     */
    private fun isActionable(row: DownloadInfoEntity): Boolean = when (row.state) {
        STATE_WAITING, STATE_DOWNLOADING -> true
        STATE_FINISHED -> true
        STATE_FAILED -> row.error != DownloadService.ERROR_CANCELLED
        else -> false
    }

    /**
     * 执行清理。
     *
     * 空闲（state 0，用户主动暂停的）**不动**——它不占带宽，也没有「放弃」的
     * 意思，静默删掉属于越权。
     *
     * - [downloadIds] 非空：**只处理这些下载行**（管理页勾选后提交的就是这个）。
     *   每一行仍会重新校验一次（基线之后、仍可处置、所属上传者确实被拉黑），
     *   避免页面停留期间状态变化导致误删。
     * - [uploaders] 非空：处理这些上传者名下的全部可处置行（忽略大小写）。
     * - 两者都为空：处理全部命中的上传者——破坏性默认值，仅用于显式「全部处理」。
     *
     * 处置一律复用 [DownloadService] 的既有方法，不在这里另写状态机：回收站移交、
     * 墓碑传播、进度落库都由那边负责。
     */
    fun apply(
        uploaders: List<String>? = null,
        downloadIds: List<Long>? = null,
    ): CleanupResult {
        val blockedUploaders = activeBlockedUploaders()
        if (blockedUploaders.isEmpty()) return CleanupResult()

        val baseline = baselineStore.read()
        val allRows = downloadRepository.findAllByDeletedFalseOrderById()

        val requested = uploaders?.filter { it.isNotBlank() }
        val idFilter = downloadIds?.takeIf { it.isNotEmpty() }?.toSet()

        val targets = allRows.filter { row ->
            val uploader = row.uploader
            when {
                // 按 ID 处置：只认页面上勾选的那几行，且必须仍然合法。
                idFilter != null -> {
                    row.id in idFilter &&
                        !uploader.isNullOrBlank() &&
                        blockedUploaders.any { it.equals(uploader, ignoreCase = true) } &&
                        row.time >= baseline &&
                        isActionable(row)
                }
                else -> {
                    val byUploader = !uploader.isNullOrBlank() && (
                        requested.isNullOrEmpty() ||
                            requested.any { it.equals(uploader, ignoreCase = true) }
                        )
                    byUploader &&
                        blockedUploaders.any { it.equals(uploader, ignoreCase = true) } &&
                        row.time >= baseline &&
                        isActionable(row)
                }
            }
        }
        if (targets.isEmpty()) return CleanupResult()

        var cancelled = 0
        var deleted = 0

        for (row in targets) {
            try {
                when (row.state) {
                    STATE_WAITING, STATE_DOWNLOADING -> {
                        if (cancelAction(row.id)) cancelled++
                    }
                    // 只有已完成或「真失败」才删除；被取消的行在 isActionable 里
                    // 已排除，不会走到这里。
                    else -> {
                        if (deleteAction(row.id)) deleted++
                    }
                }
            } catch (e: Exception) {
                // 单行失败不影响其余：这是批量体验功能，部分成功也有价值。
                logger.warn(
                    "Blocked-uploader cleanup failed for download id={} (uploader={}): {}",
                    row.id, row.uploader, e.message,
                )
            }
        }

        logger.info(
            "Blocked-uploader cleanup applied: ids={}, cancelled={}, deleted={}",
            targets.size, cancelled, deleted,
        )
        return CleanupResult(
            cancelled = cancelled,
            deleted = deleted,
            uploaders = targets.mapNotNull { it.uploader }.distinct().size,
        )
    }

    /** 当前生效的上传者拉黑（墓碑与停用行不算，与 Android 匹配时检查 `enable` 等价）。 */
    private fun activeBlockedUploaders(): List<String> =
        filterRepository.findAll()
            .filter { !it.deleted && it.enabled && it.type == MODE_UPLOADER }
            .map { it.text.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /**
     * 组装单个分组。
     *
     * 入参 [rows] 已经过 [isActionable] 过滤，因此 `total` 就是「点全部处理会被
     * 处置的条数」，与 [apply] 实际动到的行数严格一致——这是横幅能清掉的前提。
     *
     * `downloads` 明细最多 [MAX_ROWS_PER_GROUP] 条（响应体保护，取最新的一批），
     * 但计数始终按全量统计。`apply` 也不依赖这份明细（它自己重新取全量）。
     */
    private fun toGroup(uploader: String, rows: List<DownloadInfoEntity>): BlockedUploaderGroup {
        // 明细取最新的一批（id 倒序），预览更像用户预期；计数不受影响。
        val refs = rows.asReversed().take(MAX_ROWS_PER_GROUP).map {
            BlockedDownloadRef(
                id = it.id,
                gid = it.gid,
                title = it.title,
                state = it.state,
                time = it.time,
                done = it.done,
                total = it.total,
            )
        }
        return BlockedUploaderGroup(
            uploader = uploader,
            downloads = refs,
            total = rows.size,
            downloading = rows.count { it.state == STATE_WAITING || it.state == STATE_DOWNLOADING },
            finished = rows.count { it.state == STATE_FINISHED || it.state == STATE_FAILED },
        )
    }

    companion object {
        /** 与 `DownloadInfoEntity.state` / Android `DownloadInfo.STATE_*` 同值。 */
        const val STATE_WAITING = 1
        const val STATE_DOWNLOADING = 2
        const val STATE_FINISHED = 3
        const val STATE_FAILED = 4

        /** 与 `SiteFilter.MODE_UPLOADER` 同值。 */
        const val MODE_UPLOADER = 1

        /** 单次响应最多返回的分组数（拉黑大手上传者时避免打爆响应体）。 */
        const val MAX_GROUPS = 200

        /**
         * 每组最多返回的明细条数；计数仍按全量统计。
         *
         * 这个值直接决定管理页能展示并勾选多少条：超出的条目在页面上不可见，也就
         * 无法被选中处置。用户明确要求「按条目操作而不是按名字」，所以给足空间
         * （单页 500 条），总条数另有 [BlockedDownloadRef] 的分页口径兜底。
         */
        const val MAX_ROWS_PER_GROUP = 500
    }
}

/** 一个被拉黑上传者名下的下载行。 */
data class BlockedUploaderGroup(
    val uploader: String,
    /** 明细（可能被截断到 [BlockedUploaderCleanupService.MAX_ROWS_PER_GROUP] 条）。 */
    val downloads: List<BlockedDownloadRef>,
    /** 命中总条数（**全量**，不受明细截断影响）。 */
    val total: Int,
    val downloading: Int,
    val finished: Int,
)

/** 清理清单里的单条下载引用（只带 UI 展示需要的字段）。 */
data class BlockedDownloadRef(
    val id: Long,
    val gid: Long,
    val title: String?,
    val state: Int,
    /** 加入下载列表的时刻（epoch 毫秒），页面上用来排序与展示。 */
    val time: Long = 0,
    /** 已完成页数 / 总页数，让用户判断这条是否值得保留。 */
    val done: Int = 0,
    val total: Int = 0,
)

/** 一次清理的处置结果。 */
data class CleanupResult(
    val cancelled: Int = 0,
    val deleted: Int = 0,
    val uploaders: Int = 0,
) {
    val total: Int get() = cancelled + deleted
}

/**
 * 清理机制的启用基线水位（epoch 毫秒）。
 *
 * 抽成接口是为了单测能注入内存替身：被测行为是「基线之前的行不参与」，用真实的
 * `ServerConfigService` 就得在测试里搭一套仓储。
 */
interface CleanupBaselineStore {
    /** 基线时刻；0 表示尚未初始化。 */
    fun read(): Long

    fun write(timestamp: Long)
}

/** 默认实现：存 serverConfig（随备份导出，重启不丢）。 */
class ServerConfigBaselineStore(
    private val config: ServerConfigService,
) : CleanupBaselineStore {

    override fun read(): Long = config.getLong(KEY, 0L)

    override fun write(timestamp: Long) = config.set(KEY, timestamp.toString())

    companion object {
        const val KEY = "download.blocked_cleanup_baseline"
    }
}
