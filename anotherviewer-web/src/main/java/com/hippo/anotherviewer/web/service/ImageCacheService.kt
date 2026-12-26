package com.hippo.anotherviewer.web.service

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.RemovalCause
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.CacheStatsResponse
import com.hippo.anotherviewer.web.util.ThumbnailScaler
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** 全量清缓存结果：removed = 实际删除文件数，total = 清前磁盘文件数。 */
data class CacheClearOutcome(
    val removed: Long,
    val total: Long,
)

/**
 * Two-tier image cache: Caffeine (hot memory) + disk (persistent).
 *
 * Lookup flow:  memory → disk → miss (null)
 * Write flow:   write-through to both tiers
 *
 * Disk layout:
 *   {cachePath}/{galleryId}/{page}.{ext}   — gallery/page entries
 *   {cachePath}/enhanced/{galleryId}/{page}.{ext} — 处理管线直写派生
 *   {cachePath}/_url/{sha256}              — URL-keyed 条目（活路径：全部
 *     /proxy 流量经 urlKey=sha256 走它）
 *   {cachePath}/_thumb/{sha256}            — 缩略图（w=）产物专用命名空间：
 *     结构性豁免磁盘逐出（见 [cacheThumbnail]）
 */
@Service
class ImageCacheService(
    private val config: SiteCoreConfigProperties,
    /**
     * Wave 3a：内存池热配置键（cache.memory_pool_mb）来源。生产由 Spring 注入单例
     * （ServerConfigService 不反向依赖本服务，无环）；null（测试旧式构造形态）时
     * 回退为直读 yml cache-memory-mb，见 [resolveEffectiveMemoryCapBytes]。
     */
    private val serverConfig: ServerConfigService? = null,
) {
    private val logger = LoggerFactory.getLogger(ImageCacheService::class.java)

    companion object {
        private const val DEFAULT_MAX_MEMORY_ENTRIES = 200L
        /** 历史遗留（Wave 3a）：内存层上限现由 server_config 热键 cache.memory_pool_mb + 堆约束决定
         *  （见 [resolveEffectiveMemoryCapBytes]），本常量不再被引用；yml cache-memory-mb 同样仅为遗留回退。 */
        private const val DEFAULT_MAX_MEMORY_MB = 64L
        private const val URL_DIR = "_url"

        /**
         * 缩略图（w=）产物专用命名空间：结构性豁免磁盘逐出——写入序队列入队/
         * 重建、深度驱逐扫描与队列驱逐删除点全部跳过本目录（用户原则：元数据
         * 与缩略图需长期持久存储，不得逐出后按需回源重抓）。唯一例外是
         * [clearCache]（管理员全清 = total reset）。
         */
        private const val THUMB_DIR = "_thumb"

        /**
         * P-S9：写入序候选队列软上限。队列是纯内存结构，条目仅在驱逐弹出或
         * 全量重建时移除；上限防止长期运行高频写入/覆写下内存无界增长
         * （5 万条 File 引用 ≈ 数 MB 量级封顶）。
         *
         * P1-fix：上限不再意味着老文件「永久失去驱逐资格」——旧规格把超出窗口
         * 的文件交由漂移对账兜底，而对账绝不删文件（P1-1），生产 10 万文件/35G
         * 规模下最老 ~5 万条永不可驱逐（cache.size_mb 超限 3.5× 的根因）。
         * 现改为：队列耗尽仍超限时先对账校准计数至磁盘真相，再由深度驱逐
         * （[evictOldestFromScan]）从全量扫描清单按 mtime 升序淘汰最旧直至达标。
         */
        private const val DEFAULT_MAX_WRITE_QUEUE_ENTRIES = 50_000L

        /** P-S9：全量对账频控默认间隔（60s 内最多一次）。 */
        private const val DEFAULT_RECONCILE_MIN_INTERVAL_MS = 60_000L

        /**
         * NEW-3：真异常漂移阈值。对账时计数器与磁盘真相的字节差：|差| > 阈值
         * → 真异常（计数 bug 领地：evictPage 先减后删不验成功、evict/覆写
         * TOCTOU、生产 GB 级漂移）→ WARN；阈值内 → 常规校准（含正常队列耗尽
         * 路径——50k+ 文件规模下属正常）→ INFO。256MB 远大于良性竞态（扫描
         * 期间并发写入增量，KB~MB 级），远小于真异常。internal：供测试构造
         * 边界场景引用。
         */
        internal const val DRIFT_WARN_THRESHOLD_BYTES = 256L * 1024 * 1024
    }

    private val maxMemoryEntries: Long get() = DEFAULT_MAX_MEMORY_ENTRIES

    /**
     * 内存层字节上限（Metrics/仪表盘与淘汰共用）。
     * Wave 3a：改为「有效上限」——server_config 热键 cache.memory_pool_mb（钳制到 MIN/MAX）
     * 与 JVM 堆约束 min(配置值, 最大堆/2) 取小，解析顺序见 [resolveEffectiveMemoryCapBytes]。
     */
    val maxMemoryBytes: Long get() = resolveEffectiveMemoryCapBytes()
    private val maxDiskBytes: Long get() = config.download.cacheSizeMb * 1024L * 1024L
    private val cacheDir: File get() = File(config.download.cachePath)

    // ── Wave 3a：内存池热配置（有效上限解析 + 内存层热重建） ──────────────

    /**
     * 测试 seam（Wave 3a，包内验收专用）：堆约束计算使用的 JVM 最大堆字节覆盖；
     * null = 使用真实 Runtime 值。
     */
    @Volatile
    internal var heapMaxBytesOverride: Long? = null

    /** 堆约束已 WARN 过的配置 MB 值：同一配置值只 WARN 一次（内存层访问高频，不得刷屏）。 */
    @Volatile
    private var heapClampWarnedConfiguredMb: Long? = null

    /** 内存层热重建锁：串行化「上限变化 → Caffeine 实例重建」（锁内双重检查防并发重建）。 */
    private val memoryResizeLock = Any()

    /** 当前内存层实例构建时的有效上限（bytes）——热重建比较基线，同时是包内验收 seam（[builtMemoryCapBytes]）。 */
    @Volatile
    private var memoryCacheBuiltCapBytes: Long = -1L

    /** 当前内存层 Caffeine 实例：以初始有效上限构建；热配置变化后经 [resizeMemoryCacheIfNeeded] 重建。 */
    @Volatile
    private var memoryCacheInstance: Cache<String, ByteArray> = buildMemoryCache(
        // .also 先落基线再建实例：构建上限与实例必须同源同次解析。
        resolveEffectiveMemoryCapBytes().also { memoryCacheBuiltCapBytes = it }
    )

    /** 测试 seam（Wave 3a，包内验收专用）：当前内存层实例实际构建时的有效上限。 */
    internal fun builtMemoryCapBytes(): Long = memoryCacheBuiltCapBytes

    /** Hot memory tier — Caffeine with stats recording for hit/miss tracking.
     *
     * MASTER-2026-08-22 P4：按字节加权淘汰（此前仅按条目数 200 淘汰，单张巨图
     * 常驻堆、memorySizeBytes 只统计不设限）。注意 Caffeine 不允许 maximumSize
     * 与 maximumWeight 并存，字节上限即唯一硬界。
     *
     * Wave 3a 热重建：Caffeine 的 maximumWeight 构建后不可变，有效上限因热配置变化时
     * 在下次内存层访问重建实例（[resizeMemoryCacheIfNeeded]）——内存层 best-effort，
     * 旧条目直接丢弃。 */
    private val memoryCache: Cache<String, ByteArray>
        get() {
            resizeMemoryCacheIfNeeded()
            return memoryCacheInstance
        }

    /**
     * 有效上限解析纯函数（Wave 3a，可单测）：min(配置 MB → 字节, 最大堆字节 / 2)。
     * 内存层不得吃掉超过一半堆，另一半留给业务对象与 GC 余量。
     */
    internal fun computeEffectiveMemoryCapBytes(configuredMb: Long, heapMaxBytes: Long): Long =
        minOf(configuredMb * 1024L * 1024L, heapMaxBytes / 2)

    /**
     * Wave 3a：有效内存池上限（bytes）解析，优先级：
     * 1. server_config 热键 [ServerConfigService.KEY_CACHE_MEMORY_POOL_MB]（钳制到 MIN/MAX）——单一事实来源；
     * 2. 堆约束 min(配置值, 最大堆/2)——约束生效时按配置值变化 WARN 一次（不刷屏）。
     *
     * 遗留回退（serverConfig 未注入 = 测试旧式构造形态）：直读 yml cache-memory-mb，
     * 不钳制、不 WARN——保持历史行为。
     */
    internal fun resolveEffectiveMemoryCapBytes(): Long {
        val sc = serverConfig
            ?: return config.download.cacheMemoryMb * 1024L * 1024L
        val configuredMb = sc.getLong(
            ServerConfigService.KEY_CACHE_MEMORY_POOL_MB,
            ServerConfigService.DEFAULT_CACHE_MEMORY_POOL_MB,
        ).coerceIn(
            ServerConfigService.CACHE_MEMORY_POOL_MB_MIN,
            ServerConfigService.CACHE_MEMORY_POOL_MB_MAX,
        )
        val heapMaxBytes = heapMaxBytesOverride ?: Runtime.getRuntime().maxMemory()
        val effective = computeEffectiveMemoryCapBytes(configuredMb, heapMaxBytes)
        if (effective < configuredMb * 1024L * 1024L) {
            // 堆约束生效：同一配置值只 WARN 一次，不刷屏。
            if (heapClampWarnedConfiguredMb != configuredMb) {
                heapClampWarnedConfiguredMb = configuredMb
                logger.warn(
                    "图片内存池上限 {}MB 超过堆约束（最大堆 {}MB，取其半），有效上限钳制为 {}MB；" +
                        "如需提高有效上限请先调整 JVM -Xmx 再改配置",
                    configuredMb, heapMaxBytes / (1024 * 1024), effective / (1024 * 1024),
                )
            }
        } else {
            // 约束未生效：复位水位，未来变化再生效时可再次 WARN。
            heapClampWarnedConfiguredMb = null
        }
        return effective
    }

    /**
     * Wave 3a：热重建检查——有效上限与当前实例构建上限不一致时按新上限重建
     * （下次内存层访问即生效，无需重启）。锁内双重检查防并发重建。
     */
    private fun resizeMemoryCacheIfNeeded() {
        val effectiveCap = resolveEffectiveMemoryCapBytes()
        if (effectiveCap == memoryCacheBuiltCapBytes) return
        synchronized(memoryResizeLock) {
            if (effectiveCap != memoryCacheBuiltCapBytes) {
                rebuildMemoryCache(effectiveCap)
            }
        }
    }

    /**
     * Wave 3a：按新有效上限重建内存层。旧实例直接弃用（不调 invalidateAll）：
     * 其 removalListener 是异步的，失效化会对同一批条目二次扣减；改为在此一次性
     * 扣掉旧实例当前存活字节，保持 [memorySizeBytes] 与新上限口径一致。
     * best-effort 记账：扣减与监听器回调间存在微秒级窗口，gauge 容忍（同 P4 口径）。
     */
    private fun rebuildMemoryCache(effectiveCap: Long) {
        val old = memoryCacheInstance
        val droppedBytes = old.asMap().values.sumOf { it.size.toLong() }
        memorySizeBytes.addAndGet(-droppedBytes)
        memoryCacheInstance = buildMemoryCache(effectiveCap)
        memoryCacheBuiltCapBytes = effectiveCap
        logger.info("内存层缓存热重建：有效上限 {}MB（无需重启，旧条目已丢弃）", effectiveCap / (1024 * 1024))
    }

    /** 按给定字节上限构建内存层 Caffeine 实例（字节加权淘汰 + stats + 移除记账）。 */
    private fun buildMemoryCache(capBytes: Long): Cache<String, ByteArray> = Caffeine.newBuilder()
        .maximumWeight(capBytes)
        .weigher { _: String, value: ByteArray -> value.size.coerceAtLeast(1) }
        .recordStats()
        .removalListener<String, ByteArray> { _, value: ByteArray?, _: RemovalCause ->
            if (value != null) memorySizeBytes.addAndGet(-value.size.toLong())
        }
        .build()

    /** Running total of bytes on disk, seeded at startup by [init]. */
    private val diskSizeBytes = AtomicLong(0)

    /**
     * Running count of files on disk, seeded at startup by [init] and
     * maintained by every disk write/delete path — [getDiskEntryCount] reads
     * this counter instead of scanning the whole tree (G4: metrics from
     * 150-200ms back to ms-level).
     */
    private val diskEntryCount = AtomicLong(0)

    /** Running total of byte sizes of values currently held in the memory cache. */
    private val memorySizeBytes = AtomicLong(0)

    // ── P-S9 逐出计数化：写入序候选队列 + 漂移对账 ──────────────

    /**
     * 磁盘写入序候选队列：每次落盘入队尾，[evictDiskIfNeeded] 超限时从队头
     * 弹出驱逐——以写入序近似 LRU。条目对应文件已不存在（evictPage / 覆写
     * 残留旧位置 / 外部删除）时跳过并丢弃。内存受 [maxWriteQueueEntries] 软上限
     * （超窗文件由深度驱逐 [evictOldestFromScan] 兜底，不再永久失去资格）。
     */
    private val writeOrderQueue = ConcurrentLinkedDeque<File>()

    /** 队列近似长度：ConcurrentLinkedDeque.size 为 O(n)，用计数器做软上限判断。 */
    private val writeQueueApproxSize = AtomicLong(0)

    /** 上次全量对账时刻（System.nanoTime 口径；频控 + CAS 单飞；0 = 从未对账，首次允许立即对账）。 */
    private val lastReconcileAtNanos = AtomicLong(0L)

    /**
     * 对账最小间隔（毫秒）；生产保持默认 60s，包内测试可调小验证窗口、调大禁用
     * 对账。窗口比较在 [System.nanoTime] 单调钟域内进行（红队 P2-6：免疫系统
     * 墙钟回拨——旧实现用 currentTimeMillis，回拨会把窗口拉长到回拨时长）。
     */
    @Volatile
    internal var reconcileMinIntervalMs: Long = DEFAULT_RECONCILE_MIN_INTERVAL_MS

    /**
     * P1-fix 测试 seam（包内验收专用）：写入序队列窗口上限。生产默认 5 万；
     * 测试可调小以模拟「老文件失去队列资格」的生产形态（重建仅保留最新 N 条，
     * 更旧文件只能经深度驱逐回收）。
     */
    @Volatile
    internal var maxWriteQueueEntries: Long = DEFAULT_MAX_WRITE_QUEUE_ENTRIES

    // ── P-S9 测试 seam（internal 仅供包内验收断言） ─────────────

    /** collectFiles 全树扫描次数：验收"常规超限驱逐零全树扫描"的可观测证据。 */
    internal val fullScanCount = AtomicLong(0)

    /** 全量对账执行次数：验收"漂移对账触发且频控窗口内仅一次"。 */
    internal val reconcileCount = AtomicLong(0)

    /** P-S9 测试 seam：人为抬高磁盘字节计数制造漂移，验证对账路径。 */
    internal fun debugInflateDiskSizeBytes(delta: Long) {
        diskSizeBytes.addAndGet(delta)
    }

    // ── lifecycle ──────────────────────────────────────────────

    @PostConstruct
    fun init() {
        cacheDir.mkdirs()
        val files = collectFiles(cacheDir)
        diskSizeBytes.set(files.sumOf { it.length() })
        diskEntryCount.set(files.size.toLong())
        // P-S9：启动全量清点时按 lastModified 升序重建写入序候选队列。
        rebuildWriteOrderQueue(files)
        logger.info(
            "ImageCacheService initialised: cacheDir={}, files={}, diskSize={}MB, maxDisk={}MB, maxMemEntries={}",
            cacheDir.absolutePath,
            diskEntryCount.get(),
            diskSizeBytes.get() / (1024 * 1024),
            maxDiskBytes / (1024 * 1024),
            maxMemoryEntries,
        )
    }

    // ── URL-keyed API (backward-compatible) ────────────────────

    fun getCachedImage(url: String): ByteArray? {
        val key = urlKey(url)
        return getFromMemory(key) ?: getFromDisk(urlDiskPath(key))?.also { promoteToMemory(key, it) }
    }

    fun cacheImage(url: String, data: ByteArray) {
        val key = urlKey(url)
        putToMemory(key, data)
        putToDisk(urlDiskPath(key), data)
    }

    fun getOrFetch(url: String): ByteArray? = getCachedImage(url)

    // ── thumbnail API（dedicated `_thumb/` namespace）──────────

    /**
     * 缩略图产物读取：专用 `_thumb/` 命名空间 → 旧版 `_url/` 兼容回退。
     *
     * 键派生与旧路径完全一致（`thumb:w{n}:{url}` 的 [urlKey]），故旧版落在
     * `_url/` 下的缩略图仍按同一哈希可寻址。读序：
     * 1. 内存层（key = urlKey(thumbKey)，与旧实现同口径）；
     * 2. `{cachePath}/_thumb/{hash}` —— 新命名空间命中，直接服务；
     * 3. `{cachePath}/_url/{hash}` —— 旧缩略图兼容命中（namespace 拆分前的
     *    存量产物）：**原样服务、绝不改写或迁移**——它们仍受常规 `_url/`
     *    逐出约束，直至同宽度请求重新回源并把产物重灌进 `_thumb/`。
     *
     * 内存层语义不变：缩略图的内存逐出照常允许（内存层不在本次改动范围）；
     * 豁免的是磁盘持久化——`_thumb/` 产物永不被磁盘逐出。
     */
    fun getCachedThumbnail(url: String, width: Int): ByteArray? {
        val key = urlKey(ThumbnailScaler.thumbnailCacheKey(url, width))
        getFromMemory(key)?.let { return it }
        getFromDisk(thumbDiskPath(key))?.let {
            promoteToMemory(key, it)
            return it
        }
        // Legacy compatibility: pre-split thumbnails live under `_url/` with the
        // identical hash. Serve without migrating (see KDoc for the rationale).
        return getFromDisk(urlDiskPath(key))?.also { promoteToMemory(key, it) }
    }

    /**
     * 缩略图产物写入：**只**落专用 `_thumb/` 命名空间（绝不写 `_url/`）。
     * 字节格式与旧版 `cacheImage(thumbKey, ...)` 写入完全一致（raw scaled
     * bytes）；键派生同旧路径，新旧产物共享同一哈希空间。
     *
     * 计数/逐出口径：写入照走 [putToDisk]——字节/条目计入 diskSizeBytes/
     * diskEntryCount（诚实指标）并可触发 [evictDiskIfNeeded]，但产物永不成为
     * 删除候选：写入序队列（入队 + 重建）与深度驱逐扫描全部跳过 `_thumb/`。
     * 全局上限在其余命名空间耗尽后仍被 `_thumb/` 字节顶破时，沿用既有放弃
     * 语义（留待下次落盘/调度再试）——缩略图只是永不做删除候选。
     */
    fun cacheThumbnail(url: String, width: Int, data: ByteArray) {
        val key = urlKey(ThumbnailScaler.thumbnailCacheKey(url, width))
        putToMemory(key, data)
        putToDisk(thumbDiskPath(key), data)
    }

    // ── gallery/page-keyed API ─────────────────────────────────

    fun getCachedImageByKey(galleryId: Long, page: Int): ByteArray? {
        val key = pageKey(galleryId, page)
        getFromMemory(key)?.let { return it }

        val file = findPageFile(galleryId, page) ?: return null
        val data = file.readBytes()
        promoteToMemory(key, data)
        return data
    }

    fun cacheImageByKey(galleryId: Long, page: Int, data: ByteArray, extension: String) {
        val key = pageKey(galleryId, page)
        putToMemory(key, data)
        val ext = extension.removePrefix(".").ifEmpty { "jpg" }
        putToDisk(pageDiskPath(galleryId, page, ext), data)
    }

    /**
     * Locate the cached page file on disk (any extension) so callers can serve
     * it with the correct Content-Type. Returns null when not cached on disk.
     */
    fun findCachedPageFile(galleryId: Long, page: Int): File? = findPageFile(galleryId, page)

    // ── Wave 3b: 阅读页内存池（keyed，memory-only）──────────────────────

    /**
     * 以 (gid, page) 预热阅读页内存池——设计上只进内存：Wave 3b 起阅读路径
     * 不再创建 keyed 磁盘页缓存（{cachePath}/{gid}/{page}.{ext}），阅读页字节
     * 驻留按字节加权的 LRU 池（上限 = [maxMemoryBytes]，经 cache.memory_pool_mb
     * 热配置）。条目在压力下自然汰换、不跨重启持久；热重建按设计丢弃全部条目
     * ——调用方必须把这里的 miss 当作「回上游再取」，绝不是「永久丢失」。
     */
    fun cachePageBytesInMemory(galleryId: Long, page: Int, data: ByteArray) {
        putToMemory(pageKey(galleryId, page), data)
    }

    /**
     * (gid, page) 的内存池专属读取：无磁盘兜底、无提升（promotion）。
     *
     * 存量 keyed 磁盘页仍经 [findCachedPageFile] 只读兜底服务（命中即服务、
     * 不回填、不新增删除授权）。本读取器供下载物化路径（内存 → 下载池）取
     * 阅读页已预热的字节，全程不产生任何新的磁盘页缓存写入。
     */
    fun getCachedPageBytesInMemory(galleryId: Long, page: Int): ByteArray? =
        getFromMemory(pageKey(galleryId, page))

    /**
     * Locate an AI-enhanced page file under `{cachePath}/enhanced/{galleryId}/{page}.*`
     * produced by the processing pipeline. Returns null when no enhanced
     * version exists for the page.
     */
    fun getEnhancedImage(galleryId: Long, page: Int): File? {
        val dir = File(cacheDir, "enhanced/$galleryId")
        if (!dir.isDirectory) return null
        return dir.listFiles()
            ?.firstOrNull { it.isFile && it.nameWithoutExtension == page.toString() }
    }

    // ── gallery management ─────────────────────────────────────

    /**
     * Delete all cached images (memory + disk) for [galleryId].
     *
     * Never touches `_thumb/`: thumbnail keys are URL-keyed, not
     * gallery-attributable (no gid → thumbnail mapping exists to delete by);
     * legacy `_url/` thumbnails are untouched as well — this method only
     * deletes the `{gid}/` subtree.
     *
     * @return true if any data was removed.
     */
    fun clearGalleryCache(galleryId: Long): Boolean {
        var removed = false

        // Remove memory entries whose key starts with "{galleryId}:"
        val prefix = "$galleryId:"
        val keysToRemove = memoryCache.asMap().keys.filter { it.startsWith(prefix) }
        if (keysToRemove.isNotEmpty()) {
            memoryCache.invalidateAll(keysToRemove)
            removed = true
        }

        // Remove disk directory
        val dir = File(cacheDir, galleryId.toString())
        if (dir.isDirectory) {
            val files = collectFiles(dir)
            diskSizeBytes.addAndGet(-files.sumOf { it.length() })
            diskEntryCount.addAndGet(-files.size.toLong())
            dir.deleteRecursively()
            removed = true
        }

        return removed
    }

    // ── whole-cache management (backward-compatible) ───────────

    /**
     * 文件完整性 Wave 3（S7）：修复覆写后清掉**单页**的各层缓存，让阅读/下载
     * 路径立即看到 healed 后的池文件而非旧的损坏副本：
     *
     * - page-keyed 内存条目（`"{gid}:{apiPage}"`）；
     * - page-keyed 磁盘文件 `{cachePath}/{gid}/{apiPage}.*`；
     * - enhanced 派生文件 `{cachePath}/enhanced/{gid}/{apiPage}.*`；
     * - sourceUrls 对应的 URL-keyed 条目（内存 + `{cachePath}/_url/{sha256}`，
     *   下载管线 `cacheImage(url, bytes)` 留下的旧字节）。
     *
     * 边删边修正磁盘计数（与 clearGalleryCache 同款）。调用方通常在覆写后紧接
     * `cacheImage(newUrl, freshBytes)` 重灌 URL 条目。
     *
     * `_thumb/` 与旧版 `_url/` 缩略图条目均不受影响：thumb 键按 URL 派生、
     * 不可归属到 gid；[evictUrlEntry] 只哈希真实 sourceUrls（绝不是 thumb
     * 键），故本方法结构上碰不到 `_thumb/`。
     *
     * @param apiPage 阅读端点口径的 0-based 页号（pageKey 同口径）。
     * @return true if any data was removed.
     */
    fun evictPage(galleryId: Long, apiPage: Int, sourceUrls: List<String> = emptyList()): Boolean {
        var removed = false

        val key = pageKey(galleryId, apiPage)
        if (memoryCache.getIfPresent(key) != null) {
            memoryCache.invalidate(key)
            removed = true
        }

        findPageFile(galleryId, apiPage)?.let { file ->
            diskSizeBytes.addAndGet(-file.length())
            diskEntryCount.decrementAndGet()
            val deleted = file.delete()
            if (deleted) cleanupEmptyShell(file.parentFile) // 任务B：顶层 {gid}/ 壳顺带清理
            removed = deleted || removed
        }

        getEnhancedImage(galleryId, apiPage)?.let { file ->
            // P2-3：enhanced 派生文件同样在磁盘计数口径内（init 全树播种、
            // clearCache/evictDiskIfNeeded 全树清点），删除时必须同步递减，
            // 否则驱逐后计数与实际磁盘状态脱节。
            removed = deleteEnhancedDerivativeCounted(file) || removed
        }

        sourceUrls.forEach { url ->
            removed = evictUrlEntry(urlKey(url)) || removed
        }

        return removed
    }

    /**
     * 计数语义的 enhanced 派生文件删除（P2-3）：先减 diskSizeBytes/diskEntryCount，
     * 再删文件，成功后顺带清理变空的壳目录（嵌套 enhanced/{gid}/ 壳）。
     *
     * [evictPage] 的 enhanced 分支与 EnhancedRetentionService 的清理轮共用——
     * 行为与原内联实现逐字节一致（先减后删；删除失败时计数已扣，由下一轮
     * reconcileDiskState 以扫描结果为准校正，绝不删）。
     */
    internal fun deleteEnhancedDerivativeCounted(file: File): Boolean {
        diskSizeBytes.addAndGet(-file.length())
        diskEntryCount.decrementAndGet()
        val deleted = file.delete()
        if (deleted) cleanupEmptyShell(file.parentFile)
        return deleted
    }

    /** URL-keyed 单条清除（内存 + `_url/` 磁盘文件），边删边计数。 */
    private fun evictUrlEntry(key: String): Boolean {
        var removed = false
        if (memoryCache.getIfPresent(key) != null) {
            memoryCache.invalidate(key)
            removed = true
        }
        val disk = urlDiskPath(key)
        if (disk.isFile) {
            diskSizeBytes.addAndGet(-disk.length())
            diskEntryCount.decrementAndGet()
            val deleted = disk.delete()
            if (deleted) cleanupEmptyShell(disk.parentFile) // 任务B：_url/ 壳清空时顺带清理
            removed = deleted || removed
        }
        return removed
    }


    /**
     * 清空内存 + 磁盘两级缓存，边删边计数。
     *
     * 管理员全清语义 = total reset：**包括 `_thumb/`**——缩略图命名空间的
     * 结构性豁免只约束常规逐出路径，不约束管理员显式清缓存。删空后
     * `_thumb/` 空壳由下方壳清理一并移除；计数按重扫结果 SET，壳存壳亡
     * 两种结果下均与磁盘一致。
     *
     * @param handle 异步 Job 进度句柄（可选）：先 collectFiles 得 total，
     *   逐文件删除 processed++ 并上报 `progress("删除缓存文件", ...)`；
     *   同步调用（无 handle）保持原行为，仅返回计数。
     */
    fun clearCache(handle: JobService.JobHandle? = null): CacheClearOutcome {
        memoryCache.invalidateAll()
        var removed = 0L
        val files = if (cacheDir.isDirectory) collectFiles(cacheDir) else emptyList()
        val total = files.size.toLong()
        for (file in files) {
            if (file.delete()) removed++
            handle?.progress("删除缓存文件", removed, total)
        }
        // 清理删空后的目录（与旧 deleteRecursively 行为对齐）。
        cacheDir.listFiles()
            ?.filter { it.isDirectory && (it.listFiles()?.isEmpty() != false) }
            ?.forEach { it.delete() }
        // 重新归一两个运行值（删除失败的文件仍留在磁盘上）。
        val remaining = collectFiles(cacheDir)
        diskSizeBytes.set(remaining.sumOf { it.length() })
        diskEntryCount.set(remaining.size.toLong())
        // P-S9：清点后同步重建写入序队列，避免指向已删文件的陈旧条目滞留。
        rebuildWriteOrderQueue(remaining)
        return CacheClearOutcome(removed, total)
    }

    fun getCacheSize(): Int = memoryCache.asMap().size

    /** Number of files currently stored on disk (running counter, O(1)). */
    fun getDiskEntryCount(): Long = diskEntryCount.get()

    /** Total byte size of values currently held in the memory cache. */
    fun getMemorySizeBytes(): Long = memorySizeBytes.get()

    // ── stats ──────────────────────────────────────────────────

    fun getCacheStats(): CacheStatsResponse {
        val stats = memoryCache.stats()
        return CacheStatsResponse(
            diskCacheSizeBytes = diskSizeBytes.get(),
            diskCacheMaxBytes = maxDiskBytes,
            memoryCacheEntries = memoryCache.asMap().size,
            memoryCacheMaxEntries = maxMemoryEntries.toInt(),
            hitCount = stats.hitCount(),
            missCount = stats.missCount(),
            hitRate = stats.hitRate(),
        )
    }

    // ── memory helpers ─────────────────────────────────────────

    private fun getFromMemory(key: String): ByteArray? = memoryCache.getIfPresent(key)

    /**
     * MASTER-2026-08-22 P4：同步排空 Caffeine 待处理维护队列（按权重淘汰、
     * removal listener 回调均为惰性执行）。测试与需要精确 memorySizeBytes 的
     * 路径在读取前调用。
     */
    internal fun drainMaintenance() {
        memoryCache.cleanUp()
    }

    private fun promoteToMemory(key: String, data: ByteArray) {
        putToMemory(key, data)
    }

    private fun putToMemory(key: String, data: ByteArray) {
        memoryCache.put(key, data)
        memorySizeBytes.addAndGet(data.size.toLong())
    }

    // ── disk helpers ───────────────────────────────────────────

    private fun getFromDisk(file: File): ByteArray? {
        if (!file.isFile) return null
        return try {
            file.readBytes()
        } catch (e: Exception) {
            logger.warn("Failed to read disk cache file: {}", file, e)
            null
        }
    }

    private fun putToDisk(file: File, data: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            // If overwriting, subtract old size first (entry count unchanged).
            val existed = file.isFile
            if (existed) {
                diskSizeBytes.addAndGet(-file.length())
            }
            file.writeBytes(data)
            diskSizeBytes.addAndGet(data.size.toLong())
            if (!existed) {
                diskEntryCount.incrementAndGet()
            }
            // P-S9：落盘成功即入写入序队列（覆写亦重新入队到队尾；旧位置条目
            // 留待弹出时按"文件已不存在"跳过，不影响计数正确性）。
            enqueueWriteCandidate(file)
            evictDiskIfNeeded()
        } catch (e: Exception) {
            logger.warn("Failed to write disk cache file: {}", file, e)
        }
    }

    /**
     * P-S9 逐出计数化：超限时从写入序候选队列队头弹出驱逐，不再全树扫描。
     * P1-fix：队列耗尽仍超限不再「无限放弃」——对账校准证明真超限后走深度驱逐。
     *
     * 语义说明（与真实 lastModified LRU 的偏差）：
     * - 队列记录的是**写入序**（每次落盘入队尾）：以"最近写入"为新，读取命中
     *   不刷新新近度——与旧实现按 lastModified 排序的口径一致；差别在于覆写会
     *   重新入队到队尾（旧位置条目残留，弹出时按"文件已不存在"跳过），因此
     *   覆写后该文件的驱逐新近度与 lastModified 语义基本对齐。
     * - enhanced 派生文件由处理管线直写、不入队，仅在 init/对账全量扫描时进队。
     * - 队列耗尽仍超限 → 先频控全量对账 [reconcileDiskState]（P1-1：只校准计数
     *   + 重建队列，绝不删文件）；被频控挡下 → 本轮放弃，留待下次落盘再试。
     *   对账把计数校准到磁盘真相后**仍超限** → 真超限（非计数漂移）：深度驱逐
     *   [evictOldestFromScan] 从对账扫描清单按 lastModified 升序淘汰最旧直至达标
     *   ——因窗口上限而未入队的老文件（生产规模：比 5 万窗口更老）在此恢复
     *   驱逐资格。这是队列之外唯一的删除授权；对账本身依旧一个文件都不删。
     *
     * `_thumb/` 结构性豁免：缩略图产物永不作删除候选——入队/重建不入队
     * （[enqueueWriteCandidate] / [rebuildWriteOrderQueue] 过滤），队列弹出
     * 删除点与深度驱逐扫描再各挡一道。全局上限在其余命名空间耗尽后仍被
     * `_thumb/` 字节顶破时，沿用既有放弃语义（留待下次落盘/调度再试）——
     * 缩略图只是永不做删除候选。
     *
     * 并发约定：pollFirst 原子弹出（多个驱逐线程不会处理同一候选）；仅当
     * delete() 返回 true 才递减计数（重复路径条目 / 竞态下不双扣）。与旧实现
     * 一样按 best-effort 处理，微小竞态导致的字节口径漂移由对账收敛。
     */
    private fun evictDiskIfNeeded() {
        if (diskSizeBytes.get() <= maxDiskBytes) return

        var evictedFiles = 0
        var evictedBytes = 0L
        while (diskSizeBytes.get() > maxDiskBytes) {
            val candidate = pollWriteCandidate() ?: run {
                // 队列耗尽仍超限 → 频控全量对账（P1-1：只校准计数器 + 重建
                // 队列，绝不删缓存文件；空目录壳清理随对账走）。被频控挡下
                // （null）→ 本轮放弃，留待下次落盘再试。
                val scanned = reconcileDiskState() ?: return
                // 校准到磁盘真相后仍超限 → 真超限：深度驱逐从扫描清单淘汰
                // 最旧文件（队列之外的唯一删除授权）。
                evictOldestFromScan(scanned)
                return
            }
            // 条目对应的文件已被 evictPage/覆写/外部删除 → 跳过并丢弃该条目。
            if (!candidate.isFile) continue
            // Structural-exemption guard（defense in depth）：thumb 永不会入队；
            // 万一将来某代码路径漏入，此拒绝删除。
            if (isThumbFile(candidate)) continue
            val size = candidate.length()
            if (candidate.delete()) {
                diskSizeBytes.addAndGet(-size)
                diskEntryCount.decrementAndGet()
                evictedFiles++
                evictedBytes += size
                // 任务B：删文件后顺带清理空目录壳（顶层 {gid}/ 等；写路径
                // mkdirs 会重建误删的壳）。
                cleanupEmptyShell(candidate.parentFile)
            }
        }
        // P2 可观测性：驱逐删除是破坏性操作，此前全程静默（生产首清
        // 35G→11G 无任何日志行可查）。每轮实际发生删除时记一行 INFO。
        if (evictedFiles > 0) {
            logger.info(
                "ImageCache queue eviction: removed {} file(s), freed {} MB; disk {} MB / limit {} MB",
                evictedFiles,
                Math.round(evictedBytes * 10.0 / (1024 * 1024)) / 10.0,
                diskSizeBytes.get() / (1024 * 1024),
                maxDiskBytes / (1024 * 1024),
            )
        }
    }

    /**
     * P1-fix 深度驱逐：写入序队列之外**唯一**的删除授权。仅在
     * [reconcileDiskState] 成功把计数器校准到磁盘真相后仍超限才可达——此时
     * 超出的是真实磁盘占用（非计数漂移），而队列窗口上限使部分文件从未获得
     * 队列资格（生产形态：10 万文件、窗口 5 万，最老一半永不可驱逐 =
     * cache.size_mb 形同虚设的根因）。
     *
     * 从对账刚取得的全量扫描清单按 lastModified 升序（同刻按绝对路径定序）
     * 淘汰最旧，直至达标或候选耗尽。best-effort：文件已不在 / 删除失败
     * （Windows 在用句柄等）→ 跳过，计数仅在删除成功时递减（与队列驱逐同
     * 口径）。频率被对账频控天然封顶（每窗口至多一轮）；被删文件的队列条目
     * 成为陈旧条目，由既有「弹出时按文件已不存在跳过」机制消化。
     *
     * `_thumb/` 豁免：扫描清单中位于缩略图专用命名空间的文件一律跳过
     * （即使最旧且超限）——结构性豁免产物永不做删除候选。
     */
    private fun evictOldestFromScan(scanned: List<File>) {
        if (diskSizeBytes.get() <= maxDiskBytes) return
        val ordered = scanned.sortedWith(compareBy({ it.lastModified() }, { it.absolutePath }))
        var deletedFiles = 0
        var freedBytes = 0L
        for (file in ordered) {
            if (diskSizeBytes.get() <= maxDiskBytes) break
            if (!file.isFile) continue
            if (isThumbFile(file)) continue // `_thumb/` structural exemption
            val size = file.length()
            if (file.delete()) {
                diskSizeBytes.addAndGet(-size)
                diskEntryCount.decrementAndGet()
                deletedFiles++
                freedBytes += size
                cleanupEmptyShell(file.parentFile)
            }
        }
        // P2 可观测性：与队列驱逐同口径——深度驱逐每轮实际删除时记一行。
        if (deletedFiles > 0) {
            logger.info(
                "ImageCache deep eviction (over limit after reconcile): removed {} file(s), freed {} MB; disk {} MB / limit {} MB",
                deletedFiles,
                Math.round(freedBytes * 10.0 / (1024 * 1024)) / 10.0,
                diskSizeBytes.get() / (1024 * 1024),
                maxDiskBytes / (1024 * 1024),
            )
        }
    }

    /**
     * 任务B：删文件后顺带清理空目录壳。从 [dir] 起逐层上行，凡「已无任何
     * 子项」的目录即删（顶层 `{gid}/`、嵌套 `enhanced/{gid}/`、`_url/` 壳均
     * 覆盖），遇非空目录 / 列举失败 / cacheDir 永不删即停。所有写路径均先
     * mkdirs（putToDisk / 处理管线 Files.createDirectories），误删的壳会被
     * 下次写入自动重建；壳清理不再只依赖「超限+队列耗尽」触发。
     */
    private fun cleanupEmptyShell(dir: File?) {
        val rootPath = cacheDir.absolutePath
        var current: File? = dir
        while (current != null && current.absolutePath != rootPath) {
            val children = current.listFiles() ?: break // 列举失败 → 保守保留
            if (children.isNotEmpty()) break
            if (!current.delete()) break // 竞态（删除瞬间非空/被占用）→ 停止上行
            current = current.parentFile
        }
    }

    /**
     * P1-1（二期 Wave 2 红队）漂移对账：**扫描结果即真相，绝不删任何缓存文件**。
     * 全量扫描 → 直接 set 两个运行计数器 → 按 lastModified 重建写入序队列（与
     * init 同口径）。频控用 [System.nanoTime]（单调钟，免疫系统时间回拨——
     * 红队 P2-6 一并修复）；[reconcileMinIntervalMs] 窗口内最多一次，CAS 单飞
     * 保证多线程同时触发时只有一家执行。
     *
     * 历史 bug（P1-1）：旧实现 collectFiles 后 `for (file in files) file.delete()`
     * ——对账清空整个缓存目录，而计划规格从未授权删文件；且计数上漂是单向棘轮
     * （evictPage 先减计数后 delete 不验成功、evict/覆写 TOCTOU），长期运行必然
     * 周期性全清缓存 + EH 拉取风暴。修复后对账只校准计数，全部缓存文件保留，
     * 驱逐仍只走写入序队列（P1-fix 补充：对账校准证明真超限后，淘汰交由深度
     * 驱逐 [evictOldestFromScan]——那是驱逐授权，不是对账）。空目录清理保留
     * （与 clearCache 同款，只删空目录壳）。
     * 并发写入增量的归一口径与 [clearCache] 一致：以扫描时的磁盘实际为准，
     * 由此引入的微小漂移由下次对账收敛。
     *
     * `_thumb/` 计数口径：全树扫描天然计入缩略图字节/条目（诚实指标）；
     * 删空的 `_thumb/` 空壳可被下方壳清理移除——计数按扫描结果 SET，壳存
     * 壳亡两种结果下均与磁盘一致。对账绝不删文件的红线不变。
     *
     * @return 本轮全量扫描清单（供 [evictOldestFromScan] 作深度驱逐候选源）；
     *   null = 本轮被频控挡下（调用方应放弃本轮驱逐，留待下次落盘再试）。
     */
    private fun reconcileDiskState(): List<File>? {
        val now = System.nanoTime()
        // 饱和乘法：Long.MAX_VALUE（测试禁用对账）× 1e6 会回绕成负数，负窗口
        // 恒放行会背弃"禁用"语义。
        val intervalNanos =
            if (reconcileMinIntervalMs >= Long.MAX_VALUE / 1_000_000L) Long.MAX_VALUE
            else reconcileMinIntervalMs * 1_000_000L
        while (true) {
            val last = lastReconcileAtNanos.get()
            // 0 = 从未对账 → 首次放行（nanoTime 是开机单调钟，now-0 不再像
            // epoch 毫秒那样天然大于窗口，必须显式保留首次立即对账语义）。
            if (last != 0L && now - last < intervalNanos) return null
            if (lastReconcileAtNanos.compareAndSet(last, now)) break
        }
        reconcileCount.incrementAndGet()
        // 扫描结果即真相：计数器直接对齐磁盘实际，一个文件都不删。
        val files = if (cacheDir.isDirectory) collectFiles(cacheDir) else emptyList()
        // NEW-3：日志移到扫描之后，级别按实际漂移量判定——此前无条件 WARN，
        // 常规队列耗尽路径（50k+ 文件规模下属正常）每次对账都打 = 噪音。
        val previousBytes = diskSizeBytes.get()
        val previousEntries = diskEntryCount.get()
        val actualBytes = files.sumOf { it.length() }
        val actualEntries = files.size.toLong()
        diskSizeBytes.set(actualBytes)
        diskEntryCount.set(actualEntries)
        rebuildWriteOrderQueue(files)
        // NEW-3：分级日志——|字节漂移| > 阈值 → 真异常 WARN；否则常规校准 INFO。
        // 仅字节定级：驱逐按字节驱动（maxDiskBytes），条目漂移只影响展示统计。
        val driftBytes = previousBytes - actualBytes
        val driftEntries = previousEntries - actualEntries
        val driftSummary = "counter was off by {} bytes / {} entries vs disk truth (now {} file(s), {} MB)"
        if (abs(driftBytes) > DRIFT_WARN_THRESHOLD_BYTES) {
            logger.warn(
                "Disk cache counter drift anomaly reconciled on {}: $driftSummary",
                cacheDir.absolutePath, driftBytes, driftEntries, actualEntries, actualBytes / (1024 * 1024),
            )
        } else {
            logger.info(
                "Disk cache reconciled on {}: $driftSummary",
                cacheDir.absolutePath, driftBytes, driftEntries, actualEntries, actualBytes / (1024 * 1024),
            )
        }
        // 空目录清理（只删已无任何子项的目录壳；与 clearCache 同款）。
        cacheDir.listFiles()
            ?.filter { it.isDirectory && (it.listFiles()?.isEmpty() != false) }
            ?.forEach { it.delete() }
        return files
    }

    /**
     * NEW-2：周期性对账触发——队列耗尽触发点（[evictDiskIfNeeded]）在 50k
     * 写入序队列未装满时永不触发（生产实测队列 11054 ≪ 50k 帽），漂移收敛
     * 长期悬空：计数器与真实磁盘系统性漂移 ~1G 而不收敛。此处挂低频调度
     * （默认每 30 分钟，anotherviewer.download.cache-reconcile-interval-ms 可调）：
     * - 复用 [reconcileDiskState] 既有 60s 频控 + CAS 单飞：与队列耗尽触发
     *   共存，频控窗口内至多执行一次，不双跑。
     * - 30 分钟理由：对账是全树扫描（O(文件数) IO，生产 10 万+ 文件规模秒-
     *   分钟级），30 分钟频率下摊薄成本可忽略，漂移收敛延迟可接受；与代码库
     *   既有低频调度一致（Tier2PageService 30 分钟刷新）。
     * - 对账校准后仍超限 → 深度驱逐（与 [evictDiskIfNeeded] 队列耗尽路径同
     *   分支）：否则计数校准到真相证明真超限后，驱逐要等下次落盘才触发。
     * - initialDelay 同为一周期：[init] 启动刚做完全量清点，计数新鲜，无需
     *   开机即重复扫描。
     */
    @Scheduled(
        initialDelayString = "\${anotherviewer.download.cache-reconcile-interval-ms:1800000}",
        fixedDelayString = "\${anotherviewer.download.cache-reconcile-interval-ms:1800000}",
    )
    internal fun scheduledReconcile() {
        // null = 被频控挡下（队列耗尽路径刚在本窗口对过账）→ 跳过。
        val scanned = reconcileDiskState() ?: return
        if (diskSizeBytes.get() > maxDiskBytes) {
            evictOldestFromScan(scanned)
        }
    }

    /**
     * 落盘成功后入写入序队列尾；超过软上限 [maxWriteQueueEntries] 时丢弃最老
     * 候选（内存封顶）。被丢弃的候选不再永久失去驱逐资格：对账校准证明真超限
     * 后由 [evictOldestFromScan] 兜底回收。
     * `_thumb/` 缩略图不入队（结构性豁免，见 [THUMB_DIR]）。
     */
    private fun enqueueWriteCandidate(file: File) {
        if (isThumbFile(file)) return // `_thumb/` structural exemption: never a queue candidate
        writeOrderQueue.addLast(file)
        if (writeQueueApproxSize.incrementAndGet() > maxWriteQueueEntries) {
            pollWriteCandidate()
        }
    }

    /** 原子弹出队头候选（pollFirst 原子性保证多驱逐线程不重复处理同一条目）。 */
    private fun pollWriteCandidate(): File? =
        writeOrderQueue.pollFirst()?.also { writeQueueApproxSize.decrementAndGet() }

    /**
     * NEW-1：登记绕过 [putToDisk] 的直写（enhanced 管线直写落盘等）。
     * ImageProcessingService 的 enhanced 派生管线经 Files.copy 直写
     * {cachePath}/enhanced/...，不经本服务入队/计数 → 计数与真实磁盘系统性
     * 漂移（生产实测 ~1G），且收敛点（对账）只在队列耗尽触发，长期不收敛。
     * 直写成功后调用方调本方法登记：
     * - 字节校准：计数 += 文件当前大小 - [previousSizeBytes]（调用方写前
     *   快照，0 = 写前文件不存在，即新文件）。
     * - 条目校准：仅 previousSizeBytes == 0（写前不存在）时 +1——覆写/重写
     *   场景条目已被计过，不重复登记。
     * - 队列成员：入写入序队列尾（[enqueueWriteCandidate]）——刚产出文件
     *   最安全，驱逐弹队头不会误逐；覆写时同路径重复入队与 [putToDisk]
     *   语义一致（陈旧条目弹出时按「文件已不存在」跳过）。
     * - 驱逐检查：登记后同 [putToDisk] 调 [evictDiskIfNeeded]。
     * - best-effort：文件不存在（写入失败/并发删除）→ 直接跳过；TOCTOU
     *   竞态的残余微漂移由 [reconcileDiskState] 收敛——对账按全量扫描的
     *   磁盘真相 SET 计数，本登记的增量只是 interim 精度，对账后不翻倍。
     *
     * @param file 直写落盘的文件。
     * @param previousSizeBytes 写入前该文件的字节快照；0 = 写前不存在。
     *   调用方必须在**写动作之前**完成快照。
     */
    fun registerDirectWrite(file: File, previousSizeBytes: Long) {
        if (!file.isFile) return // 写入未产出文件/已被并发删除 → 不计数不入队
        val previous = previousSizeBytes.coerceAtLeast(0L)
        diskSizeBytes.addAndGet(file.length() - previous)
        if (previous == 0L) diskEntryCount.incrementAndGet()
        enqueueWriteCandidate(file)
        evictDiskIfNeeded()
    }

    /**
     * 清空并按 lastModified 升序重建写入序候选队列（init / 对账 / clearCache 共用）。
     *
     * P2-3（二期 Wave 2）：与运行时限入队（[enqueueWriteCandidate]）一致地套
     * [maxWriteQueueEntries] 软上限——上限纯粹是内存封顶。P1-fix：超出窗口的
     * 更旧文件**不再永久不可驱逐**（旧规格「交由漂移对账兜底」落空：对账绝不
     * 删文件 → 无限放弃循环）；对账校准证明真超限后由 [evictOldestFromScan]
     * 从全量扫描清单按 mtime 升序回收。
     */
    private fun rebuildWriteOrderQueue(files: List<File>) {
        writeOrderQueue.clear()
        writeQueueApproxSize.set(0)
        val cap = maxWriteQueueEntries.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        // `_thumb/` structural exemption：全树扫描（init/对账/clearCache）过滤
        // 缩略图——与运行时入队口径一致。
        files.filterNot { isThumbFile(it) }
            .sortedBy { it.lastModified() }
            .takeLast(cap)
            .forEach { file ->
                writeOrderQueue.addLast(file)
                writeQueueApproxSize.incrementAndGet()
            }
    }

    // ── path / key helpers ─────────────────────────────────────

    private fun urlKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun pageKey(galleryId: Long, page: Int): String = "$galleryId:$page"

    private fun urlDiskPath(hash: String): File = File(cacheDir, "$URL_DIR/$hash")

    /** 缩略图产物磁盘路径：`{cachePath}/_thumb/{hash}`（hash = `thumb:w{n}:{url}` 的 urlKey）。 */
    private fun thumbDiskPath(hash: String): File = File(cacheDir, "$THUMB_DIR/$hash")

    /**
     * [file] 是否位于专用 `_thumb/` 命名空间内（按路径组件前缀判定——
     * `_thumb_backup` 等兄弟目录不会误中）。所有逐出资格路径以此谓词跳过
     * 缩略图产物。
     */
    private fun isThumbFile(file: File): Boolean =
        file.toPath().startsWith(File(cacheDir, THUMB_DIR).toPath())

    private fun pageDiskPath(galleryId: Long, page: Int, ext: String): File =
        File(cacheDir, "$galleryId/$page.$ext")

    /**
     * Find a page file on disk regardless of extension: `{cachePath}/{galleryId}/{page}.*`
     */
    private fun findPageFile(galleryId: Long, page: Int): File? {
        val dir = File(cacheDir, galleryId.toString())
        if (!dir.isDirectory) return null
        return dir.listFiles()?.firstOrNull { it.nameWithoutExtension == page.toString() && it.isFile }
    }

    private fun scanDiskSize(dir: File): Long {
        if (!dir.exists()) return 0
        return collectFiles(dir).sumOf { it.length() }
    }

    private fun collectFiles(dir: File): List<File> {
        // P-S9 测试 seam：全树扫描计数（驱逐路径应为 0 增量）。
        fullScanCount.incrementAndGet()
        val result = mutableListOf<File>()
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else {
                    result.add(child)
                }
            }
        }
        return result
    }
}
