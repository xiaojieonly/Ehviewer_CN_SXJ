package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.ServerConfigEntity
import com.hippo.anotherviewer.web.repository.ServerConfigRepository
import jakarta.annotation.PostConstruct
import org.springframework.stereotype.Service
import java.io.File
import java.util.Optional

@Service
class ServerConfigService(
    private val repo: ServerConfigRepository,
    private val encryptionService: EncryptionService,
    private val config: SiteCoreConfigProperties,
) {

    // 60s 单键缓存（性能快赢）：AuthTokenFilter 与 PrivacyMaskFilter 每个请求各
    // 读一次 server_config，直接打到 SQLite 是明显的请求放大。读路径仍按原形
    // 态 findById（测试替身按此打桩），命中过的键在 TTL 内走内存（含键不存在
    // 的负缓存）；写操作清空缓存，下次读重新查库。
    private val cacheLock = Any()
    private val cache = HashMap<String, Optional<String>>()
    private var cacheResetAtMs = 0L

    fun get(key: String, default: String = ""): String {
        val raw = readCached(key).orElse(default)
        if (isSecretKey(key) && raw.startsWith(ENC_PREFIX)) {
            // Encrypted at rest; decrypt transparently so consumers keep reading plaintext.
            return runCatching { encryptionService.decrypt(raw.removePrefix(ENC_PREFIX), encryptionKey()) }
                .getOrDefault("")
        }
        return raw
    }

    fun getBoolean(key: String, default: Boolean = false): Boolean {
        if (key == KEY_REQUIRE_AUTH) {
            System.getenv(ENV_REQUIRE_AUTH)?.let { envValue ->
                return envValue.trim().toBoolean()
            }
        }
        return get(key, default.toString()).toBoolean()
    }

    fun getLong(key: String, default: Long = 0): Long =
        get(key, default.toString()).toLongOrNull() ?: default

    fun set(key: String, value: String) {
        val stored = if (isSecretKey(key) && value.isNotEmpty()) {
            // Encrypt secrets at rest; never store plaintext.
            ENC_PREFIX + encryptionService.encrypt(value, encryptionKey())
        } else {
            value
        }
        val entity = repo.findById(key).orElse(ServerConfigEntity().apply { this.key = key })
        entity.value = stored
        repo.save(entity)
        invalidate()
    }

    fun setBoolean(key: String, value: Boolean) = set(key, value.toString())

    /** MASTER-2026-08-22 P2：前缀枚举与删除（sync.prov.* 孤儿键维护用）。 */
    fun findByKeyStartingWith(prefix: String): List<ServerConfigEntity> =
        repo.findByKeyStartingWith(prefix)

    fun delete(entity: ServerConfigEntity) {
        repo.delete(entity)
        invalidate()
    }

    /** 启动时将 SiteCoreConfigProperties 的默认值写入 DB（仅首次） */
    @PostConstruct
    fun initDefaults() {
        defaults.forEach { (k, v) ->
            if (!repo.existsById(k)) repo.save(ServerConfigEntity().apply { key = k; value = v })
        }
        invalidate()
        migrateV4SyncStrategy()
    }

    /**
     * v4（WP2）一次性策略迁移：v4 默认策略 = lww（契约 §1.4 基线调整）。
     *
     * 存量库若还留着 v1/v2 时代的 `sync.conflict_strategy = device_priority`（当初的
     * 出厂默认，而非用户显式选择），首次升级到 v4 时改写成 lww，否则老库永远停在
     * A 策略而新装是 lww，行为不一致。**直接读 repository 防缓存**：initDefaults
     * 刚写入的默认值必须被本次迁移看到（缓存 TTL 内 readCached 可能还是旧值）。
     *
     * 幂等：marker 存在即跳过——用户迁移后显式改回 device_priority 不再被改写
     * （marker 与「用户选择」的语义区分即在此：迁移只做一次）。
     */
    private fun migrateV4SyncStrategy() {
        if (repo.existsById(KEY_SYNC_V4_STRATEGY_MIGRATED)) return
        val current = repo.findById(KEY_SYNC_CONFLICT_STRATEGY).map { it.value }.orElse(null)
        if (current == "device_priority") {
            val entity = repo.findById(KEY_SYNC_CONFLICT_STRATEGY).orElse(ServerConfigEntity().apply { key = KEY_SYNC_CONFLICT_STRATEGY })
            entity.value = "lww"
            repo.save(entity)
            invalidate()
        }
        repo.save(ServerConfigEntity().apply { key = KEY_SYNC_V4_STRATEGY_MIGRATED; value = "true" })
        invalidate()
    }

    /** TTL 内命中缓存直接返回；过期或未命中则 findById 回源。synchronized：读多写少，简单为上。 */
    private fun readCached(key: String): Optional<String> {
        synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            if (now - cacheResetAtMs >= CACHE_TTL_MS) {
                cache.clear()
                cacheResetAtMs = now
            }
            return cache.computeIfAbsent(key) { k -> repo.findById(k).map { it.value } }
        }
    }

    private fun invalidate() {
        synchronized(cacheLock) {
            cache.clear()
            cacheResetAtMs = System.currentTimeMillis()
        }
    }

    private fun encryptionKey(): String {
        val file = File(config.security.encryptionKeyPath)
        if (file.exists()) return file.readText().trim()
        val key = encryptionService.generateToken()
        file.parentFile?.mkdirs()
        file.writeText(key)
        return key
    }

    companion object {
        /** 单键缓存有效期：过期后各键的下一个读请求触发回源。 */
        const val CACHE_TTL_MS = 60_000L

        const val KEY_REQUIRE_AUTH = "security.require_auth"
        const val KEY_SESSION_TIMEOUT = "security.session_timeout"
        // 免码配对（task/4-auto-pair）：LAN 单用户默认开启；配置 setup key 后
        // 客户端必须携带该 key 才能自动注册设备。
        const val KEY_AUTO_PAIRING = "security.auto_pairing"
        const val KEY_SETUP_KEY = "security.setup_key"
        const val KEY_DOWNLOAD_PATH = "download.path"
        const val KEY_CACHE_PATH = "cache.path"
        // 下载数值组（下载延迟/超时、画廊与图片并发、缓存容量）：settings PUT
        // 落盘 + 启动回喂 SiteCoreConfigProperties，与 path 双键同一套管线。
        const val KEY_DOWNLOAD_DELAY = "download.download_delay"
        const val KEY_DOWNLOAD_TIMEOUT = "download.download_timeout"
        const val KEY_MAX_CONCURRENT_GALLERIES = "download.max_concurrent_galleries"
        const val KEY_MAX_CONCURRENT_IMAGES = "download.max_concurrent_images"
        const val KEY_CACHE_SIZE_MB = "cache.size_mb"
        // Wave 3a（2026-12-26）：图片内存池上限（MB）热配置——settings PUT 落盘后
        // ImageCacheService 在下次内存层访问时感知变化并热重建，无需重启。有效上限
        // 另取 min(配置值, 最大堆/2)，见 ImageCacheService.resolveEffectiveMemoryCapBytes。
        // 旧 yml 键 anotherviewer.download.cache-memory-mb 仅保留为未注入 serverConfig
        // 的旧式构造回退。
        const val KEY_CACHE_MEMORY_POOL_MB = "cache.memory_pool_mb"

        /** 内存池上限（MB）校验区间：写入入口 DTO @Min/@Max 与消费端 coerceIn 的单一来源（P2-10 模式，同 ENHANCED_MAX_SIZE_MB）。 */
        const val CACHE_MEMORY_POOL_MB_MIN = 64L
        const val CACHE_MEMORY_POOL_MB_MAX = 32_768L
        const val DEFAULT_CACHE_MEMORY_POOL_MB = 512L
        // App 推送下载开关（openapi.yaml 上传端点要求「upload disabled → 400」）。
        const val KEY_UPLOAD_ENABLED = "download.upload_enabled"
        const val ENV_REQUIRE_AUTH = "ANOTHERVIEWER_REQUIRE_AUTH"
        private const val ENC_PREFIX = "enc:v1:"

        // SyncPolicy 持久化（契约 v2 §8，ADR-0003）：跨重启保存，/api/v1/sync/policy 读写。
        const val KEY_SYNC_CONFLICT_STRATEGY = "sync.conflict_strategy"
        const val KEY_SYNC_CLIENT_TIER = "sync.client_tier"
        const val KEY_SYNC_AUTO_SYNC_INTERVAL_SEC = "sync.auto_sync_interval_sec"
        /** v4（WP2）策略迁移完成标志：存在即表示存量 device_priority 已一次性改写为 lww。 */
        const val KEY_SYNC_V4_STRATEGY_MIGRATED = "sync.v4_strategy_migrated"

        // Sync 行级来源（last-writer deviceId）命名空间前缀；具体键由 SyncService 生成。
        const val KEY_PREFIX_SYNC_PROVENANCE = "sync.prov."

        // Gallery Site 站点选择（Settings.gallery_site）：0=e-hentai, 1=exhentai。
        const val KEY_SITE_GALLERY = "site.gallery_site"

        // 内容打码模式（2026-09-04）：服务端权威开关——开启时 PrivacyMaskFilter
        // 对内容类 JSON 响应统一脱敏（Agent 等无头客户端也拿到脱敏数据）。
        const val KEY_PRIVACY_MASK = "privacy.mask_enabled"

        // 图像处理×EntryPoint（2026-09-08）：端点/token 走 settings 双写；
        // token 与 proxy.password 同走 enc:v1: 加密落盘（见 isSecretKey）。
        const val KEY_ENTRYPOINT_URL = "processing.entrypoint_url"
        const val KEY_ENTRYPOINT_TOKEN = "processing.entrypoint_token"
        const val KEY_AUTOMATION_ENABLED = "processing.automation_enabled"
        const val KEY_PERIODIC_ENABLED = "processing.periodic_enabled"
        const val KEY_PERIODIC_INTERVAL = "processing.periodic_interval_minutes"
        // ProcessingType.name() → {"module","capability","params":{...}} 的 JSON 映射表。
        const val KEY_TYPE_MAPPING = "processing.type_mapping"
        // 定期补跑上次触发时间（epoch millis，调度器自记录，无 UI）。
        const val KEY_AUTOMATION_LAST_SCAN = "processing.automation_last_scan"

        // 增强图留存清理（EnhancedRetentionService）：定期清理 enhanced/{gid}/
        // 派生图。删除授权两段式：输入确定消失（零后悔，无条件）+ 超限额 LRU
        // （滞回删到配额 90%）。开关默认开、限额默认宽（20G）——磁盘大而快的
        // 部署取向是主动管理而非激进删除。
        const val KEY_ENHANCED_RETENTION_ENABLED = "enhanced.retention_enabled"
        const val KEY_ENHANCED_MAX_SIZE_MB = "enhanced.max_size_mb"

        /** 留存限额（MB）校验区间：写入入口 DTO @Min/@Max 与消费端 coerceIn 的单一来源（P2-10 模式）。 */
        const val ENHANCED_MAX_SIZE_MB_MIN = 512L
        const val ENHANCED_MAX_SIZE_MB_MAX = 102_400L
        const val DEFAULT_ENHANCED_MAX_SIZE_MB = 20_480L

        // 自动订阅（docs/plan-2026-11-29-autoharvest-llm-triage.md；该计划里的
        // 内置 LLM 甄别已于 2026-12-12 废弃移除，订阅刷新链路保留）。
        // 订阅刷新调度自记录（epoch millis，无 UI）。
        const val KEY_SUBSCRIPTION_LAST_SCAN = "subscription.last_scan"
        const val KEY_SUBSCRIPTION_REFRESH_INTERVAL = "subscription.refresh_interval_minutes"
    // 每轮刷新单规则最多翻几页列表（默认 2）。刷新间隔拉长后（如 4 小时）应同步调大，
    // 否则间隔内的新画廊超过两页时会被下一轮慢慢消化。
    const val KEY_SUBSCRIPTION_REFRESH_MAX_PAGES = "subscription.refresh.max_pages"
        const val KEY_SUBSCRIPTION_AUTOMATION_ENABLED = "subscription.automation_enabled"
        // 自动追补（历史扫库）：开启后在每轮订阅刷新之后，按规则顺序断点续跑
        // 早于 target_date 的条目，直到追到目标日期。开关默认关，由用户显式开启。
        const val KEY_SUBSCRIPTION_BACKFILL_ENABLED = "subscription.backfill.enabled"
        // 追补截止日期（yyyy-MM-dd）：只下载该日期（含当天）之后发布的作品。
        const val KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE = "subscription.backfill.target_date"
        // 每轮刷新后每个规则最多追补多少页（≈ 每页 8-10s，含列表节奏与 5s 间歇）。
        const val KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK = "subscription.backfill.pages_per_tick"
        // 追补 sweep 自身的节奏（分钟）：刷新间隔可以很短（如 5 分钟），但历史
        // 扫库必须保持低频，否则 120 页/轮的 sweep 会被连续触发变成不间断抓取。
        const val KEY_SUBSCRIPTION_BACKFILL_SWEEP_INTERVAL = "subscription.backfill.sweep_interval_minutes"
        // sweep 水位（epoch millis，无 UI）。
        const val KEY_SUBSCRIPTION_BACKFILL_LAST_SWEEP = "subscription.backfill.last_sweep"
        // 追补完成标记前缀（追加 `<ruleId>.<targetDate>`）；改目标日期会重新扫一轮。
        const val KEY_SUBSCRIPTION_BACKFILL_DONE_PREFIX = "subscription.backfill.done."

        // 详情补全（2026-12-13）：把列表级元数据（subscription_meta.meta_level =
        // list）逐条补成详情级（体积/收藏数/种子数/完整标签），供离线筛选与
        // 后续判定使用。开关默认关：开一轮就是全缓存量级的详情页抓取。
        const val KEY_SUBSCRIPTION_DETAIL_ENABLED = "subscription.detail.enabled"
        // 每轮（心跳）最多补多少条；按 3-5s/页节拍，20 条约 1-2 分钟。
        const val KEY_SUBSCRIPTION_DETAIL_BATCH_SIZE = "subscription.detail.batch_size"
        // 单条连续失败多少次后标 failed（不再重试，避免坏 gid 反复打上游）。
        const val KEY_SUBSCRIPTION_DETAIL_MAX_ATTEMPTS = "subscription.detail.max_attempts"

        // 判定层（2026-12-13）：订阅刷新/追补只负责「发现 + 缓存元数据」，是否
        // 入下载队列由判定层统一决定——规则表达式 + 本地综合评分 + 每日配额。
        // 开关默认关；打开前请确认详情补全已把元数据补得差不多，否则评分依据
        // 只有列表级元数据。
        const val KEY_SUBSCRIPTION_JUDGMENT_ENABLED = "subscription.judgment.enabled"
        // 判定轮每次从缓存里取多少条未评分候选（按页数≈网络量与解析量，全内存）。
        const val KEY_SUBSCRIPTION_JUDGMENT_BATCH_SIZE = "subscription.judgment.batch_size"
        // 每日入队配额（本机瞬时下载能力约 200-280 本/天，默认 200）。
        const val KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA = "subscription.judgment.daily_quota"
        // 配额日窗口起点（epoch millis，无 UI）：跨天自动重置计数。
        const val KEY_SUBSCRIPTION_JUDGMENT_DAY_START = "subscription.judgment.day_start"
        // 当日已入队数（无 UI）。
        const val KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT = "subscription.judgment.day_count"

        // 存量元数据巡检（docs/plan-2026-12-06-metadata-repair.md）：对已入库的
        // 下载/历史行按 gdata 批量补齐 titleJpn/uploader/pages/tags 等缺口。
        // 开关默认关（首次值得手动跑一轮全量 dry-run 看量），间隔默认 7 天——
        // gdata 每个画廊的元数据基本不变，更密的巡检只是白打上游。
        const val KEY_METADATA_ENABLED = "metadata.repair_enabled"
        const val KEY_METADATA_INTERVAL_MINUTES = "metadata.repair_interval_minutes"
        // 巡检自记录的水位（epoch millis，无 UI）：只补抓「本轮最早一次巡检之后
        // 还没被回填过」的行，避免每次都全表重扫。
        const val KEY_METADATA_LAST_SCAN = "metadata.last_scan"
        // 增量巡检候选窗口（epoch millis）：水位前推后仍回看这么久，接住写完
        // 水位才落库的行（与 sync pull 的 overlap 同一思路）。
        const val KEY_METADATA_LOOKBACK_DAYS = "metadata.repair_lookback_days"
        // 上一轮巡检结果的摘要（人读，状态卡展示）。
        const val KEY_METADATA_LAST_RESULT = "metadata.last_result"
        // 重试间隔（天，无 UI）：补不上的行（上游本就没有 title_jpn、token 已失效）
        // 隔这么久才重新进候选，否则每轮都会白打同一个必然失败的请求。
        const val KEY_METADATA_RETRY_DAYS = "metadata.repair_retry_days"

        // 评论（docs/plan-2026-12-06-comment-capture.md）：评论是元数据的一部分，
        // 已并进上面这条巡检——没有独立开关（跟着 KEY_METADATA_ENABLED 走），
        // 也没有独立水位（跟着 KEY_METADATA_LAST_SCAN 走）。只留下它自己的窗口：
        // 详情页 `?hc=1` 比 gdata 贵一个数量级，得能单独调慢。
        const val KEY_COMMENT_REFRESH_DAYS = "comment.refresh_days"

        val defaults = mapOf(
            // LAN personal deployment: auth is off by default; the operator
            // opts in via ANOTHERVIEWER_REQUIRE_AUTH or a DB value.
            KEY_REQUIRE_AUTH to "false",
            KEY_SESSION_TIMEOUT to "86400",
            // LAN 单用户部署：免码配对默认开启；setup key 默认不配置。
            KEY_AUTO_PAIRING to "true",
            // App 推送下载默认开启。
            KEY_UPLOAD_ENABLED to "true",
            // 策略缺省 = v4 基线 lww（STRATEGY_DEFAULT 更名）；CLIENT_TIER=1、
            // AUTO_SYNC=10s（ADR-0006 D7 静默节拍）对齐契约常量。
            KEY_SYNC_CONFLICT_STRATEGY to "lww",
            KEY_SYNC_CLIENT_TIER to "1",
            KEY_SYNC_AUTO_SYNC_INTERVAL_SEC to "10",
            KEY_SITE_GALLERY to "0",
            KEY_PRIVACY_MASK to "false",
            // EntryPoint 副武器（同机 9800）；token 默认空=未配置。部署地址由用户在设置页填写。
            KEY_ENTRYPOINT_URL to "http://127.0.0.1:9800",
            KEY_AUTOMATION_ENABLED to "false",
            KEY_PERIODIC_ENABLED to "false",
            KEY_PERIODIC_INTERVAL to "60",
            // 增强图留存清理：默认开、宽限额（20G）；脏值由消费端钳制到 MIN/MAX。
            KEY_ENHANCED_RETENTION_ENABLED to "true",
            KEY_ENHANCED_MAX_SIZE_MB to "20480",
            // 图片内存池上限（Wave 3a）：默认 512MB；脏值由消费端钳制到 MIN/MAX。
            KEY_CACHE_MEMORY_POOL_MB to "512",
            // 自动订阅默认（保守：功能默认关，间隔≥30min）。
            KEY_SUBSCRIPTION_LAST_SCAN to "0",
            KEY_SUBSCRIPTION_REFRESH_INTERVAL to "60",
            KEY_SUBSCRIPTION_REFRESH_MAX_PAGES to "2",
            KEY_SUBSCRIPTION_AUTOMATION_ENABLED to "false",
            // 自动追补默认关、日期留空（留空 = 关闭）、每轮 20 页。
            KEY_SUBSCRIPTION_BACKFILL_ENABLED to "false",
            KEY_SUBSCRIPTION_BACKFILL_TARGET_DATE to "",
            KEY_SUBSCRIPTION_BACKFILL_PAGES_PER_TICK to "20",
            KEY_SUBSCRIPTION_BACKFILL_SWEEP_INTERVAL to "60",
            KEY_SUBSCRIPTION_BACKFILL_LAST_SWEEP to "0",
            // 详情补全：默认关；每轮 20 条；单条连续失败 3 次标 failed。
            KEY_SUBSCRIPTION_DETAIL_ENABLED to "false",
            KEY_SUBSCRIPTION_DETAIL_BATCH_SIZE to "20",
            KEY_SUBSCRIPTION_DETAIL_MAX_ATTEMPTS to "3",
            // 判定层：默认关；每轮 100 条候选；每日入队配额 200。
            KEY_SUBSCRIPTION_JUDGMENT_ENABLED to "false",
            KEY_SUBSCRIPTION_JUDGMENT_BATCH_SIZE to "100",
            KEY_SUBSCRIPTION_JUDGMENT_DAILY_QUOTA to "200",
            KEY_SUBSCRIPTION_JUDGMENT_DAY_START to "0",
            KEY_SUBSCRIPTION_JUDGMENT_DAY_COUNT to "0",
            // 元数据巡检：默认关，7 天一轮，回看 7 天。
            KEY_METADATA_ENABLED to "false",
            KEY_METADATA_INTERVAL_MINUTES to (7 * 24 * 60).toString(),
            KEY_METADATA_LOOKBACK_DAYS to "7",
            KEY_METADATA_LAST_RESULT to "",
            KEY_METADATA_RETRY_DAYS to (2 * 7).toString(),
            // 评论重抓窗口：默认 7 天（详情页请求，比 gdata 贵）。
            KEY_COMMENT_REFRESH_DAYS to "7",
        )

        /** 落盘需加密的键（静态加密 enc:v1:，get 时透明解密）。 */
        private fun isSecretKey(key: String): Boolean =
            key == WebProxyManager.KEY_PASSWORD ||
                key == KEY_ENTRYPOINT_TOKEN
    }
}
