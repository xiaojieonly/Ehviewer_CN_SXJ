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
 * 刷新：启动 30 秒后拉一次，之后每 24 小时一次。拉失败一律保留旧库 —— 词库
 * 过期一周不会有人察觉，清空则补全立刻瘫痪。上游是**单文件覆盖**而非按版本
 * 分文件，无变化的判断靠源 head.sha 比对。
 *
 * 取源要过两关：`raw.githubusercontent.com` 在部分网络（含国内直连）不通，
 * 而且哪怕通也只给几 KB/s，所以 [MIRRORS] 与主源**并行**发、谁先下完好算谁的。
 * 代理只用应用里配的那个（[WebProxyManager]）；没配就走 JDK 默认（系统属性 /
 * 直连），见 [proxyFor]。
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
        val body = runCatching { downloadFromAny() }.getOrElse { t ->
            logger.warn("tag dictionary download failed: {}", t.message)
            return 0
        }
        val root = runCatching { json.readTree(body) }.getOrElse { t ->
            logger.warn("tag dictionary parse failed: {}", t.message)
            return 0
        }
        val sha = root.path("head").path("sha").asText("")
        if (sha.isNotEmpty() && sha.hashCode().toLong() == lastSourceSha.get()) {
            logger.debug("tag dictionary unchanged (sha {})", sha)
            return 0
        }

        val rows = buildRows(root)
        if (rows.isEmpty()) {
            logger.warn("tag dictionary parsed to 0 entries, keeping previous")
            return 0
        }
        self.replaceAll(rows)
        lastSourceSha.set(sha.hashCode().toLong())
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
     * 并行把所有源都拉一遍（[MIRRORS] + [sourceUrl]），第一条完整下完的胜出。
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
        val urls = (mirrors + sourceUrl).distinct()
        // key 用整条 url 而不是 host：测试（以及未来的同域多路径）里两条源可以
        // 同 host，用 host 覆盖会让完成计数永远差一，latch 就此永远不放开。
        val failures = ConcurrentHashMap<String, String>()
        val latch = CountDownLatch(1)
        val result = AtomicReference<ByteArray>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            for (url in urls) {
                scope.launch {
                    if (result.get() != null) return@launch
                    runCatching { download(url) }
                        .onSuccess {
                            // 只认第一条：后来的即使也下完了也不需要。
                            if (result.compareAndSet(null, it)) latch.countDown()
                        }
                        .onFailure {
                            failures[url] = it.message ?: it.javaClass.simpleName
                            if (failures.size == urls.size) latch.countDown()
                        }
                }
            }
            latch.await()
        } finally {
            scope.cancel()
        }
        return result.get() ?: throw IllegalStateException(
            "all sources failed (${failures.entries.joinToString("; ") { "${hostOf(it.key)}: ${it.value}" }})"
        )
    }

    private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull() ?: url

    private fun download(url: String): ByteArray {
        // HttpURLConnection 的 proxy 只能在开连接时给，事后赋值无效。
        val target = URI(url).toURL()
        // proxyFor 回 null = 强制 NO_PROXY（绕开 JAVA_TOOL_OPTIONS 塞进来的
        // 系统属性代理）；非 null = 应用里配的那个。
        val via = proxyFor(url)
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
     * 该走哪个代理：应用里配的 > 强制 NO_PROXY（绕开 JVM 全局属性代理）。
     *
     * `JAVA_TOOL_OPTIONS` 里的 `-Dhttp(s).proxyHost` 会被 JDK 默认
     * `ProxySelector.getDefault()` 自动拾取；141 上那条代理实测比直连慢一个
     * 数量级（走它 60 秒 652 KB，直连 18.8 秒拿完全量），因此无配置时**显式
     * 传 `Proxy.NO_PROXY`** 强制直连，而不是传 null（null 会走 ProxySelector
     * 默认 = 读系统属性 = 又绕回去）。
     *
     * 本机回环（测试用）也不走代理，否则 `127.0.0.1` 上的本地 HTTP server 连不上。
     */
    private fun proxyFor(url: String): Proxy? {
        val configured = proxyManager.activeProxy() ?: return null
        val host = hostOf(url)
        if (host == "127.0.0.1" || host == "localhost") return null
        return configured
    }

    /**
     * 每 24 小时刷一次。启动后 30 秒才第一次，是为了不和站点会话、缓存预热
     * 抢启动期 IO；若词库为空则任其尽早（补全首装即不可用比 30 秒更重要）。
     */
    @Scheduled(initialDelay = 30_000, fixedDelay = REFRESH_INTERVAL_MS)
    fun scheduledRefresh() {
        if (!isPopulated()) logger.info("tag dictionary empty, initial fetch")
        runCatching { refresh() }
            .onFailure { logger.warn("scheduled tag dictionary refresh failed: {}", it.message) }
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
         * `raw.githubusercontent.com` 在国内多数线路是"能连上但几 KB/s"，
         * `raw.gitmirror.com` 干脆握手就断（141 实测）。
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
