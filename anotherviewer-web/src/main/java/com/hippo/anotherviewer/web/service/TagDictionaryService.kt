package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hippo.anotherviewer.web.dto.TagSuggestionDto
import com.hippo.anotherviewer.web.entity.TagDictionaryEntity
import com.hippo.anotherviewer.web.repository.TagDictionaryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Lazy
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * 本地标签词库：补全的**主路径**，全程不打站点。
 *
 * 词源是 [EhTagTranslation](https://github.com/EhTagTranslation/Database) 的
 * `db.text.json`（CC BY-NC-SA 3.0 CN）—— 4.2 MB、4.5 万条 `namespace:tag` →
 * 中文译名，压缩后几百 KB。相比站点 `tagsuggest`：
 *
 *  - 不打站点：不吃会话、不受墙/限流影响、离线也用得了（补全框每敲一个字都要
 *    候选，站点那条路一次往返就是几百毫秒起）；
 *  - 能按中文反查：打「百合」出 `female:yuri`，打「扶她」出 `female:futanari`
 *    —— 这是站点 API 完全没有的（它只认英文前缀），而用户脑子里多数是中文；
 *  - 有中文名可显示：候选行除了英文还给译名，不用猜。
 *
 * 整个 JSON 只取 `data[].namespace` + `data[].data{tag: {name}}` 两层，`name`
 * 就是译名；缺 `name` 的条目跳过（有些条目只有 intro）。
 *
 * 刷新：启动 30 秒后拉一次，之后正常每 24 小时一次；全部源失败后 1 小时独立
 * 重试（见 [shouldRefreshNow]）。拉失败一律保留旧库 —— 词库过期一周不会有人
 * 察觉，清空则补全立刻瘫痪。上游是**单文件覆盖**而非按版本分文件，无变化的
 * 判断靠源 head.sha 比对。
 *
 * 取源要过两关：`raw.githubusercontent.com` 在部分网络（含国内直连）不通，
 * 而且哪怕通也只给几 KB/s，所以 [MIRRORS] 与主源**并行**发、谁先下完好算谁的。
 * 代理只用应用里配的那个（[WebProxyManager]）；配了代理时每个源把「代理」与
 * 「直连」两条线路并行竞速，没配则只走直连，见 [routesFor]。
 */
@Service
class TagDictionaryService(
    private val repository: TagDictionaryRepository,
    private val jdbcTemplate: JdbcTemplate,
    // 自引用：让 @Transactional 的 replaceAll 走代理（同类内部直接调会被绕过）。
    @param:Lazy private val self: TagDictionaryService,
    private val proxyManager: WebProxyManager,
) {
    /** 词库源地址。生产固定，测试可指到本地 mock server。 */
    internal var sourceUrl: String = SOURCE_URL

    /** 源不通时的备用镜像，按顺位重试。[sourceUrl] 被测试改掉时不启用。 */
    internal var mirrors: List<String> = MIRRORS

    private val logger = LoggerFactory.getLogger(TagDictionaryService::class.java)

    /** 上次成功导入的源 head.sha，用来跳过无变化的重复导入。 */
    private val lastSourceSha = AtomicLong(0)

    /** 上次「源是活的」（导入成功或 sha 无变化）的 epoch 毫秒；0 = 从未成功。 */
    internal val lastSuccessAt = AtomicLong(0)

    /** 上次下载/解析失败的 epoch 毫秒；与 [lastSuccessAt] 配合判断 1 小时失败重试。 */
    internal val lastFailureAt = AtomicLong(0)

    /** 同一时刻只允许一次刷新（定时与手动按钮会撞车）。 */
    private val refreshLock = ReentrantLock()

    /** 词库是否至少有一份可用数据（前端据此决定回退到站点补全）。 */
    fun isPopulated(): Boolean = repository.count() > 0L

    /**
     * 本地补全：按英文前缀、中文前缀或中文全文查。
     *
     * `needle` 里的 `namespace:` 前缀（`female:yur`）在这里剥出来转成命名空间
     * 过滤，与站点 tagsuggest 同语义；只有 `female:` 而没有后半段则铺开该命名
     * 空间让用户点选。返回条数由 [limit] 封顶（不超过 [LIMIT]）。
     */
    fun suggest(needle: String, limit: Int = LIMIT): List<TagSuggestionDto> {
        val size = limit.coerceIn(1, LIMIT)
        val (namespace, bare) = splitNamespace(needle.trim())
        val page = PageRequest.of(0, size)
        // 空 needle（或只有 `female:` 这种半截输入）落成 "%" 铺开：前者铺全表、
        // 后者铺该命名空间，用户都能直接点选。
        val pattern = if (bare.isBlank()) "%" else escapeLike(bare) + "%"
        return repository.search(namespace, pattern, escapeLike(bare), page).map { it.toDto() }
    }

    private fun TagDictionaryEntity.toDto(): TagSuggestionDto = TagSuggestionDto(
        namespace = tagNamespace.takeIf { it.isNotBlank() },
        tag = tag,
        // 本地库没有站点标签 id，用 `namespace:tag` 当稳定键（前端只拿去做 :key）。
        id = "$tagNamespace:$tag",
        translated = translated.takeIf { it.isNotBlank() },
    )

    /** `female:yur` → ("female", "yur")；无冒号则 (null, 原文)。 */
    private fun splitNamespace(raw: String): Pair<String?, String> {
        val colon = raw.indexOf(':')
        // 冒号在首位（":yur"）按"无命名空间"处理，裸名里带冒号的极少。
        if (colon <= 0) return null to raw
        return raw.substring(0, colon).lowercase() to raw.substring(colon + 1)
    }

    /** LIKE 转义：`%`/`_` 在标签里是真实字符，不转义会被当通配符。 */
    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * 拉取并导入词库，返回导入条数（0 = 源没变、失败或另一次刷新正在进行）。
     *
     * 全量替换而不是增量 upsert：4.5 万条一次清空重插比逐条比对快得多，也天然
     * 处理"上游删了某条标签"。走 [JdbcTemplate] 批量插而不是 Hibernate 实体，
     * 免得 4.5 万个实体挤在持久化上下文里。
     *
     * [refreshLock] 让并发的两次刷新变成串行：定时任务与设置页的手动按钮很容易
     * 撞在一起（撞上时后者会因 `lastSourceSha` 已被写而只拿到 0，看着像没生效），
     * 而且两次全量 delete+insert 交错会互相锁表。串行后第二次走 sha 比对直接返回。
     */
    fun refresh(): Int {
        if (!refreshLock.tryLock()) {
            logger.info("tag dictionary refresh already running, joining")
            refreshLock.lock()
        }
        try {
            return refreshLocked()
        } finally {
            refreshLock.unlock()
        }
    }

    private fun refreshLocked(): Int {
        val now = System.currentTimeMillis()
        val body = runCatching { downloadFromAny() }.getOrElse { t ->
            logger.warn("tag dictionary download failed: {}", t.message)
            lastFailureAt.set(now)
            return 0
        }
        val root = runCatching { json.readTree(body) }.getOrElse { t ->
            logger.warn("tag dictionary parse failed: {}", t.message)
            lastFailureAt.set(now)
            return 0
        }
        val sha = root.path("head").path("sha").asText("")
        if (sha.isNotEmpty() && sha.hashCode().toLong() == lastSourceSha.get()) {
            logger.debug("tag dictionary unchanged (sha {})", sha)
            // 源是活的（只是没变化）：算成功，24h 大周期从此刻重计。
            lastSuccessAt.set(now)
            return 0
        }

        val rows = buildRows(root)
        if (rows.isEmpty()) {
            logger.warn("tag dictionary parsed to 0 entries, keeping previous")
            lastFailureAt.set(now)
            return 0
        }
        self.replaceAll(rows)
        lastSourceSha.set(sha.hashCode().toLong())
        lastSuccessAt.set(now)
        logger.info("tag dictionary refreshed: {} entries", rows.size)
        return rows.size
    }

    /** 整表替换（单事务）：删干净后批量插入。 */
    @Transactional
    fun replaceAll(rows: List<Array<Any>>) {
        jdbcTemplate.update("delete from tag_dictionary")
        jdbcTemplate.batchUpdate(
            "insert into tag_dictionary (tag_namespace, tag, translated) values (?, ?, ?)",
            rows,
        )
    }

    private fun buildRows(root: JsonNode): List<Array<Any>> {
        val out = ArrayList<Array<Any>>(BUILD_CAPACITY)
        for (group in root.path("data")) {
            val namespace = group.path("namespace").asText("")
            // rows/reclass 是元信息而不是可搜索标签。
            if (namespace.isEmpty() || namespace in SKIP_NAMESPACES) continue
            for ((rawTag, entry) in group.path("data").fields()) {
                val translated = entry.path("name").asText("")
                val tag = rawTag.trim()
                if (translated.isBlank() || tag.isEmpty()) continue
                out += arrayOf<Any>(namespace, tag.take(MAX_TAG), translated.take(MAX_TRANSLATED))
            }
        }
        return out
    }

    /**
     * 并行把所有源按所有可用线路都拉一遍（[MIRRORS] + [sourceUrl] × [routesFor]），第一条完整下完的胜出。
     *
     * 配了代理时每个源再竞速一条直连线路：nas143 上 v2rayA 代理到 jsdelivr 系实测
     * 只有 16-19 KB/s（45 秒才拉 0.73-0.86 MB，4.3 MB 词库永远下不完），
     * 同一时刻直连 cdn.jsdelivr.net 7.5 秒、gcore.jsdelivr.net 4.4 秒下完全量
     * （2026-12-26 01:10 nas143 实测）。
     *
     * 不能改成串行：这几条线路的速度差着数量级，而且**每次都不一样**——
     * 同一个 jsDelivr 地址，141 上先是 4 秒、后来 9.9 KB/s（90 秒才 1.3 MB），
     * 官方源则在"能连但只有 6 KB/s"和"连不上"之间反复。串行的顺序怎么排都会
     * 撞上一慢到底的那条，并行则只需等最快的那条。
     *
     * 全都不通时把所有失败原因一起拼出来报 —— 只看到最后一条（多半是某个镜像
     * 的 DNS 错）会误判成"源坏了"，而真正的原因可能只是所有线路都慢。
     */
    private fun downloadFromAny(): ByteArray {
        val attempts = (mirrors + sourceUrl).distinct().flatMap { url ->
            routesFor(url).map { via -> url to via }
        }
        // key 用 url+线路而不是 host：测试（以及未来的同域多路径）里两条源可以
        // 同 host，用 host 覆盖会让完成计数永远差一，latch 就此永远不放开。
        val failures = ConcurrentHashMap<String, String>()
        val failedCount = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val result = AtomicReference<ByteArray>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            for ((url, via) in attempts) {
                scope.launch {
                    if (result.get() != null) return@launch
                    runCatching { download(url, via) }
                        .onSuccess {
                            // 只认第一条：后来的即使也下完了也不需要。
                            if (result.compareAndSet(null, it)) latch.countDown()
                        }
                        .onFailure {
                            failures[attemptKey(url, via)] = it.message ?: it.javaClass.simpleName
                            // 计数必须用原子量：两条腿同时失败时 failures.size 可能
                            // 都读到差对方的值，谁都到不了总数，latch 就永远挂住。
                            if (failedCount.incrementAndGet() == attempts.size) latch.countDown()
                        }
                }
            }
            latch.await()
        } finally {
            scope.cancel()
        }
        return result.get() ?: throw IllegalStateException(
            "all sources failed (${failures.entries.joinToString("; ") { "${it.key}: ${it.value}" }})"
        )
    }

    private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull() ?: url

    /** 失败汇总里的线路标识，让日志一眼看出死的是代理腿还是直连腿。 */
    private fun attemptKey(url: String, via: Proxy?): String {
        val route = if (via == null) "direct" else "proxy ${via.address() ?: "?"}"
        return "${hostOf(url)}($route)"
    }

    private fun download(url: String, via: Proxy?): ByteArray {
        // HttpURLConnection 的 proxy 只能在开连接时给，事后赋值无效。
        val target = URI(url).toURL()
        // via==null = 直连（NO_PROXY，绕开 JAVA_TOOL_OPTIONS 塞进来的系统属性
        // 代理）；非 null = 应用里配的那个。两条线路由 [downloadFromAny] 并行竞速。
        val connection = (if (via != null) target.openConnection(via) else target.openConnection(Proxy.NO_PROXY))
            as HttpURLConnection
        return try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            val code = connection.responseCode
            require(code == 200) { "HTTP $code" }
            val deadline = System.nanoTime() + TOTAL_TIMEOUT_MS * 1_000_000
            val out = ByteArrayOutputStream(5 shl 20)
            connection.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    // 滴流保护：读得到但永远读不完时在这里掐断，交给下一个源。
                    check(System.nanoTime() < deadline) {
                        "timed out after ${TOTAL_TIMEOUT_MS / 1000}s at ${out.size()} bytes"
                    }
                }
            }
            out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 这条 url 的可用线路。应用配了代理时**代理与直连并行**（[downloadFromAny]
     * 一起发，先后无所谓）；没配代理、或本机回环（测试用，否则本地 HTTP server
     * 连不上）时只走直连。
     *
     * 为什么不是只用配置的代理：nas143 上 v2rayA 到 jsdelivr 系的线路实测只有
     * 16-19 KB/s，45 秒才拉 0.73-0.86 MB，词库永远下不完；同一时刻直连
     * cdn.jsdelivr.net 7.5 秒、gcore.jsdelivr.net 4.4 秒下完完全量（2026-12-26
     * 01:10 实测）。代理节点本身不慢（google generate_204 走它 2.3 秒回 204），
     * 是这几个 CDN/GitHub 域名在它里面走了差路径 —— 2026-12-26 的生产三连败
     * （00:36/00:47/00:53）即此因：应用配着 v2rayA 代理，旧 proxyFor() 让所有
     * 源全走代理，四条腿全部 45 秒超时截断。
     *
     * 为什么不是只走直连（141 上的老办法）：直连可用性不稳定 ——
     * raw.githubusercontent.com 直连能连上（200）但只有 ~10 KB/s 涓流
     * （45 秒 456 KB，2026-12-26 实测），一样下不完；GFW 对 jsdelivr 系域名
     * 的状态也随时间波动（141 上同一地址先是 4 秒、后来 9.9 KB/s）。两条都
     * 竞速则谁快用谁；直连被墙时那条腿尽早失败（connect 超时 10 秒封顶），
     * 不拖垮竞速。
     *
     * `JAVA_TOOL_OPTIONS` 里的 `-Dhttp(s).proxyHost` 只被 JDK 默认
     * `ProxySelector` 拾取；这里显式给 `openConnection` 传线路，不吃那套属性。
     */
    internal fun routesFor(url: String): List<Proxy?> {
        val host = hostOf(url)
        if (host == "127.0.0.1" || host == "localhost") return listOf(null)
        val configured = proxyManager.activeProxy() ?: return listOf(null)
        return listOf(configured, null)
    }

    /**
     * 调度心跳：每 [SCHEDULER_TICK_MS]（30 分钟）醒来看一眼 [shouldRefreshNow]，
     * 到点才真拉。
     *
     * 为什么不再用 `fixedDelay = 24h` 的大周期直挂：那样全部源失败后没有独立
     * 退避，词库一直 stale 到明天同一时刻（2026-12-26 生产 00:36/00:47/00:53
     * 三连败即无 sooner 重试）。现在正常仍按 24 小时刷新（以上次成功起算，
     * 心跳粒度带来至多 30 分钟漂移），失败则 1 小时后独立重试。启动后 30 秒
     * 才第一次不变：不和站点会话、缓存预热抢启动期 IO；若词库为空则任其尽早
     * （补全首装即不可用比 30 秒更重要）。
     */
    @Scheduled(initialDelay = 30_000, fixedDelay = SCHEDULER_TICK_MS)
    fun scheduledRefresh() {
        if (!shouldRefreshNow(System.currentTimeMillis())) return
        if (!isPopulated()) logger.info("tag dictionary empty, initial fetch")
        runCatching { refresh() }
            .onFailure { logger.warn("scheduled tag dictionary refresh failed: {}", it.message) }
    }

    /**
     * 现在是否该发起一次刷新：
     *  1. 首轮（从未成功也没失败过，含重启后第一次心跳）→ 必须拉；
     *  2. 距上次成功 ≥ [REFRESH_INTERVAL_MS]（24h）→ 正常周期；
     *  3. 上次成功**之后**出过失败（或从未成功过但已有失败记录），且距该失败
     *     ≥ [FAILURE_RETRY_MS]（1h）→ 失败后的独立重试：不等 24h 大周期，
     *     也不每个心跳都重试。
     *
     * 失败重试取固定 1 小时而非指数递增：词库是补全主路径，每次失败抓取里
     * 各并行线路自带超时封顶（每腿 ≤45s 上下），成本可控；换上游故障后尽快
     * 恢复补全。手动刷新（refresh()）不受此门限制，随时可强制拉。
     */
    internal fun shouldRefreshNow(now: Long): Boolean {
        val lastSuccess = lastSuccessAt.get()
        val lastFailure = lastFailureAt.get()
        // 首轮（或重启后第一次心跳）：还没拉过，必须试。
        if (lastSuccess == 0L && lastFailure == 0L) return true
        // 正常 24h 大周期（以上次成功起算）。
        if (lastSuccess > 0L && now - lastSuccess >= REFRESH_INTERVAL_MS) return true
        // 失败重试：上次成功之后出过失败（或从未成功但失败过），且距失败 ≥1h。
        return lastFailure > lastSuccess && now - lastFailure >= FAILURE_RETRY_MS
    }

    companion object {
        const val LIMIT = 20
        private const val MAX_TAG = 128
        private const val MAX_TRANSLATED = 256
        private const val BUILD_CAPACITY = 50_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 30_000

        /**
         * 单条线路的总时限。
         *
         * 单靠 `readTimeout` 管不住慢速滴流：对端每次都能在 30 秒内挤出几百字节，
         * 于是连接一直不超时，4.28 MB 就是不下完（141 上主源实测 90 秒才 591 KB）。
         * 各线路是并行跑的，这一条到点就丢，不影响别的线路继续。
         */
        private const val TOTAL_TIMEOUT_MS = 45_000L
        private const val REFRESH_INTERVAL_MS = 24L * 60 * 60 * 1000

        /**
         * 调度心跳与失败退避。心跳 30 分钟：正常 24h 周期容忍至多 30 分钟漂移；
         * 失败退避 1 小时：全部源失败后下一轮抓取提前到 1 小时后，而不是等
         * 明天同一时刻（2026-12-26 三连败的教训）。
         */
        private const val SCHEDULER_TICK_MS = 30L * 60 * 1000
        private const val FAILURE_RETRY_MS = 60L * 60 * 1000
        private const val USER_AGENT = "AnotherViewer/1.2 (+tag-dictionary)"
        private const val SOURCE_URL =
            "https://raw.githubusercontent.com/EhTagTranslation/DatabaseReleases/master/db.text.json"

        /**
         * 备用镜像（[downloadFromAny] 里与主源**并行**跑，不是备份关系）。
         *
         * 全部线路一起发，谁先下完用谁——国内这几条的速度随机性太大，串行排序
         * 没有意义：同一条 jsDelivr 地址在 141 上先是 4 秒、隔十分钟变成 9.9 KB/s，
         * 官方源则在"能连但只有 6 KB/s"和"连不上"之间横跳。
         *
         * `raw.githubusercontent.com` 在国内多数线路是"能连上但几 KB/s"
         * （2026-12-26 nas143 直连实测 ~10 KB/s）；`raw.gitmirror.com`
         * 当前两条线路都已死（直连 DNS 解析不了、走代理 TLS 握手被断，
         * 2026-12-26 实测），留在列表里只是快速失败（1-3 秒），不占竞速时间。
         */
        private val MIRRORS = listOf(
            "https://cdn.jsdelivr.net/gh/EhTagTranslation/DatabaseReleases@master/db.text.json",
            "https://gcore.jsdelivr.net/gh/EhTagTranslation/DatabaseReleases@master/db.text.json",
            "https://raw.gitmirror.com/EhTagTranslation/DatabaseReleases/master/db.text.json",
        )

        /** 元信息命名空间，不是可搜索标签。 */
        private val SKIP_NAMESPACES = setOf("rows", "reclass")

        private val json = jacksonObjectMapper()
    }
}
